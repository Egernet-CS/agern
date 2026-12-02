package dk.egernet.factory

import dk.egernet.factory.github.ChecksSource
import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.github.GhCheckRun
import dk.egernet.factory.github.GhCombinedStatus
import dk.egernet.factory.github.GhCommitStatus
import dk.egernet.factory.github.GhWorkflowJob
import dk.egernet.factory.github.GhWorkflowRun
import dk.egernet.factory.github.GitHubClient
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.pipeline.ChecksRerun
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which failed checks are re-run once (docs/ARCHITECTURE.md §6 "Automatic re-run"). */
class ChecksRerunTest {
    // ------------------------------------------------------------ markers

    @Test
    fun `each marker group matches a realistic log line, case-insensitively`() {
        val lines = mapOf(
            "E: Failed to fetch http://archive.ubuntu.com/ubuntu/pool/main/t/texlive/texlive_2023.deb  Connection failed" to "E: Failed to fetch",
            "Err:1 http://archive.ubuntu.com/ubuntu jammy InRelease\n  Could not connect to archive.ubuntu.com:80 (185.125.190.36)" to "Could not connect to",
            "error: cannot install \"chromium\": persistent network error" to "error: cannot install",
            "curl: (6) could not resolve host: registry.npmjs.org" to "Could not resolve host",
            "npm ERR! code ETIMEDOUT" to "ETIMEDOUT",
            "Error response from daemon: toomanyrequests: You have reached your pull rate limit." to "toomanyrequests",
            "##[error]The runner has received a shutdown signal. This can happen when the runner service is stopped" to "The runner has received a shutdown signal",
            "write /tmp/x: NO SPACE LEFT ON DEVICE" to "No space left on device",
        )
        for ((line, label) in lines) assertEquals(label, ChecksRerun.marker("step 1\n$line\nstep 3"), line)
    }

    @Test
    fun `an ordinary test failure matches nothing`() {
        val log = """
            > Task :server:test
            RunChecksTest > failed checks need a human FAILED
                org.opentest4j.AssertionFailedError: expected: <merged> but was: <needs_human>
            3 tests completed, 3 failed
            FAILURE: Build failed with an exception.
            ##[error]Process completed with exit code 1.
        """.trimIndent()
        assertNull(ChecksRerun.marker(log))
    }

    @Test
    fun `only the tail of the log is considered`() {
        val log = "E: Failed to fetch something\n" + "ok\n".repeat(ChecksRerun.LOG_TAIL_BYTES / 3 + 10)
        assertNull(ChecksRerun.marker(log))
        assertEquals("E: Failed to fetch", ChecksRerun.marker("ok\n".repeat(1000) + "E: Failed to fetch something"))
    }

    // ------------------------------------------------------------ plan

    /** A client that only answers jobs and logs, from these maps; anything else fails the test. */
    private class Stub(
        val jobs: Map<Long, List<GhWorkflowJob>> = emptyMap(),
        val logs: Map<Long, String> = emptyMap(),
        val failJobs: Boolean = false,
        val failLogs: Boolean = false,
    ) {
        val calls = mutableListOf<String>()
        val client: GitHubClient = Proxy.newProxyInstance(GitHubClient::class.java.classLoader, arrayOf(GitHubClient::class.java)) { _, m, args ->
            when (m.name) {
                "workflowRunJobs" -> {
                    calls += "jobs ${args[2]}"
                    if (failJobs) throw GitHubException(403, "no Actions access")
                    jobs[args[2] as Long].orEmpty()
                }
                "jobLogTail" -> {
                    calls += "log ${args[2]}"
                    if (failLogs) throw GitHubException(403, "no Actions access")
                    logs[args[2] as Long]
                }
                else -> error("unexpected call ${m.name}")
            }
        } as GitHubClient
    }

    private fun wr(id: Long, name: String, conclusion: String) = GhWorkflowRun(id, name, id * 10, "pull_request", "completed", conclusion, "https://github.com/o/r/actions/runs/$id")
    private fun job(id: Long, conclusion: String) = GhWorkflowJob(id, "job$id", "completed", conclusion)
    private fun check(id: Long, conclusion: String) = GhCheckRun("job$id", "completed", conclusion, null, id)

    private fun summary(
        workflowRuns: List<GhWorkflowRun>, checkRuns: List<GhCheckRun> = emptyList(), statuses: List<GhCommitStatus> = emptyList(),
    ): ChecksSummary {
        val status = GhCombinedStatus(
            if (statuses.any { it.state == "failure" }) "failure" else if (statuses.isEmpty()) "pending" else "success", statuses.size, statuses,
        )
        return ChecksSummary.of(status, checkRuns, workflowRuns).copy(source = ChecksSource(status, checkRuns, workflowRuns))
    }

    private fun plan(stub: Stub, s: ChecksSummary) = ChecksRerun.plan(stub.client, "o", "r", s)

