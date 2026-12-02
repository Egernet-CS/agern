package dk.egernet.factory.pipeline

import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.github.GitHubClient
import dk.egernet.factory.github.GhWorkflowJob

/**
 * Which failed checks Agern re-runs once per head commit before a merge needs a human (docs/ARCHITECTURE.md §6 "Checks
 * before a merge", "Automatic re-run"): GitHub Actions workflow runs that were cancelled, timed out or did not start, and
 * failed jobs whose log ends in a known infrastructure problem ([MARKERS]). Shared by every merge gate.
 *
 * Job logs are untrusted and may hold secrets: they are only matched here, never stored, logged or published. What is
 * recorded is the fixed label of the marker that matched.
 */
object ChecksRerun {
    /** At most this many re-runs per head commit. */
    const val MAX_PER_COMMIT = 1

    /** At most this much of the end of a job's log is matched against [MARKERS]. */
    const val LOG_TAIL_BYTES = 256 * 1024

    /** A plan with more failing workflow runs than this is not made (empty). */
    const val MAX_WORKFLOW_RUNS = 10

    /** A plan that would need more job logs than this is not made (empty). */
    const val MAX_LOGS = 20

    /** Why a workflow run is re-run ([dk.egernet.factory.RunCheckRerunItemDto.reason]). */
    const val CANCELLED = "cancelled"
    const val TIMED_OUT = "timed_out"
    const val STARTUP_FAILURE = "startup_failure"
    const val INFRASTRUCTURE = "infrastructure"

    /** One log marker of an infrastructure problem: its fixed [label] (what is recorded) and what it matches. */
    class Marker(val label: String, private val re: Regex) {
        fun matches(text: String): Boolean = re.containsMatchIn(text)
    }

    private fun literal(text: String) = Marker(text, Regex(Regex.escape(text), RegexOption.IGNORE_CASE))

    /**
     * The infrastructure markers, case-insensitive. A false positive costs exactly one more attempt ([MAX_PER_COMMIT]),
     * so the list may be generous; an ordinary test failure must match none of them.
     */
    val MARKERS: List<Marker> = listOf(
        // apt / dpkg
        "E: Failed to fetch", "E: Unable to fetch some archives", "Could not connect to", "Temporary failure resolving",
        "Hash Sum mismatch", "Could not get lock /var/lib/dpkg",
        // snap
        "error: cannot install", "error: cannot perform the following tasks", "unable to contact snap store",
        "cannot communicate with server",
        // network
        "Could not resolve host", "Temporary failure in name resolution", "Connection timed out", "Connection reset by peer",
        "Network is unreachable", "TLS handshake timeout", "ETIMEDOUT", "ECONNRESET", "EAI_AGAIN",
        // registries / HTTP
        "toomanyrequests", "429 Too Many Requests", "502 Bad Gateway", "503 Service Unavailable", "504 Gateway Time-out",
        "Failed to download action",
        // runner
        "The runner has received a shutdown signal", "The hosted runner lost communication with the server",
        "No space left on device",
    ).map(::literal)

    /** The label of the first marker found in the last [LOG_TAIL_BYTES] of [logTail]; null when none matches. */
    fun marker(logTail: String): String? {
        val tail = if (logTail.length > LOG_TAIL_BYTES) logTail.takeLast(LOG_TAIL_BYTES) else logTail
        return MARKERS.firstOrNull { it.matches(tail) }?.label
    }

    /**
     * A workflow run to re-run: its id, name (max 200 chars) and URL, why ([reason], with the [marker] label for
     * [INFRASTRUCTURE]), and whether only its failed jobs are re-run ([failedOnly]; false for a startup failure).
     */
    data class Target(val runId: Long, val name: String, val url: String?, val reason: String, val marker: String?, val failedOnly: Boolean)

    private val PASSING = setOf("success", "neutral", "skipped")
    private val INCOMPLETE = setOf(CANCELLED, TIMED_OUT)

