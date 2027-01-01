package dk.egernet.factory.github

import dk.egernet.factory.AppJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * A GitHub answer that was not a success. [requestId]: GitHub's `x-github-request-id`, when it sent one. [details]: the
 * texts of GitHub's `errors[]` (an object entry as `<field>: <message>`, or its `message` or `code`; a string entry as is),
 * for answers below 500.
 */
class GitHubException(
    val status: Int, message: String, val requestId: String? = null, val details: List<String> = emptyList(),
) : RuntimeException(message)

/**
 * Whether GitHub refused to read rules because the plan of a private repository has none ("Upgrade to GitHub Pro or make
 * this repository public to enable this feature."): GitHub enforces no rules there. Any other 403 is a real refusal.
 */
internal fun rulesNotInPlan(e: GitHubException): Boolean =
    e.status == 403 && PLAN_WITHOUT_RULES.containsMatchIn(e.message ?: "")

private val PLAN_WITHOUT_RULES = Regex("""Upgrade to GitHub \w+ or make this repository public to enable this feature""")

/** The texts of the `errors` array of a GitHub error body (see [GitHubException.details]); empty when there is none. */
fun githubErrorDetails(body: String?): List<String> = runCatching {
    val errors = (AppJson.parseToJsonElement(body ?: return emptyList()) as? JsonObject)?.get("errors")
        as? kotlinx.serialization.json.JsonArray ?: return emptyList()
    errors.mapNotNull { e ->
        when (e) {
            is kotlinx.serialization.json.JsonPrimitive -> e.content.takeIf { e.isString && it.isNotBlank() }
            is JsonObject -> {
                fun str(k: String) = (e[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                val field = str("field")
                val text = str("message") ?: str("code")
                when {
                    field != null && text != null -> "$field: $text"
                    else -> text
                }
            }
            else -> null
        }
    }.take(10)
}.getOrDefault(emptyList())

@Serializable
data class GhUser(
    val login: String, val name: String? = null,
    /** Classic tokens: the granted OAuth scopes (`X-OAuth-Scopes`); null when GitHub sends none (fine-grained tokens). */
    @kotlinx.serialization.Transient val scopes: List<String>? = null,
)

/** `X-OAuth-Scopes: repo, read:org` → `[read:org, repo]`; a missing header → null. */
fun parseOAuthScopes(header: String?): List<String>? =
    header?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.sorted()

/** What kind of GitHub token this is, from its prefix (`ghp_` classic, `github_pat_` fine-grained). */
fun githubTokenKind(token: String, scopes: List<String>?): String? = when {
    token.startsWith("github_pat_") -> "fine_grained"
    token.startsWith("ghp_") || token.startsWith("gho_") -> "classic"
    scopes != null -> "classic"
    else -> null
}
@Serializable data class GhLabel(val name: String, val color: String = "ededed")
@Serializable data class GhLogin(val login: String)

@Serializable
data class GhRepo(
    /** GitHub's number for the repository: stays when it is renamed, never used again after it is deleted. */
    val id: Long,
    val name: String,
    @SerialName("full_name") val fullName: String,
    val description: String? = null,
    val private: Boolean = false,
    @SerialName("default_branch") val defaultBranch: String = "main",
    val language: String? = null,
    @SerialName("open_issues_count") val openIssuesCount: Int = 0,
    @SerialName("pushed_at") val pushedAt: String? = null,
    @SerialName("html_url") val htmlUrl: String,
    @SerialName("clone_url") val cloneUrl: String = "",
    val archived: Boolean = false,
    /** Merge settings; GitHub may leave them out (e.g. for tokens without push access): null counts as allowed. */
    @SerialName("allow_rebase_merge") val allowRebaseMerge: Boolean? = null,
    @SerialName("allow_merge_commit") val allowMergeCommit: Boolean? = null,
    /** `private`, `internal` or `public`; null when GitHub leaves it out. */
    val visibility: String? = null,
    @SerialName("is_template") val isTemplate: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
)

/** One license of GitHub's list (`GET /licenses`): its [key] (e.g. `mit`) and display [name]. */
@Serializable data class GhLicense(val key: String, val name: String)

@Serializable
data class GhIssue(
    val number: Int,
    val title: String,
    val state: String,
    val labels: List<GhLabel> = emptyList(),
    val user: GhLogin? = null,
    val assignees: List<GhLogin> = emptyList(),
    val comments: Int = 0,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("html_url") val htmlUrl: String,
    val body: String? = null,
    @SerialName("pull_request") val pullRequest: JsonObject? = null,
    /** What its author is to the repository ([OutsideText.trusted]); empty when GitHub does not say. */
    @SerialName("author_association") val authorAssociation: String = "",
)

@Serializable
data class GhComment(
    val user: GhLogin? = null, val body: String? = null, @SerialName("created_at") val createdAt: String = "", val id: Long = 0,
    @SerialName("author_association") val authorAssociation: String = "",
)

@Serializable data class GhPull(val number: Int, @SerialName("html_url") val htmlUrl: String, val state: String = "open")

/**
 * A pull request's head or base: branch [ref] at commit [sha], in repository [repo] (null when GitHub reports none, e.g.
 * the head of a pull request whose fork was deleted).
 */
@Serializable data class GhRef(val ref: String = "", val sha: String = "", val repo: GhHeadRepo? = null)

/** The repository of a pull request's head or base: `owner/name`. */
@Serializable data class GhHeadRepo(@SerialName("full_name") val fullName: String = "")

/** One file a comparison changes; [previousFilename] is set for a renamed file. */
@Serializable data class GhChangedFile(
    val filename: String = "", val status: String = "modified", @SerialName("previous_filename") val previousFilename: String? = null,
)

@Serializable private data class GhCommitRef(val sha: String = "")

@Serializable private data class GhComparisonPage(
    @SerialName("total_commits") val totalCommits: Int = 0, @SerialName("behind_by") val behindBy: Int = 0,
    val commits: List<GhCommitRef> = emptyList(), val files: List<GhChangedFile> = emptyList(),
)

/**
 * What commit `head` has that `base` has not ([GitHubClient.compare]): its [commits] (SHAs, oldest first) and the [files]
 * they change since the merge base. [commitsComplete] and [filesComplete] are false when GitHub did not list all of them:
 * the caller must then not conclude anything from what is missing. [behindBy]: commits only `base` has.
 */
data class GhComparison(
    val commits: List<String>, val commitsComplete: Boolean, val files: List<GhChangedFile>, val filesComplete: Boolean, val behindBy: Int = 0,
) {
    companion object {
        /** GitHub lists at most this many files of a comparison, without saying when there are more. */
        const val MAX_FILES = 300
    }
}

/** A GitHub release ([GitHubClient.releaseByTag], [GitHubClient.createRelease]): its page. */
@Serializable data class GhRelease(@SerialName("html_url") val htmlUrl: String = "")

/**
 * One pull request as `GET /repos/{o}/{r}/pulls/{n}` returns it. [mergeable] is null while GitHub is still computing
 * it; [rebaseable] is false when GitHub cannot rebase the head onto the base (e.g. the head holds merge commits) and
 * null while unknown; [state] is `open` or `closed` (a merged pull request is `closed` with [merged] true).
 */
@Serializable
data class GhPullInfo(
    val number: Int,
    @SerialName("html_url") val htmlUrl: String,
    val state: String = "open",
    val merged: Boolean = false,
    val mergeable: Boolean? = null,
    val rebaseable: Boolean? = null,
    @SerialName("mergeable_state") val mergeableState: String? = null,
    val head: GhRef = GhRef(),
    val base: GhRef = GhRef(),
    @SerialName("merge_commit_sha") val mergeCommitSha: String? = null,
    /** Who merged it; null while open or when GitHub does not report it. */
    @SerialName("merged_by") val mergedBy: GhLogin? = null,
    /** Its title and description (untrusted text; GitHub sends a null body for an empty description). */
    @SerialName("author_association") val authorAssociation: String = "",
    val title: String = "",
    val body: String? = null,
    /** A draft pull request (not ready for review). */
    val draft: Boolean = false,
    /** Who opened it. */
    val user: GhLogin? = null,
)

/**
 * One pull request as `GET /repos/{o}/{r}/pulls` lists it (docs/ARCHITECTURE.md §6 "External pull requests"): unlike
 * [GhPullInfo] a list item has no `merged` flag (only [mergedAt]) and no mergeability. [head] has no [GhRef.repo] when its
 * fork was deleted.
 */
@Serializable
data class GhPullListItem(
    val number: Int,
    @SerialName("html_url") val htmlUrl: String = "",
    val state: String = "open",
    @SerialName("merged_at") val mergedAt: String? = null,
    val title: String = "",
    val draft: Boolean = false,
    val user: GhLogin? = null,
    val head: GhRef = GhRef(),
    val base: GhRef = GhRef(),
) {
    val merged: Boolean get() = mergedAt != null
}

/**
 * One commit status (`GET /repos/{o}/{r}/commits/{ref}/status`, the latest per context): [state] is `success`, `pending`,
 * `failure` or `error`; [targetUrl] is where it links to (untrusted).
 */
@Serializable
data class GhCommitStatus(
    val context: String = "", val state: String = "pending", @SerialName("target_url") val targetUrl: String? = null,
)

/** The combined commit status. GitHub answers `state: pending` with [totalCount] 0 when there are no statuses at all. */
@Serializable
data class GhCombinedStatus(
    val state: String = "pending",
    @SerialName("total_count") val totalCount: Int = 0,
    val statuses: List<GhCommitStatus> = emptyList(),
)

/**
 * One check run (GitHub Actions and other apps). [status] is `queued`, `in_progress`, `completed` (or `waiting`,
 * `requested`, `pending`); once completed, [conclusion] is `success`, `neutral`, `skipped`, `failure`, `cancelled`,
 * `timed_out`, `action_required` or `stale`.
 */
@Serializable
data class GhCheckRun(
    val name: String = "", val status: String = "queued", val conclusion: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    /** The check run's id; for a GitHub Actions job ([GitHubClient.workflowRunJobs]) the job's id, which is the same. 0 when unknown. */
    val id: Long = 0,
)

/**
 * One GitHub Actions workflow run (`GET /repos/{o}/{r}/actions/runs?head_sha=`). A run that is queued but not started,
 * or that ended in `startup_failure`, has no check runs: only the workflow run shows it. [status] is `queued`,
 * `in_progress`, `completed` (or `waiting`, `requested`, `pending`); once completed, [conclusion] is e.g. `success`,
 * `failure`, `cancelled`, `startup_failure`, `timed_out`.
 */
@Serializable
data class GhWorkflowRun(
    val id: Long = 0, val name: String? = null, @SerialName("workflow_id") val workflowId: Long = 0, val event: String = "",
    val status: String = "queued", val conclusion: String? = null, @SerialName("html_url") val htmlUrl: String? = null,
)

@Serializable
private data class GhWorkflowRunPage(
    @SerialName("total_count") val totalCount: Int = 0, @SerialName("workflow_runs") val workflowRuns: List<GhWorkflowRun> = emptyList(),
)

/** One page of `GET /repos/{o}/{r}/actions/runs/{id}/jobs`: a job carries the same fields as its check run. */
@Serializable
private data class GhWorkflowJobPage(@SerialName("total_count") val totalCount: Int = 0, val jobs: List<GhCheckRun> = emptyList())

@Serializable
private data class GhCheckRunPage(@SerialName("total_count") val totalCount: Int = 0, @SerialName("check_runs") val checkRuns: List<GhCheckRun> = emptyList())

/**
 * One check that has not passed: its [name], where it links to (untrusted) and, for a failed one, its conclusion.
 * [required]: the target branch's rules require it (docs/ARCHITECTURE.md §6 "Checks"); [expected]: a required check that
 * has not reported on the commit at all (pending).
 */
data class CheckItem(
    val name: String, val url: String? = null, val conclusion: String? = null,
    val required: Boolean = false, val expected: Boolean = false,
)

/**
 * What GitHub's rules for one branch (`GET /repos/{o}/{r}/rules/branches/{branch}`, rulesets) demand of a merge into it
 * (docs/ARCHITECTURE.md §6 "Checks"): [requiredChecks] by context, [requiredApprovals] approving reviews (the highest of
 * all rules), [allowedMergeMethods] (the intersection; null: no rule limits them), [linearHistory] (no merge commits) and
 * [mergeQueue] (merges go through a merge queue, which Agern cannot use). Other rule types are ignored.
 */
data class GhBranchRules(
    val requiredChecks: Set<String> = emptySet(), val requiredApprovals: Int = 0, val allowedMergeMethods: Set<String>? = null,
    val linearHistory: Boolean = false, val mergeQueue: Boolean = false,
) {
    /** Whether the rules let a pull request be merged with [method] (`merge`, `squash` or `rebase`). */
    fun allows(method: String): Boolean =
        (allowedMergeMethods == null || method in allowedMergeMethods) && !(method == "merge" && linearHistory)

    companion object {
        val NONE = GhBranchRules()

        /** The rules of a `rules/branches` answer (an array of rule objects); lenient: what it cannot read it skips. */
        fun parse(rules: List<JsonObject>): GhBranchRules {
            val checks = linkedSetOf<String>()
            var approvals = 0
            var methods: Set<String>? = null
            var linear = false
            var queue = false
            fun str(e: kotlinx.serialization.json.JsonElement?) = (e as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            for (rule in rules) {
                val params = rule["parameters"] as? JsonObject
                when (str(rule["type"])) {
                    "required_status_checks" -> (params?.get("required_status_checks") as? kotlinx.serialization.json.JsonArray)?.forEach { c ->
                        str((c as? JsonObject)?.get("context"))?.takeIf { it.isNotBlank() }?.let { checks += it }
                    }
                    "pull_request" -> {
                        val n = (params?.get("required_approving_review_count") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
                        approvals = maxOf(approvals, n)
                        (params?.get("allowed_merge_methods") as? kotlinx.serialization.json.JsonArray)?.let { arr ->
                            val these = arr.mapNotNull { str(it) }.toSet()
                            methods = methods?.intersect(these) ?: these
                        }
                    }
                    "required_linear_history" -> linear = true
                    "merge_queue" -> queue = true
                }
            }
            return GhBranchRules(checks, approvals, methods, linear, queue)
        }

        /**
         * How many users approve a pull request, from its reviews (login, state) in the order GitHub lists them (oldest
         * first): a user counts when their latest review among `APPROVED`, `CHANGES_REQUESTED` and `DISMISSED` is `APPROVED`.
         */
        fun approvals(reviews: List<Pair<String, String>>): Int {
            val latest = linkedMapOf<String, String>()
            for ((login, state) in reviews) if (state in setOf("APPROVED", "CHANGES_REQUESTED", "DISMISSED")) latest[login] = state
            return latest.values.count { it == "APPROVED" }
        }
    }
}

/**
 * What the checks on one commit add up to (docs/ARCHITECTURE.md §6 "Checks"); [failing] and [pending] name the checks
 * behind a `failed` or `pending` state. [passed] and [total] count the checks (total: passed plus the distinct failing and
 * pending ones, required checks that have not reported included). [ruleBlockers]: other rules of the target branch the
 * merge would violate, one sentence each. [rules]: the rules the summary was made with (null: none could be read).
 * [viaActions]: the check runs could not be read, so GitHub Actions jobs stood in for them ([read]).
 */
data class ChecksSummary(
    val state: String, val detail: String,
    val failing: List<CheckItem> = emptyList(), val pending: List<CheckItem> = emptyList(),
    val passed: Int = 0, val total: Int = 0, val ruleBlockers: List<String> = emptyList(),
    val rules: GhBranchRules? = null, val viaActions: Boolean = false,
    /** What [read] fetched to judge the checks (null when made otherwise): an automatic re-run decides on the same data. */
    val source: ChecksSource? = null,
) {
    /** GitHub's rules would refuse the merge: a rule blocker, or a failing or pending check they require. */
    val byRules: Boolean
        get() = ruleBlockers.isNotEmpty() || failing.any { it.required } || pending.any { it.required || it.expected }

    companion object {
        private val PASSING_CONCLUSIONS = setOf("success", "neutral", "skipped")

        /** Conclusions of checks that did not run to completion: re-running them on GitHub may be all it takes. */
        val INCOMPLETE_CONCLUSIONS = setOf("startup_failure", "cancelled", "timed_out", "stale")

        /** What the [detail] of a summary read through the Actions API ends with. */
        const val VIA_ACTIONS_NOTE = " (read through the Actions API; checks from other apps are not seen)"

        /** How many workflow runs' jobs a read through the Actions API reads at most (the newest). */
        private const val MAX_JOB_READS = 30

        /** The workflow runs that count: the latest (highest id) per workflow and event, oldest first. */
        private fun latestPerWorkflow(workflowRuns: List<GhWorkflowRun>): List<GhWorkflowRun> =
            workflowRuns.groupBy { it.workflowId to it.event }.values.map { l -> l.maxBy { it.id } }.sortedBy { it.id }

        /** A check-runs refusal that means "this token cannot read check runs", not a rate limit. */
        private fun isCheckRunsRefusal(e: GitHubException) = e.status == 403 && !(e.message ?: "").contains("rate limit", ignoreCase = true)

        /**
         * `failed` if any status is `failure`/`error`, any completed check run did not pass or any completed workflow run
         * did not pass; else `pending` if any status is `pending`, any check run or workflow run is not completed or a
         * check [rules] require has not reported (a commit status with that context or a check run with that name); else
         * `passed`, or `none` when there are no checks. Of [workflowRuns], only the latest (highest id) per workflow and
         * event counts; a workflow run is never a required check.
         */
        fun of(
            status: GhCombinedStatus, runs: List<GhCheckRun>, workflowRuns: List<GhWorkflowRun> = emptyList(), rules: GhBranchRules? = null,
        ): ChecksSummary {
            val required = rules?.requiredChecks.orEmpty()
            val failing = mutableListOf<CheckItem>()
            val pending = mutableListOf<CheckItem>()
            var passed = 0
            for (st in status.statuses) when (st.state) {
                "success" -> passed++
                "failure", "error" -> failing += CheckItem(st.context, st.targetUrl, st.state, required = st.context in required)
                else -> pending += CheckItem(st.context, st.targetUrl, required = st.context in required)
            }
            for (run in runs) when {
                run.status != "completed" -> pending += CheckItem(run.name, run.htmlUrl, required = run.name in required)
                run.conclusion in PASSING_CONCLUSIONS -> passed++
                else -> failing += CheckItem(run.name, run.htmlUrl, run.conclusion ?: "unknown", required = run.name in required)
            }
            for (wr in latestPerWorkflow(workflowRuns)) {
                val name = wr.name?.takeIf { it.isNotBlank() } ?: "workflow ${wr.workflowId}"
                when {
                    wr.status != "completed" -> pending += CheckItem(name, wr.htmlUrl)
                    wr.conclusion in PASSING_CONCLUSIONS -> passed++
                    else -> failing += CheckItem(name, wr.htmlUrl, wr.conclusion ?: "unknown")
                }
            }
            // More statuses than were listed: the combined state still covers them.
            if (status.totalCount > status.statuses.size) when (status.state) {
                "failure", "error" -> if (failing.isEmpty()) failing += CheckItem("commit status", null, status.state)
                "pending" -> if (pending.isEmpty()) pending += CheckItem("commit status")
            }
            // A required check that has not reported on this commit at all: pending, never "none".
            val reported = status.statuses.map { it.context }.toSet() + runs.map { it.name }
            for (c in required) if (c !in reported) pending += CheckItem(c, required = true, expected = true)
            fun names(l: List<CheckItem>) =
                l.map { if (it.expected) "${it.name} (not reported yet)" else it.name }.distinct().joinToString(", ").take(500)
            fun distinct(l: List<CheckItem>) = l.distinctBy { it.name to it.conclusion }
            val f = distinct(failing)
            val p = distinct(pending)
            val total = passed + f.size + p.size
            return when {
                f.isNotEmpty() -> ChecksSummary("failed", "Failed: ${names(f)}", f, p, passed, total, rules = rules)
                p.isNotEmpty() -> ChecksSummary("pending", "Pending: ${names(p)}", pending = p, passed = passed, total = total, rules = rules)
                passed == 0 -> ChecksSummary("none", "No checks", rules = rules)
                else -> ChecksSummary("passed", "$passed check${if (passed == 1) "" else "s"} passed", passed = passed, total = total, rules = rules)
            }
        }

        /**
         * Reads the checks on [sha] of [repo] (commit statuses, check runs and GitHub Actions workflow runs) and sums them
         * up with [of]: the one rule set for runs and releases. With [base] (the pull request's base branch) the branch's
         * rules are read too ([GitHubClient.branchRules]); a failed read of them is passed to [onRulesError] and the
         * checks are judged without rules (GitHub's own refusal of the merge covers that case). With [pr] and rules that
         * require approving reviews, its reviews are counted, and a merge queue is a blocker too ([ruleBlockers]).
         * A refused or failed read of the statuses throws. When GitHub refuses the check runs with 403 (not a rate limit;
         * fine-grained tokens have no Checks permission), the refusal is remembered for the token and repository
         * ([GitHubClient.rememberCheckRunsRefused]) and the jobs of the latest workflow run per workflow and event
         * ([GitHubClient.workflowRunJobs], at most 30 runs) stand in for the check runs: the summary then has
         * [viaActions] and its detail ends with [VIA_ACTIONS_NOTE]. While a refusal is remembered the check runs are not
         * asked for at all. Any other failed read of the check runs throws. On the normal path a refused or failed read
         * of the workflow runs alone is passed to [onWorkflowRunsError] and ignored (a token without Actions access still
         * sees statuses and check runs); through the Actions API a failed read of the workflow runs or of any jobs throws,
         * so a token that can read neither is never judged as having no checks. Blocking.
         */
        fun read(
            client: GitHubClient, org: String, repo: String, sha: String,
            base: String? = null, pr: Int? = null, prRef: String = "#$pr", onRulesError: (Exception) -> Unit = {},
            onWorkflowRunsError: (Exception) -> Unit = {},
        ): ChecksSummary {
            val status = client.combinedStatus(org, repo, sha)
            val checkRuns: List<GhCheckRun>? = if (client.checkRunsRefused(org, repo)) null else try {
                client.checkRuns(org, repo, sha)
            } catch (e: GitHubException) {
                if (!isCheckRunsRefusal(e)) throw e
                client.rememberCheckRunsRefused(org, repo)
                null
            }
            val viaActions = checkRuns == null
            val workflowRuns = if (viaActions) client.workflowRuns(org, repo, sha) else try {
                client.workflowRuns(org, repo, sha)
            } catch (e: Exception) {
                onWorkflowRunsError(e)
                emptyList()
            }
            val runs = checkRuns
                ?: latestPerWorkflow(workflowRuns).sortedByDescending { it.id }.take(MAX_JOB_READS)
                    .flatMap { client.workflowRunJobs(org, repo, it.id) }
            val rules = base?.let {
                try {
                    client.branchRules(org, repo, it)
                } catch (e: Exception) {
                    onRulesError(e)
                    null
                }
            }
            val judged = of(status, runs, workflowRuns, rules).copy(source = ChecksSource(status, runs, workflowRuns))
            val summary = if (viaActions) judged.copy(viaActions = true, detail = judged.detail.take(400) + VIA_ACTIONS_NOTE) else judged
            if (rules == null || base == null) return summary
            val blockers = mutableListOf<String>()
            if (rules.requiredApprovals > 0 && pr != null) {
                val have = try {
                    client.approvingReviews(org, repo, pr)
                } catch (e: Exception) {
                    onRulesError(e)
                    null
                }
                if (have != null && have < rules.requiredApprovals) {
                    blockers += "Pull request $prRef needs ${rules.requiredApprovals} approving review${if (rules.requiredApprovals == 1) "" else "s"} " +
                        "and has $have. ${byRulesOn(base)}"
                }
            }
            if (rules.mergeQueue) blockers += "`$base` uses a merge queue, which Agern cannot merge through. ${byRulesOn(base)}"
            return summary.copy(ruleBlockers = blockers)
        }

        /** "(required by the repository's rules on `<base>`)": how every rule blocker ends. */
        fun byRulesOn(base: String) = "(required by the repository's rules on `$base`)"
    }
}

/** The statuses, check runs and workflow runs [ChecksSummary.read] judged one commit by. */
data class ChecksSource(val status: GhCombinedStatus, val checkRuns: List<GhCheckRun>, val workflowRuns: List<GhWorkflowRun>)

/**
 * What a merge GitHub refused means (docs/ARCHITECTURE.md §6 "GitHub refuses the merge"): every refusal that becomes a
 * notice, a run error, a comment or an API message goes through [classify], after the callers' own handling of 409,
 * conflicts, "not allowed" and "can't be rebased".
 */
object MergeRefusal {
    enum class Kind { REQUIRED_CHECKS, REVIEW, RULE, OTHER }

    /** [text]: what to show; [cleaned]: GitHub's message on one line without the client's prefix. */
    data class Classified(val kind: Kind, val text: String, val cleaned: String)

    private val PREFIX = Regex("""^GitHub\b.*?\bfailed:\s*\d{3}\s*""")
    private val COUNTS = Regex("""(\d+)\s+of\s+(\d+)\s+required status checks? (?:have|has) not succeeded""", RegexOption.IGNORE_CASE)
    private val REVIEW = Regex("""approving review|reviews? (is |are )?required|changes requested""", RegexOption.IGNORE_CASE)
    private val EXPECTED = Regex("""(\d+)\s+expected""", RegexOption.IGNORE_CASE)

    /** [message] on one line: whitespace (and literal `\n`, `\r`, `\t` sequences) collapsed, the `GitHub … failed: <status> ` prefix dropped. */
    fun clean(message: String?): String {
        val oneLine = (message ?: "").replace(Regex("""\\[nrt]"""), " ").replace(Regex("""\s+"""), " ").trim()
        return oneLine.replaceFirst(PREFIX, "").trim().ifEmpty { oneLine }
    }

    /** Classifies GitHub's refusal [message] of a merge of pull request [prRef] into [base] and explains it. */
    fun classify(message: String?, base: String, prRef: String): Classified {
        val cleaned = clean(message)
        val lower = cleaned.lowercase()
        return when {
            "required status check" in lower -> {
                val counts = COUNTS.find(cleaned)
                val text = if (counts != null) {
                    val (n, m) = counts.destructured
                    val k = EXPECTED.find(cleaned)?.groupValues?.get(1)
                    "GitHub's rules on `$base` require $m status checks; $n have not succeeded yet" +
                        (k?.let { " ($it have not reported)" } ?: "") + "."
                } else "GitHub's rules on `$base` require status checks that have not succeeded yet."
                Classified(Kind.REQUIRED_CHECKS, text, cleaned)
            }
            // Not "Review and try the merge again" (the base moved): only a missing approving review.
            REVIEW.containsMatchIn(cleaned) -> Classified(
                Kind.REVIEW,
                "GitHub's rules on `$base` require an approving review of pull request $prRef. Ask a reviewer to approve it on GitHub, then approve again.",
                cleaned,
            )
            "rule violations" in lower || "protected branch" in lower -> Classified(
                Kind.RULE, "GitHub's rules on `$base` refused the merge of pull request $prRef: ${cleaned.trimEnd('.')}. Ask a repository admin.", cleaned,
            )
            else -> Classified(Kind.OTHER, "Merging pull request $prRef failed: $cleaned", cleaned)
        }
    }
}

/** Everything the factory needs from GitHub, always acting with one user's token. */
interface GitHubClient {
    fun currentUser(): GhUser
    fun listOrgRepos(org: String): List<GhRepo>
    /** null when the repository does not exist or the token cannot read it. */
    fun getRepo(org: String, repo: String): GhRepo?
    fun listIssues(org: String, repo: String, state: String): List<GhIssue>
    fun getIssue(org: String, repo: String, number: Int): GhIssue?
    fun listComments(org: String, repo: String, number: Int): List<GhComment>
    fun createIssue(org: String, repo: String, title: String, body: String, labels: List<String>): GhIssue
    fun comment(org: String, repo: String, number: Int, body: String)
    /** Comments on issue or pull request [number] and returns the new comment's id. */
    fun createComment(org: String, repo: String, number: Int, body: String): Long
    /** Replaces the body of comment [commentId]; a deleted comment surfaces as [GitHubException] with status 404. */
    fun updateComment(org: String, repo: String, commentId: Long, body: String)
    /**
     * Writes [files] (path → bytes) in one commit to [branch] through the Git Data API and returns the commit's sha. The
     * branch is created as a root commit when it does not exist; otherwise the commit has its tip as parent and its tree
     * as base, and the branch moves by fast-forward only. A rejected move is retried from the new tip, at most 3 times.
     * Never touches another branch (docs/ARCHITECTURE.md §6 "Screenshots").
     */
    fun uploadFiles(org: String, repo: String, branch: String, files: Map<String, ByteArray>, message: String): String
    fun addLabels(org: String, repo: String, number: Int, labels: List<String>)
    fun removeLabel(org: String, repo: String, number: Int, label: String)
    fun closeIssue(org: String, repo: String, number: Int)
    fun findOpenPull(org: String, repo: String, branch: String): GhPull?
    fun createPull(org: String, repo: String, head: String, base: String, title: String, body: String): GhPull
    /**
     * Squash-merges a pull request. [expectedHeadSha], when given, makes GitHub refuse (409) if the head branch moved
     * since it was read; [message], when given, is the squash commit's message (e.g. `Co-authored-by` lines); refusals
     * surface as [GitHubException].
     */
    fun squashMerge(org: String, repo: String, number: Int, title: String, expectedHeadSha: String? = null, message: String? = null)
    /** A file's raw content on [ref] (a branch name), or null when it does not exist there. */
    fun getFile(org: String, repo: String, path: String, ref: String): String?
    /** A file's raw bytes on [ref], at most [maxBytes] of them (the rest is not read); null when the file does not exist. */
    fun getFileBytes(org: String, repo: String, path: String, ref: String, maxBytes: Long): ByteArray?
    /** The commit a branch points at; null when the branch does not exist. */
    fun branchSha(org: String, repo: String, branch: String): String?
    /** Creates [branch] at [sha]. An existing branch surfaces as [GitHubException] 422. */
    fun createBranch(org: String, repo: String, branch: String, sha: String)
    /**
     * The commit tag [tag] points at, an annotated tag peeled to its commit; null when the tag does not exist
     * (docs/ARCHITECTURE.md §6 "Tag and GitHub release").
     */
    fun tagCommit(org: String, repo: String, tag: String): String?
    /** Creates the lightweight tag `refs/tags/<tag>` at [sha]. An existing tag surfaces as [GitHubException] 422. */
    fun createTag(org: String, repo: String, tag: String, sha: String)
    /** The GitHub release of [tag]; null when there is none. */
    fun releaseByTag(org: String, repo: String, tag: String): GhRelease?
    /** Creates a published GitHub release (no draft, no pre-release) for the existing [tag]. An existing one surfaces as 422. */
    fun createRelease(org: String, repo: String, tag: String, name: String, body: String): GhRelease
    /** One pull request with its mergeability; null when it does not exist. */
    fun getPull(org: String, repo: String, number: Int): GhPullInfo?
    /**
     * The pull requests whose base is [base] (`GET /repos/{o}/{r}/pulls?base=…&state=…`), most recently updated first, at
     * most 300 (3 pages of 100).
     */
    fun listPulls(org: String, repo: String, base: String, state: String = "all"): List<GhPullListItem>
    /**
     * Requests [reviewers] (GitHub logins) and [teamReviewers] (team slugs of [org]) on pull request [number]
     * (`POST /repos/{o}/{r}/pulls/{n}/requested_reviewers`). Nothing is sent when both are empty.
     */
    fun requestReviewers(org: String, repo: String, number: Int, reviewers: List<String>, teamReviewers: List<String>)
    /** Replaces a pull request's title and body. */
    fun updatePull(org: String, repo: String, number: Int, title: String, body: String)
    /** Closes pull request [number] without merging it; its head branch stays. */
    fun closePull(org: String, repo: String, number: Int)
    /**
     * Merges a pull request without squashing: [method] is `rebase` or `merge` (a merge commit titled [commitTitle]).
     * [expectedHeadSha], when given, makes GitHub refuse (409) if the head branch moved since it was read. Returns the
     * resulting commit's SHA when GitHub reports it. Refusals surface as [GitHubException] (405 not mergeable or method
     * not allowed, 409 head moved).
     */
    fun mergePull(org: String, repo: String, number: Int, method: String, commitTitle: String?, expectedHeadSha: String?): String?
    /** Deletes [branch]. A branch that does not exist is not an error. */
    fun deleteBranch(org: String, repo: String, branch: String)
    /** The combined commit status of [sha] (the latest status per context). */
    fun combinedStatus(org: String, repo: String, sha: String): GhCombinedStatus
    /** The latest check runs of [sha] (at most a few hundred). */
    fun checkRuns(org: String, repo: String, sha: String): List<GhCheckRun>
    /** The GitHub Actions workflow runs of head commit [sha] (at most 100, newest first). */
    fun workflowRuns(org: String, repo: String, sha: String): List<GhWorkflowRun>
    /**
     * The jobs of the latest attempt of workflow run [runId] (at most a few hundred), as check runs: each job is the
     * check run of the same name. Needs only Actions read, unlike [checkRuns].
     */
    fun workflowRunJobs(org: String, repo: String, runId: Long): List<GhCheckRun>
    /** Whether GitHub refused this token the check runs of [repo] recently ([CheckRunsRefusals]). */
    fun checkRunsRefused(org: String, repo: String): Boolean = false
    /** Remembers that GitHub refused this token the check runs of [repo] (403), for a while ([CheckRunsRefusals]). */
    fun rememberCheckRunsRefused(org: String, repo: String) {}
    /**
     * The rules that apply to [branch] (`GET /repos/{o}/{r}/rules/branches/{branch}`); [GhBranchRules.NONE] when there
     * are none (404 included, and a private repository whose plan has no rules, [rulesNotInPlan]). Other refusals surface
     * as [GitHubException].
     */
    fun branchRules(org: String, repo: String, branch: String): GhBranchRules = GhBranchRules.NONE
    /**
     * The last [maxBytes] of the log of job [jobId] as text (`GET …/actions/jobs/{id}/logs`); null when GitHub has no log
     * for it any more (404, 410). The log is untrusted and never stored. Other refusals surface as [GitHubException].
     */
    fun jobLogTail(org: String, repo: String, jobId: Long, maxBytes: Int): String? =
        throw GitHubException(501, "Reading job logs is not supported")
    /**
     * Re-runs workflow run [runId]: its failed and cancelled jobs ([failedOnly], `POST …/rerun-failed-jobs`) or all of it
     * (`POST …/rerun`, for a startup failure, which has no jobs). Refusals surface as [GitHubException].
     */
    fun rerunWorkflowRun(org: String, repo: String, runId: Long, failedOnly: Boolean): Unit =
        throw GitHubException(501, "Re-running workflow runs is not supported")
    /** How many users approve pull request [number] ([GhBranchRules.approvals] over its reviews). */
    fun approvingReviews(org: String, repo: String, number: Int): Int = 0
    /**
     * Compares [head] (a commit SHA) with [base] (a branch or commit): `GET /repos/{o}/{r}/compare/{base}...{head}`. Bound
     * to that commit, whatever the pull request's head is meanwhile. Refusals surface as [GitHubException].
     */
    fun compare(org: String, repo: String, base: String, head: String): GhComparison
    /** Whether commit [sha] exists in [repo] (`GET /repos/{o}/{r}/commits/{sha}`: 404 and 422 mean it does not). */
    fun commitExists(org: String, repo: String, sha: String): Boolean
    /** The commit the gitlink (submodule pointer) at [path] points at on [ref]; null when [path] is no gitlink there. */
    fun gitlinkAt(org: String, repo: String, path: String, ref: String): String?
    /**
     * Creates (without moving any branch) a commit with the single parent [parentSha] whose tree is the parent's with
     * the gitlink at [path] set to [sha] (Git Data API: tree with `base_tree`, then commit). Returns the new commit's SHA.
     */
    fun createGitlinkCommit(org: String, repo: String, parentSha: String, path: String, sha: String, message: String): String =
        createGitlinksCommit(org, repo, parentSha, mapOf(path to sha), message)
    /**
     * Creates (without moving any branch) a commit with the single parent [parentSha] whose tree is the parent's with
     * every gitlink in [links] (path → commit) set, in one tree. Returns the new commit's SHA.
     */
    fun createGitlinksCommit(org: String, repo: String, parentSha: String, links: Map<String, String>, message: String): String
    /**
     * Moves the existing [branch] to [sha]. With [force] (the default) also when that is not a fast-forward; without,
     * GitHub refuses (422) an update that is not a fast-forward, e.g. because the branch moved meanwhile.
     */
    fun forceUpdateBranch(org: String, repo: String, branch: String, sha: String, force: Boolean = true)
    /** The repository's issue labels (at most a few thousand). */
    fun listLabels(org: String, repo: String): List<GhLabel>
    /**
     * Creates the issue label [name] with [color] (6 hex digits) and [description]. False when a label of that name
     * already exists (422 `already_exists`); other refusals surface as [GitHubException] (403/404: no permission).
     */
    fun createLabel(org: String, repo: String, name: String, color: String, description: String): Boolean
    /**
     * This token's REST (`core`) and GraphQL limits from `GET /rate_limit`; null when GitHub has rate limiting off
     * (GitHub Enterprise) or the implementation does not know them.
     */
    fun rateLimit(): GhRateLimits? = null
    /**
     * Creates a repository in [org] (`POST /orgs/{org}/repos`): [visibility] `private`, `internal` or `public`; [autoInit]
     * adds a README. Refusals surface as [GitHubException] with [GitHubException.details]. There is deliberately no call
     * that deletes or renames a repository.
     */
    fun createOrgRepo(
        org: String, name: String, description: String?, visibility: String, autoInit: Boolean,
        gitignoreTemplate: String?, licenseTemplate: String?,
    ): GhRepo
    /** Creates [name] in [org] from the template repository [org]/[template] (`POST /repos/{org}/{template}/generate`). */
    fun createRepoFromTemplate(org: String, template: String, name: String, description: String?, private: Boolean): GhRepo
    /** GitHub's `.gitignore` template names (`GET /gitignore/templates`). */
    fun gitignoreTemplates(): List<String> = emptyList()
    /** GitHub's commonly used licenses (`GET /licenses`). */
    fun licenses(): List<GhLicense> = emptyList()
    /** Whether `GET /orgs/{org}` reports `members_can_create_internal_repositories == true`; false when unknown or refused. */
    fun orgAllowsInternal(org: String): Boolean = false
}

/** The merge methods [GitHubClient.mergePull] accepts: never `squash`. */
val NON_SQUASH_MERGE_METHODS = setOf("rebase", "merge")

/** Creates clients per token. Real implementation talks to the REST API; tests and dev mode use [FakeGitHub]. */
interface GitHub {
    fun client(token: String): GitHubClient
    /** Clone URL for a repo (no credentials in it; auth is injected via environment). */
    fun cloneUrl(org: String, repo: String): String
    /** The web address that serves the raw bytes of [path] at commit [sha] (for images in comments). */
    fun blobUrl(org: String, repo: String, sha: String, path: String): String
    /** The web page of tag [tag] (`…/releases/tag/<tag>`, each `/`-separated segment URL-encoded). */
    fun tagUrl(org: String, repo: String, tag: String): String
    val isFake: Boolean get() = false

    companion object {
        /** [tag] in a URL path: each segment encoded, the `/` between them kept. */
        fun encodePath(tag: String): String =
            tag.split('/').joinToString("/") { java.net.URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") }
    }
}

/**
 * GitHub's REST API. Every exchange goes through one function that reports its outcome to [health] (docs/ARCHITECTURE.md
 * §6 "GitHub status"), when given.
 */
class HttpGitHub(
    private val apiUrl: String = "https://api.github.com",
    private val webUrl: String = "https://github.com",
    private val health: GitHubHealth? = null,
) : GitHub {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build()
    /**
     * For job logs: GitHub answers with a redirect to a short-lived URL on another host, which is followed by hand without
     * the token ([GitHubClient.jobLogTail]).
     */
    private val httpNoRedirect = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    /** Tokens GitHub refused check runs, per repository, shared by every client of this instance. */
    private val checkRunsRefusals = CheckRunsRefusals()

    override fun client(token: String): GitHubClient = Client(token)
    override fun cloneUrl(org: String, repo: String) = "$webUrl/$org/$repo.git"
    override fun blobUrl(org: String, repo: String, sha: String, path: String) = "$webUrl/$org/$repo/blob/$sha/$path?raw=true"
    override fun tagUrl(org: String, repo: String, tag: String) = "$webUrl/$org/$repo/releases/tag/${GitHub.encodePath(tag)}"

    private inner class Client(private val token: String) : GitHubClient {
        /** The token's fingerprint for the rate-limit observations; the token itself never reaches [health]. */
        private val fingerprint: String? by lazy { if (health == null) null else GitHubHealth.fingerprint(token) }
        /** The token's fingerprint for [checkRunsRefusals], whether or not [health] is set. */
        private val refusalKey: String by lazy { GitHubHealth.fingerprint(token) }

        override fun checkRunsRefused(org: String, repo: String) = checkRunsRefusals.refused(refusalKey, org, repo)
        override fun rememberCheckRunsRefused(org: String, repo: String) = checkRunsRefusals.remember(refusalKey, org, repo)

        private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

        private fun request(method: String, path: String, body: JsonObject? = null, accept: String = "application/vnd.github+json"): HttpRequest {
            val b = HttpRequest.newBuilder(URI.create(if (path.startsWith("http")) path else apiUrl.trimEnd('/') + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer $token")
                .header("Accept", accept)
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "agern")
            val pub = if (body != null) HttpRequest.BodyPublishers.ofString(body.toString()) else HttpRequest.BodyPublishers.noBody()
            if (body != null) b.header("Content-Type", "application/json")
            b.method(method, pub)
            return b.build()
        }

        /**
         * The one place an HTTP exchange with GitHub happens: sends [req] and records the outcome (the answer's status,
         * headers and [bodyMessage], or the exception, which is rethrown unchanged).
         */
        private fun <T> exchange(
            req: HttpRequest, path: String, handler: HttpResponse.BodyHandler<T>, client: HttpClient = http,
            bodyMessage: (HttpResponse<T>) -> String?,
        ): HttpResponse<T> {
            val r = try {
                client.send(req, handler)
            } catch (e: Throwable) {
                health?.recordHttpFailure(relative(path), e)
                throw e
            }
            health?.let { h ->
                val msg = if (r.statusCode() >= 400) runCatching { bodyMessage(r) }.getOrNull() else null
                h.recordHttp(relative(path), r.statusCode(), { name -> r.headers().firstValue(name).orElse(null) }, msg, fingerprint)
            }
            return r
        }

        /** [path] without the API base when it is an absolute URL on it (pagination links). */
        private fun relative(path: String): String {
            val base = apiUrl.trimEnd('/')
            return if (path.startsWith("$base/")) path.removePrefix(base) else path
        }

        private fun send(method: String, path: String, body: JsonObject? = null, accept: String = "application/vnd.github+json"): HttpResponse<String> =
            exchange(request(method, path, body, accept), path, HttpResponse.BodyHandlers.ofString()) { messageOf(it.body()) }

        private fun ok(r: HttpResponse<String>, what: String): String {
            if (r.statusCode() in 200..299) return r.body()
            throw failure(r.statusCode(), r.body(), what, r.headers())
        }

        /** GitHub's `message` of an error body; null when the body is no JSON object with a string `message`. */
        private fun messageOf(body: String?): String? = runCatching {
            ((AppJson.parseToJsonElement(body ?: return null) as? JsonObject)?.get("message") as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content
        }.getOrNull()

        private fun failure(status: Int, body: String, what: String, headers: java.net.http.HttpHeaders): GitHubException {
            val requestId = GitHubHealth.validRequestId(headers.firstValue(GitHubHealth.REQUEST_ID_HEADER).orElse(null))
            if (status >= 500) return GitHubFailure.serverError(what, status, requestId, messageOf(body), health?.org ?: "")
            // The decoded string: its JSON encoding would keep newlines as a literal backslash-n.
            val msg = messageOf(body)
            return GitHubException(status, "GitHub $what failed: $status ${msg ?: ""}".trim(), requestId, githubErrorDetails(body))
        }

        private fun nextLink(r: HttpResponse<String>): String? =
            r.headers().firstValue("link").orElse(null)?.split(',')?.firstOrNull { it.contains("rel=\"next\"") }
                ?.substringAfter('<')?.substringBefore('>')

        private fun <T> paged(path: String, ser: kotlinx.serialization.KSerializer<T>, maxPages: Int = 10): List<T> {
            val out = mutableListOf<T>()
            var url: String? = path
            var pages = 0
            while (url != null && pages < maxPages) {
                val r = send("GET", url)
                out += AppJson.decodeFromString(ListSerializer(ser), ok(r, "GET $path"))
                url = nextLink(r)
                pages++
            }
            return out
        }

        override fun currentUser(): GhUser {
            val r = send("GET", "/user")
            return AppJson.decodeFromString(GhUser.serializer(), ok(r, "GET /user"))
                .copy(scopes = parseOAuthScopes(r.headers().firstValue("x-oauth-scopes").orElse(null)))
        }

        override fun listOrgRepos(org: String) = paged("/orgs/${enc(org)}/repos?per_page=100&sort=pushed", GhRepo.serializer())

        override fun getRepo(org: String, repo: String): GhRepo? {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}")
            if (r.statusCode() == 404 || r.statusCode() == 403 || r.statusCode() == 401) return null
            return AppJson.decodeFromString(GhRepo.serializer(), ok(r, "GET repo"))
        }

        override fun listIssues(org: String, repo: String, state: String) =
            paged("/repos/${enc(org)}/${enc(repo)}/issues?state=${enc(state)}&per_page=100", GhIssue.serializer(), maxPages = 5)
                .filter { it.pullRequest == null }

        override fun getIssue(org: String, repo: String, number: Int): GhIssue? {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/issues/$number")
            if (r.statusCode() == 404 || r.statusCode() == 410) return null
            return AppJson.decodeFromString(GhIssue.serializer(), ok(r, "GET issue")).takeIf { it.pullRequest == null }
        }

        override fun listComments(org: String, repo: String, number: Int) =
            paged("/repos/${enc(org)}/${enc(repo)}/issues/$number/comments?per_page=100", GhComment.serializer(), maxPages = 3)

        override fun createIssue(org: String, repo: String, title: String, body: String, labels: List<String>): GhIssue {
            val payload = buildJsonObject {
                put("title", title); put("body", body)
                putJsonArray("labels") { labels.forEach { add(it) } }
            }
            return AppJson.decodeFromString(GhIssue.serializer(), ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/issues", payload), "create issue"))
        }

        override fun comment(org: String, repo: String, number: Int, body: String) {
            ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/issues/$number/comments", buildJsonObject { put("body", body) }), "comment")
        }

        override fun createComment(org: String, repo: String, number: Int, body: String): Long {
            val r = ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/issues/$number/comments", buildJsonObject { put("body", body) }), "comment")
            return shaOf(r, "id")?.toLongOrNull() ?: throw GitHubException(502, "GitHub comment returned no id")
        }

        override fun updateComment(org: String, repo: String, commentId: Long, body: String) {
            ok(send("PATCH", "/repos/${enc(org)}/${enc(repo)}/issues/comments/$commentId", buildJsonObject { put("body", body) }), "update comment")
        }

        override fun uploadFiles(org: String, repo: String, branch: String, files: Map<String, ByteArray>, message: String): String {
            require(files.isNotEmpty()) { "No file to upload" }
            val base = "/repos/${enc(org)}/${enc(repo)}/git"
            // The blobs do not depend on the tip: created once, reused by every attempt.
            val blobs = files.mapValues { (_, bytes) ->
                shaOf(ok(send("POST", "$base/blobs", buildJsonObject {
                    put("content", java.util.Base64.getEncoder().encodeToString(bytes)); put("encoding", "base64")
                }), "create blob"), "sha") ?: throw GitHubException(502, "GitHub create blob returned no sha")
            }
            var last: GitHubException? = null
            repeat(3) {
                val tip = branchSha(org, repo, branch)
                val parentTree = tip?.let {
                    shaOf(ok(send("GET", "$base/commits/${enc(it)}"), "GET commit"), "tree", "sha")
                        ?: throw GitHubException(502, "GitHub GET commit returned no tree")
                }
                val tree = shaOf(ok(send("POST", "$base/trees", buildJsonObject {
                    parentTree?.let { put("base_tree", it) }
                    putJsonArray("tree") {
                        for ((path, sha) in blobs) {
                            add(buildJsonObject { put("path", path); put("mode", "100644"); put("type", "blob"); put("sha", sha) })
                        }
                    }
                }), "create tree"), "sha") ?: throw GitHubException(502, "GitHub create tree returned no sha")
                val commit = shaOf(ok(send("POST", "$base/commits", buildJsonObject {
                    put("message", message)
                    put("tree", tree)
                    putJsonArray("parents") { tip?.let { add(it) } }
                }), "create commit"), "sha") ?: throw GitHubException(502, "GitHub create commit returned no sha")
                try {
                    if (tip == null) createBranch(org, repo, branch, commit) else forceUpdateBranch(org, repo, branch, commit, force = false)
                    return commit
                } catch (e: GitHubException) {
                    // 422: the branch was created or moved meanwhile; try again from its new tip.
                    if (e.status != 422) throw e
                    last = e
                }
            }
            throw last ?: GitHubException(409, "GitHub update branch failed")
        }

        override fun addLabels(org: String, repo: String, number: Int, labels: List<String>) {
            ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/issues/$number/labels",
                buildJsonObject { putJsonArray("labels") { labels.forEach { add(it) } } }), "add labels")
        }

        override fun removeLabel(org: String, repo: String, number: Int, label: String) {
            val r = send("DELETE", "/repos/${enc(org)}/${enc(repo)}/issues/$number/labels/${enc(label)}")
            if (r.statusCode() != 404) ok(r, "remove label")
        }

        override fun closeIssue(org: String, repo: String, number: Int) {
            ok(send("PATCH", "/repos/${enc(org)}/${enc(repo)}/issues/$number",
                buildJsonObject { put("state", "closed"); put("state_reason", "completed") }), "close issue")
        }

        override fun findOpenPull(org: String, repo: String, branch: String): GhPull? {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/pulls?state=open&head=${enc("$org:$branch")}")
            return AppJson.decodeFromString(ListSerializer(GhPull.serializer()), ok(r, "list pulls")).firstOrNull()
        }

        override fun createPull(org: String, repo: String, head: String, base: String, title: String, body: String): GhPull {
            val payload = buildJsonObject { put("title", title); put("head", head); put("base", base); put("body", body) }
            return AppJson.decodeFromString(GhPull.serializer(), ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/pulls", payload), "create pull request"))
        }

        override fun getFile(org: String, repo: String, path: String, ref: String): String? {
            val p = path.split('/').joinToString("/") { enc(it) }
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/contents/$p?ref=${enc(ref)}", accept = "application/vnd.github.raw+json")
            if (r.statusCode() == 404) return null
            return ok(r, "GET contents")
        }

        override fun getFileBytes(org: String, repo: String, path: String, ref: String, maxBytes: Long): ByteArray? {
            val p = path.split('/').joinToString("/") { enc(it) }
            val path = "/repos/${enc(org)}/${enc(repo)}/contents/$p?ref=${enc(ref)}"
            val req = request("GET", path, accept = "application/vnd.github.raw+json")
            // The body is a stream that is read only below: GitHub's message is not known when the exchange is recorded.
            val r = exchange(req, path, HttpResponse.BodyHandlers.ofInputStream()) { null }
            // Closing the stream early drops the rest of the body: never more than the limit is read.
            return r.body().use { body ->
                when (r.statusCode()) {
                    404 -> null
                    in 200..299 -> body.readNBytes(maxBytes.coerceIn(0, Int.MAX_VALUE.toLong() - 8).toInt())
                    else -> throw failure(r.statusCode(), String(body.readNBytes(64 * 1024), Charsets.UTF_8), "GET contents", r.headers())
                }
            }
        }

        override fun squashMerge(org: String, repo: String, number: Int, title: String, expectedHeadSha: String?, message: String?) {
            ok(send("PUT", "/repos/${enc(org)}/${enc(repo)}/pulls/$number/merge",
                buildJsonObject {
                    put("merge_method", "squash"); put("commit_title", title)
                    if (message != null) put("commit_message", message)
                    if (expectedHeadSha != null) put("sha", expectedHeadSha)
                }), "merge pull request")
        }

        /** A branch name in a URL path: each segment encoded, the `/` between them kept. */
        private fun encBranch(branch: String) = branch.split('/').joinToString("/") { enc(it) }

        override fun branchSha(org: String, repo: String, branch: String): String? {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/git/ref/heads/${encBranch(branch)}")
            if (r.statusCode() == 404) return null
            val o = AppJson.parseToJsonElement(ok(r, "get branch")) as? JsonObject ?: return null
            return ((o["object"] as? JsonObject)?.get("sha") as? kotlinx.serialization.json.JsonPrimitive)?.content
        }

        override fun createBranch(org: String, repo: String, branch: String, sha: String) {
            ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/git/refs",
                buildJsonObject { put("ref", "refs/heads/$branch"); put("sha", sha) }), "create branch")
        }

        override fun tagCommit(org: String, repo: String, tag: String): String? {
            val base = "/repos/${enc(org)}/${enc(repo)}/git"
            val r = send("GET", "$base/ref/tags/${encBranch(tag)}")
            if (r.statusCode() == 404) return null
            var body = ok(r, "get tag")
            // An annotated tag points at a tag object: follow it to the commit (a tag of a tag, at most a few times).
            repeat(MAX_TAG_HOPS) {
                val type = shaOf(body, "object", "type")
                val sha = shaOf(body, "object", "sha") ?: return null
                if (type != "tag") return sha
                body = ok(send("GET", "$base/tags/${enc(sha)}"), "get annotated tag")
            }
            throw GitHubException(422, "Tag `$tag` is nested more than $MAX_TAG_HOPS annotated tags deep")
        }

        override fun createTag(org: String, repo: String, tag: String, sha: String) {
            ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/git/refs",
                buildJsonObject { put("ref", "refs/tags/$tag"); put("sha", sha) }), "create tag")
        }

        override fun releaseByTag(org: String, repo: String, tag: String): GhRelease? {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/releases/tags/${encBranch(tag)}")
            if (r.statusCode() == 404) return null
            return AppJson.decodeFromString(GhRelease.serializer(), ok(r, "get release"))
        }

        override fun createRelease(org: String, repo: String, tag: String, name: String, body: String): GhRelease {
            val payload = buildJsonObject {
                put("tag_name", tag); put("name", name); put("body", body); put("draft", false); put("prerelease", false)
            }
            return AppJson.decodeFromString(GhRelease.serializer(), ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/releases", payload), "create release"))
        }

        override fun getPull(org: String, repo: String, number: Int): GhPullInfo? {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/pulls/$number")
            if (r.statusCode() == 404) return null
            return AppJson.decodeFromString(GhPullInfo.serializer(), ok(r, "GET pull request"))
        }

        override fun compare(org: String, repo: String, base: String, head: String): GhComparison {
            val commits = mutableListOf<String>()
            var first: GhComparisonPage? = null
            var page = 1
            while (true) {
                val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/compare/${enc(base)}...${enc(head)}?per_page=100&page=$page")
                val p = AppJson.decodeFromString(GhComparisonPage.serializer(), ok(r, "compare commits"))
                // The files come with the first page only.
                if (first == null) first = p
                commits += p.commits.map { it.sha }
                if (p.commits.isEmpty() || commits.size >= first.totalCommits || page >= 20) break
                page++
            }
            return GhComparison(
                commits, commits.size == first!!.totalCommits && commits.none { it.isEmpty() },
                first.files, first.files.size < GhComparison.MAX_FILES && first.files.none { it.filename.isEmpty() }, first.behindBy,
            )
        }

        override fun listPulls(org: String, repo: String, base: String, state: String): List<GhPullListItem> = paged(
            "/repos/${enc(org)}/${enc(repo)}/pulls?base=${enc(base)}&state=${enc(state)}&sort=updated&direction=desc&per_page=100",
            GhPullListItem.serializer(), maxPages = 3,
        )

        override fun requestReviewers(org: String, repo: String, number: Int, reviewers: List<String>, teamReviewers: List<String>) {
            if (reviewers.isEmpty() && teamReviewers.isEmpty()) return
            ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/pulls/$number/requested_reviewers",
                buildJsonObject {
                    putJsonArray("reviewers") { reviewers.forEach { add(it) } }
                    putJsonArray("team_reviewers") { teamReviewers.forEach { add(it) } }
                }), "request reviewers")
        }

        override fun updatePull(org: String, repo: String, number: Int, title: String, body: String) {
            ok(send("PATCH", "/repos/${enc(org)}/${enc(repo)}/pulls/$number",
                buildJsonObject { put("title", title); put("body", body) }), "update pull request")
        }

        override fun closePull(org: String, repo: String, number: Int) {
            ok(send("PATCH", "/repos/${enc(org)}/${enc(repo)}/pulls/$number",
                buildJsonObject { put("state", "closed") }), "close pull request")
        }

        override fun mergePull(org: String, repo: String, number: Int, method: String, commitTitle: String?, expectedHeadSha: String?): String? {
            require(method in NON_SQUASH_MERGE_METHODS) { "Unsupported merge method $method" }
            val payload = buildJsonObject {
                put("merge_method", method)
                if (method == "merge" && commitTitle != null) put("commit_title", commitTitle)
                if (expectedHeadSha != null) put("sha", expectedHeadSha)
            }
            val body = ok(send("PUT", "/repos/${enc(org)}/${enc(repo)}/pulls/$number/merge", payload), "merge pull request")
            return runCatching {
                ((AppJson.parseToJsonElement(body) as JsonObject)["sha"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            }.getOrNull()
        }

        override fun deleteBranch(org: String, repo: String, branch: String) {
            val r = send("DELETE", "/repos/${enc(org)}/${enc(repo)}/git/refs/heads/${encBranch(branch)}")
            // Already gone: 404, or 422 "Reference does not exist".
            if (r.statusCode() == 404 || (r.statusCode() == 422 && r.body().contains("Reference does not exist"))) return
            ok(r, "delete branch")
        }

        override fun combinedStatus(org: String, repo: String, sha: String): GhCombinedStatus {
            // per_page caps the statuses listed; the combined state itself covers every context.
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/commits/${enc(sha)}/status?per_page=100")
            return AppJson.decodeFromString(GhCombinedStatus.serializer(), ok(r, "GET commit status"))
        }

        override fun commitExists(org: String, repo: String, sha: String): Boolean {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/commits/${enc(sha)}")
            if (r.statusCode() == 404 || r.statusCode() == 422) return false
            ok(r, "GET commit")
            return true
        }

        override fun gitlinkAt(org: String, repo: String, path: String, ref: String): String? {
            val p = path.split('/').joinToString("/") { enc(it) }
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/contents/$p?ref=${enc(ref)}")
            if (r.statusCode() == 404) return null
            val o = AppJson.parseToJsonElement(ok(r, "GET contents")) as? JsonObject ?: return null
            if ((o["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "submodule") return null
            return (o["sha"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        }

        private fun shaOf(body: String, vararg path: String): String? {
            var e: kotlinx.serialization.json.JsonElement? = AppJson.parseToJsonElement(body)
            for (k in path) e = (e as? JsonObject)?.get(k)
            return (e as? kotlinx.serialization.json.JsonPrimitive)?.content
        }

        override fun createGitlinksCommit(org: String, repo: String, parentSha: String, links: Map<String, String>, message: String): String {
            require(links.isNotEmpty()) { "No gitlink to set" }
            val base = "/repos/${enc(org)}/${enc(repo)}/git"
            val parentTree = shaOf(ok(send("GET", "$base/commits/${enc(parentSha)}"), "GET commit"), "tree", "sha")
                ?: throw GitHubException(502, "GitHub GET commit returned no tree")
            val tree = shaOf(ok(send("POST", "$base/trees", buildJsonObject {
                put("base_tree", parentTree)
                putJsonArray("tree") {
                    for ((path, sha) in links) {
                        add(buildJsonObject { put("path", path); put("mode", "160000"); put("type", "commit"); put("sha", sha) })
                    }
                }
            }), "create tree"), "sha") ?: throw GitHubException(502, "GitHub create tree returned no sha")
            return shaOf(ok(send("POST", "$base/commits", buildJsonObject {
                put("message", message)
                put("tree", tree)
                putJsonArray("parents") { add(parentSha) }
            }), "create commit"), "sha") ?: throw GitHubException(502, "GitHub create commit returned no sha")
        }

        override fun listLabels(org: String, repo: String): List<GhLabel> =
            paged("/repos/${enc(org)}/${enc(repo)}/labels?per_page=100", GhLabel.serializer(), maxPages = 30)

        override fun createLabel(org: String, repo: String, name: String, color: String, description: String): Boolean {
            val r = send("POST", "/repos/${enc(org)}/${enc(repo)}/labels",
                buildJsonObject { put("name", name); put("color", color); put("description", description) })
            if (r.statusCode() == 422 && r.body().contains("already_exists")) return false
            ok(r, "create label")
            return true
        }

        override fun forceUpdateBranch(org: String, repo: String, branch: String, sha: String, force: Boolean) {
            ok(send("PATCH", "/repos/${enc(org)}/${enc(repo)}/git/refs/heads/${encBranch(branch)}",
                buildJsonObject { put("sha", sha); put("force", force) }), "update branch")
        }

        override fun rateLimit(): GhRateLimits? {
            val r = send("GET", "/rate_limit")
            if (r.statusCode() == 404) return null
            val resources = (AppJson.parseToJsonElement(ok(r, "GET rate limit")) as? JsonObject)?.get("resources") as? JsonObject ?: return null
            val now = java.time.Instant.now()
            fun one(name: String): GhRateLimit? {
                val o = resources[name] as? JsonObject ?: return null
                fun n(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                val limit = n("limit") ?: return null
                val remaining = n("remaining") ?: return null
                val reset = n("reset") ?: return null
                return GhRateLimit(limit.toInt(), remaining.toInt(), java.time.Instant.ofEpochSecond(reset), now)
            }
            return GhRateLimits(one("core"), one("graphql"))
        }

        override fun checkRuns(org: String, repo: String, sha: String): List<GhCheckRun> {
            val out = mutableListOf<GhCheckRun>()
            var page = 1
            while (page <= 5) {
                val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/commits/${enc(sha)}/check-runs?filter=latest&per_page=100&page=$page")
                val p = AppJson.decodeFromString(GhCheckRunPage.serializer(), ok(r, "GET check runs"))
                out += p.checkRuns
                if (p.checkRuns.isEmpty() || out.size >= p.totalCount) break
                page++
            }
            return out
        }

        override fun createOrgRepo(
            org: String, name: String, description: String?, visibility: String, autoInit: Boolean,
            gitignoreTemplate: String?, licenseTemplate: String?,
        ): GhRepo {
            val payload = buildJsonObject {
                put("name", name)
                if (description != null) put("description", description)
                put("visibility", visibility)
                put("private", visibility != "public")
                put("auto_init", autoInit)
                if (gitignoreTemplate != null) put("gitignore_template", gitignoreTemplate)
                if (licenseTemplate != null) put("license_template", licenseTemplate)
            }
            return AppJson.decodeFromString(GhRepo.serializer(), ok(send("POST", "/orgs/${enc(org)}/repos", payload), "create repository"))
        }

        override fun createRepoFromTemplate(org: String, template: String, name: String, description: String?, private: Boolean): GhRepo {
            val payload = buildJsonObject {
                put("owner", org)
                put("name", name)
                if (description != null) put("description", description)
                put("private", private)
                put("include_all_branches", false)
            }
            return AppJson.decodeFromString(
                GhRepo.serializer(), ok(send("POST", "/repos/${enc(org)}/${enc(template)}/generate", payload), "create repository from template"),
            )
        }

        override fun gitignoreTemplates(): List<String> =
            AppJson.decodeFromString(ListSerializer(kotlinx.serialization.serializer<String>()), ok(send("GET", "/gitignore/templates"), "GET gitignore templates"))

        override fun licenses(): List<GhLicense> =
            AppJson.decodeFromString(ListSerializer(GhLicense.serializer()), ok(send("GET", "/licenses?per_page=100"), "GET licenses"))

        override fun orgAllowsInternal(org: String): Boolean = runCatching {
            val r = send("GET", "/orgs/${enc(org)}")
            if (r.statusCode() !in 200..299) return@runCatching false
            val v = (AppJson.parseToJsonElement(r.body()) as? JsonObject)?.get("members_can_create_internal_repositories")
                as? kotlinx.serialization.json.JsonPrimitive
            v?.content == "true"
        }.getOrDefault(false)

        override fun workflowRuns(org: String, repo: String, sha: String): List<GhWorkflowRun> {
            val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/actions/runs?head_sha=${enc(sha)}&per_page=100")
            return AppJson.decodeFromString(GhWorkflowRunPage.serializer(), ok(r, "GET workflow runs")).workflowRuns
        }

        override fun rerunWorkflowRun(org: String, repo: String, runId: Long, failedOnly: Boolean) {
            val what = if (failedOnly) "rerun-failed-jobs" else "rerun"
            ok(send("POST", "/repos/${enc(org)}/${enc(repo)}/actions/runs/$runId/$what"), "re-run workflow run")
        }

        override fun jobLogTail(org: String, repo: String, jobId: Long, maxBytes: Int): String? {
            val path = "/repos/${enc(org)}/${enc(repo)}/actions/jobs/$jobId/logs"
            // Not followed automatically: the redirect target is another host and must never see the token.
            val r = exchange(request("GET", path), path, HttpResponse.BodyHandlers.ofInputStream(), httpNoRedirect) { null }
            val status = r.statusCode()
            val stream = when {
                status in 200..299 -> r.body()
                status in setOf(301, 302, 303, 307, 308) -> {
                    r.body().close()
                    val location = r.headers().firstValue("location").orElse(null)
                        ?: throw GitHubException(502, "GitHub GET job log failed: $status without a location")
                    val plainAllowed = apiUrl.startsWith("http://")
                    if (!(location.startsWith("https://") || plainAllowed && location.startsWith("http://"))) {
                        throw GitHubException(502, "GitHub GET job log failed: the log is not served over https")
                    }
                    val req = HttpRequest.newBuilder(URI.create(location)).timeout(Duration.ofSeconds(30)).header("User-Agent", "agern").GET().build()
                    val second = httpNoRedirect.send(req, HttpResponse.BodyHandlers.ofInputStream())
                    when (second.statusCode()) {
                        in 200..299 -> second.body()
                        404, 410 -> { second.body().close(); return null }
                        else -> { second.body().close(); throw GitHubException(second.statusCode(), "GitHub GET job log failed: ${second.statusCode()}") }
                    }
                }
                status == 404 || status == 410 -> { r.body().close(); return null }
                else -> {
                    val body = r.body().use { it.readNBytes(64 * 1024).toString(Charsets.UTF_8) }
                    throw failure(status, body, "GET job log", r.headers())
                }
            }
            // The request timeout ends with the headers: the body is bounded in time by closing it.
            val closer = logTimeouts.schedule({ runCatching { stream.close() } }, LOG_READ_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            try {
                return stream.use { tailOf(it, maxBytes) }
            } finally {
                closer.cancel(false)
            }
        }

        override fun workflowRunJobs(org: String, repo: String, runId: Long): List<GhCheckRun> {
            val out = mutableListOf<GhCheckRun>()
            var page = 1
            while (page <= 5) {
                val r = send("GET", "/repos/${enc(org)}/${enc(repo)}/actions/runs/$runId/jobs?filter=latest&per_page=100&page=$page")
                val p = AppJson.decodeFromString(GhWorkflowJobPage.serializer(), ok(r, "GET workflow run jobs"))
                out += p.jobs
                if (p.jobs.isEmpty() || out.size >= p.totalCount) break
                page++
            }
            return out
        }

        override fun branchRules(org: String, repo: String, branch: String): GhBranchRules = try {
            GhBranchRules.parse(paged("/repos/${enc(org)}/${enc(repo)}/rules/branches/${encBranch(branch)}?per_page=100", JsonObject.serializer()))
        } catch (e: GitHubException) {
            if (e.status == 404 || rulesNotInPlan(e)) GhBranchRules.NONE else throw e
        }

        override fun approvingReviews(org: String, repo: String, number: Int): Int {
            val reviews = paged("/repos/${enc(org)}/${enc(repo)}/pulls/$number/reviews?per_page=100", JsonObject.serializer())
            fun str(o: JsonObject, k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            return GhBranchRules.approvals(
                reviews.mapNotNull { r ->
                    val login = (r["user"] as? JsonObject)?.let { str(it, "login") } ?: return@mapNotNull null
                    login to (str(r, "state") ?: return@mapNotNull null)
                },
            )
        }
    }
}

/** How long reading one job log may take ([GitHubClient.jobLogTail]). */
private const val LOG_READ_SECONDS = 30L

/** Closes job log streams that take longer than [LOG_READ_SECONDS]. */
private val logTimeouts: java.util.concurrent.ScheduledExecutorService =
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "github-log-timeout").apply { isDaemon = true } }

/** At most this many bytes of a job log are read ([GitHubClient.jobLogTail]); only the tail is kept. */
const val MAX_JOB_LOG_READ = 20L * 1024 * 1024

/**
 * The last [maxBytes] of [input] decoded leniently as UTF-8 (a split character at the start becomes a replacement), reading
 * at most [MAX_JOB_LOG_READ] bytes.
 */
internal fun tailOf(input: java.io.InputStream, maxBytes: Int, maxRead: Long = MAX_JOB_LOG_READ): String {
    val cap = maxBytes.coerceAtLeast(0)
    val ring = ByteArray(cap)
    var size = 0L
    val buf = ByteArray(64 * 1024)
    while (size < maxRead) {
        val n = input.read(buf, 0, minOf(buf.size.toLong(), maxRead - size).toInt())
        if (n < 0) break
        for (i in 0 until n) if (cap > 0) ring[((size + i) % cap).toInt()] = buf[i]
        size += n
    }
    if (cap == 0) return ""
    val bytes = if (size <= cap) ring.copyOf(size.toInt()) else {
        val start = (size % cap).toInt()
        ring.copyOfRange(start, cap) + ring.copyOfRange(0, start)
    }
    return Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}

/** How many annotated tags [GitHubClient.tagCommit] follows to reach a commit. */
private const val MAX_TAG_HOPS = 5