    @Test
    fun `cancelled, timed out and startup failures are re-runnable`() {
        val stub = Stub(jobs = mapOf(1L to listOf(job(11, "cancelled")), 2L to listOf(job(21, "timed_out"))))
        val p = plan(stub, summary(listOf(wr(1, "Manual", "cancelled"), wr(2, "E2E", "timed_out"), wr(3, "CI", "startup_failure")),
            checkRuns = listOf(check(11, "cancelled"), check(21, "timed_out"))))
        assertEquals(
            listOf(
                ChecksRerun.Target(1, "Manual", "https://github.com/o/r/actions/runs/1", "cancelled", null, true),
                ChecksRerun.Target(2, "E2E", "https://github.com/o/r/actions/runs/2", "timed_out", null, true),
                ChecksRerun.Target(3, "CI", "https://github.com/o/r/actions/runs/3", "startup_failure", null, false),
            ),
            p,
        )
        assertTrue(stub.calls.none { it.startsWith("log") }, "no logs for incomplete runs")
    }

    @Test
    fun `a failure whose failed jobs all show an infrastructure marker is re-runnable`() {
        val stub = Stub(
            jobs = mapOf(1L to listOf(job(11, "failure"), job(12, "success"), job(13, "cancelled"))),
            logs = mapOf(11L to "Get:1 ...\nE: Failed to fetch http://archive.ubuntu.com/x.deb 503\n"),
        )
        val p = plan(stub, summary(listOf(wr(1, "Debian install", "failure")), checkRuns = listOf(check(11, "failure"), check(12, "success"), check(13, "cancelled"))))
        assertEquals(listOf(ChecksRerun.Target(1, "Debian install", "https://github.com/o/r/actions/runs/1", "infrastructure", "E: Failed to fetch", true)), p)
        assertEquals(listOf("jobs 1", "log 11"), stub.calls, "logs only for failed jobs")
    }

    @Test
    fun `a failure with one job without a marker is not re-run`() {
        val stub = Stub(
            jobs = mapOf(1L to listOf(job(11, "failure"), job(12, "failure"))),
            logs = mapOf(11L to "E: Failed to fetch x", 12L to "3 tests failed"),
        )
        assertEquals(emptyList(), plan(stub, summary(listOf(wr(1, "CI", "failure")), checkRuns = listOf(check(11, "failure"), check(12, "failure")))))
        // A failure without any failed job, and other conclusions, are not re-runnable either.
        assertEquals(emptyList(), plan(Stub(jobs = mapOf(1L to listOf(job(11, "success")))), summary(listOf(wr(1, "CI", "failure")))))
        assertEquals(emptyList(), plan(Stub(), summary(listOf(wr(1, "CI", "action_required")))))
    }

    @Test
    fun `a failing commit status or a foreign failing check run means no re-run`() {
        val stub = Stub(jobs = mapOf(1L to listOf(job(11, "cancelled"))))
        assertEquals(emptyList(), plan(stub, summary(listOf(wr(1, "CI", "cancelled")), statuses = listOf(GhCommitStatus("ci/other", "failure")))))
        assertEquals(emptyList(), plan(stub, summary(listOf(wr(1, "CI", "cancelled")), checkRuns = listOf(check(11, "cancelled"), check(99, "failure")))))
        // A check run without an id cannot be matched to a job.
        assertEquals(emptyList(), plan(stub, summary(listOf(wr(1, "CI", "cancelled")), checkRuns = listOf(GhCheckRun("job11", "completed", "cancelled")))))
        // Failing check runs and no workflow run at all: nothing to re-run.
        assertEquals(emptyList(), plan(stub, summary(emptyList(), checkRuns = listOf(check(11, "cancelled")))))
    }

    @Test
    fun `an unreadable job list or log means no re-run`() {
        val s = summary(listOf(wr(1, "CI", "failure")), checkRuns = listOf(check(11, "failure")))
        assertEquals(emptyList(), plan(Stub(failJobs = true), s))
        assertEquals(emptyList(), plan(Stub(jobs = mapOf(1L to listOf(job(11, "failure"))), failLogs = true), s))
        // An expired log (null) too.
        assertEquals(emptyList(), plan(Stub(jobs = mapOf(1L to listOf(job(11, "failure")))), s))
        assertEquals(emptyList(), plan(Stub(failJobs = true), summary(listOf(wr(1, "CI", "cancelled")))))
    }

    @Test
    fun `failing check runs are covered by the ids of the re-run workflow runs' jobs`() {
        val stub = Stub(jobs = mapOf(1L to listOf(job(11, "cancelled"), job(12, "success")), 2L to listOf(job(21, "cancelled"))))
        val s = summary(listOf(wr(1, "A", "cancelled"), wr(2, "B", "cancelled")), checkRuns = listOf(check(11, "cancelled"), check(21, "cancelled"), check(12, "success")))
        assertEquals(listOf(1L, 2L), plan(stub, s).map { it.runId })
        // Of several runs of one workflow only the latest counts: an older failed one is not re-run.
        val older = summary(listOf(wr(1, "A", "cancelled"), GhWorkflowRun(5, "A", 10, "pull_request", "completed", "success")))
        assertEquals(emptyList(), plan(stub, older), "the latest run of the workflow passed: nothing fails")
    }
}