    /**
     * What to re-run so that the failed checks of [summary] (as [ChecksSummary.read] fetched them for [repo]) could pass:
     * every failing item must be covered, or nothing is re-run (an empty list).
     * - A failing commit status, a failing check run that is no job of a re-runnable workflow run, or a failing workflow
     *   run of another conclusion is never covered.
     * - A workflow run that was cancelled, timed out or did not start is re-runnable; one that failed is re-runnable when
     *   each of its jobs that did not pass was cancelled or timed out, or has a log that matches a [MARKERS] entry.
     * Jobs are read only for failing workflow runs, logs only for failed jobs; any read error makes the plan empty and is
     * passed to [onError]. Blocking.
     */
    fun plan(client: GitHubClient, org: String, repo: String, summary: ChecksSummary, onError: (Exception) -> Unit = {}): List<Target> {
        val source = summary.source ?: return emptyList()
        if (source.status.state in setOf("failure", "error") || source.status.statuses.any { it.state == "failure" || it.state == "error" }) {
            return emptyList()
        }
        // The latest run per workflow and event, as ChecksSummary.of judges them.
        val latest = source.workflowRuns.groupBy { it.workflowId to it.event }.values.map { l -> l.maxBy { it.id } }.sortedBy { it.id }
        val failing = latest.filter { it.status == "completed" && it.conclusion !in PASSING }
        if (failing.isEmpty() || failing.size > MAX_WORKFLOW_RUNS) return emptyList()
        val targets = mutableListOf<Target>()
        val coveredJobs = mutableSetOf<Long>()
        var logs = 0
        for (wr in failing) {
            val name = (wr.name?.takeIf { it.isNotBlank() } ?: "workflow ${wr.workflowId}").take(200)
            val conclusion = wr.conclusion
            if (conclusion == STARTUP_FAILURE) {
                // No job ever started: the whole run is started again.
                targets += Target(wr.id, name, wr.htmlUrl, STARTUP_FAILURE, null, failedOnly = false)
                continue
            }
            if (conclusion !in INCOMPLETE && conclusion != "failure") return emptyList()
            val jobs = try {
                client.workflowRunJobs(org, repo, wr.id)
            } catch (e: Exception) {
                onError(e)
                return emptyList()
            }
            val notPassed = jobs.filter { it.conclusion !in PASSING }
            if (conclusion in INCOMPLETE) {
                targets += Target(wr.id, name, wr.htmlUrl, conclusion!!, null, failedOnly = true)
                coveredJobs += jobs.map { it.id }
                continue
            }
            // A failure: every job that did not pass must be incomplete or show an infrastructure problem.
            if (notPassed.isEmpty()) return emptyList()
            var marker: String? = null
            var incomplete: String? = null
            for (job in notPassed) {
                when (job.conclusion) {
                    in INCOMPLETE -> incomplete = incomplete ?: job.conclusion
                    "failure" -> {
                        if (++logs > MAX_LOGS) return emptyList()
                        val found = logMarker(client, org, repo, job, onError) ?: return emptyList()
                        marker = marker ?: found
                    }
                    else -> return emptyList()
                }
            }
            targets += if (marker != null) Target(wr.id, name, wr.htmlUrl, INFRASTRUCTURE, marker, failedOnly = true)
            else Target(wr.id, name, wr.htmlUrl, incomplete!!, null, failedOnly = true)
            coveredJobs += jobs.map { it.id }
        }
        // Every failing check run must be a job of a workflow run that is re-run.
        val uncovered = source.checkRuns.any { cr ->
            cr.status == "completed" && cr.conclusion !in PASSING && (cr.id == 0L || cr.id !in coveredJobs)
        }
        return if (uncovered) emptyList() else targets
    }

    /** The marker label in [job]'s log; null when it has none, its log is gone, or reading it failed ([onError]). */
    private fun logMarker(client: GitHubClient, org: String, repo: String, job: GhWorkflowJob, onError: (Exception) -> Unit): String? {
        val log = try {
            client.jobLogTail(org, repo, job.id, LOG_TAIL_BYTES)
        } catch (e: Exception) {
            onError(e)
            return null
        } ?: return null
        return marker(log)
    }
}
