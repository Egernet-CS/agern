package dk.egernet.factory.github

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory GitHub for tests and for UI development (`FACTORY_DEV_FAKE_GITHUB=true`, dev auth only).
 * Tokens of the form `fake-<login>` are valid and act like a classic token with the `repo` and `read:org`
 * scopes; `fake-<login>~<scope>,<scope>` grants only those scopes (without `repo`: public repositories only).
 * Repos with an [visibleTo] set are only visible to those logins.
 */
class FakeGitHub(private val org: String) : GitHub {
    data class Repo(val name: String, val description: String?, val private: Boolean, val visibleTo: Set<String>? = null,
                    val issues: MutableList<GhIssue> = mutableListOf(), val comments: MutableMap<Int, MutableList<GhComment>> = mutableMapOf(),
                    /** Files on the default branch, by path (only what tests put there). */
                    val files: MutableMap<String, String> = mutableMapOf(),
                    /** Binary files on the default branch, by path (only what tests put there); they take precedence. */
                    val byteFiles: MutableMap<String, ByteArray> = mutableMapOf(),
                    /** Labels created through [Client.createLabel], by lower-case name (labels on issues exist too). */
                    val labels: MutableMap<String, GhLabel> = mutableMapOf(),
                    /** A template repository (GitHub's "Use this template"). */
                    val isTemplate: Boolean = false,
                    /** `private`, `internal` or `public`; null: from [private]. */
                    val visibility: String? = null,
                    /** From the name by default: the seeded repositories are the same ones after a restart. */
                    val id: Long = name.lowercase().hashCode().toLong() and 0xffffffffL,
                    val createdAt: Instant = Instant.parse("2020-01-01T00:00:00Z"))

    val repos = mutableMapOf<String, Repo>()
    val actions = CopyOnWriteArrayList<String>()
    val pulls = mutableMapOf<String, MutableList<GhPull>>()
    /** Lets tests make merges fail. */
    @Volatile var failMerge = false
    /** While set, squash merges fail with this HTTP status (e.g. 502). */
    @Volatile var mergeFailure: Int? = null
    /** With [mergeFailure]: the merge happens before the error, as when GitHub merged but the answer was lost. */
    @Volatile var mergeFailureAfterMerging = false
    /** Lets tests make `getRepo` fail with this HTTP status (e.g. 503 for a transient GitHub error). */
    @Volatile var getRepoFailure: Int? = null
    /** Lets tests make branch creation fail as for a token without push access (403). */
    @Volatile var failCreateBranch = false
    /** Lets tests make branch creation fail with this HTTP status (e.g. 503 for a transient GitHub error). */
    @Volatile var createBranchFailure: Int? = null
    /**
     * Tests of transient failures (docs/ARCHITECTURE.md §6 "Transient failures"): while set, every [GitHubClient] call
     * throws a `java.net.ConnectException` without a message, as `java.net.http.HttpClient` does without a network.
     */
    @Volatile var unreachable = false
    /** While set, every [GitHubClient] call throws a [GitHubException] with this status (e.g. 502). */
    @Volatile var serverError: Int? = null

    /** Throws for [unreachable] and [serverError]; called first by every client call. */
    private fun outage() {
        if (unreachable) throw java.net.ConnectException()
        serverError?.let { throw failure(it, "request", "GitHub request failed: $it") }
    }

    /**
     * A failure knob's exception: for a status of 500 and above the same text as the real client
     * ([GitHubFailure.serverError], with the fake request id [FAKE_REQUEST_ID]); below 500 [text] as it always was.
     */
    private fun failure(status: Int, what: String, text: String, githubMessage: String? = null): GitHubException =
        if (status >= 500) GitHubFailure.serverError(what, status, FAKE_REQUEST_ID, githubMessage, org) else GitHubException(status, text)
    /** Pull request bodies by number. */
    val pullBodies = java.util.concurrent.ConcurrentHashMap<Int, String>()
    /** Branches per repo besides `main`, which always exists. */
    val branches = mutableMapOf<String, MutableSet<String>>()

    /** What the fake knows about each pull request, by number. */
    data class PullMeta(
        val repo: String, val head: String, var base: String, var title: String,
        var state: String = "open", var merged: Boolean = false, var mergeCommit: String? = null,
        /** Who merged it on GitHub ([mergeOnGitHub]); null for merges by Agern. */
        var mergedBy: String? = null,
        /** Who opened it (the client's login for pull requests Agern opened). */
        val author: String? = null,
        /** A draft pull request. */
        var draft: Boolean = false,
        /** The head's repository as `owner/name` when it is not `<org>/<repo>` (a fork); "" = GitHub reports none (a deleted fork). */
        val headRepo: String? = null,
    )
    val pullMeta = java.util.concurrent.ConcurrentHashMap<Int, PullMeta>()
    /**
     * Commit titles per `"<repo>:<branch>"`, oldest first (`main` starts with "Initial commit"): a branch is created
     * with its source's commits, a squash merge adds one commit to the base, a rebase merge replays the head's own
     * commits onto the base and a merge commit adds them plus the merge commit. Lets tests count commits per issue.
     */
    val commits = java.util.concurrent.ConcurrentHashMap<String, MutableList<String>>()
    fun commitsOf(repo: String, branch: String): List<String> = synchronized(this) {
        commits.getOrPut("$repo:$branch") { if (branch == "main") mutableListOf("Initial commit") else mutableListOf() }.toList()
    }
    private fun commitList(repo: String, branch: String) =
        commits.getOrPut("$repo:$branch") { if (branch == "main") mutableListOf("Initial commit") else mutableListOf() }

    /** Head branches (`"<repo>:<branch>"`) whose pull requests do not merge cleanly (mergeable false; merging fails). */
    val conflicting: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /**
     * Head branches (`"<repo>:<branch>"`) GitHub cannot rebase onto their base (e.g. the base was merged into them with
     * a merge commit): `getPull` reports `rebaseable` false and a rebase merge is refused with 405 "can't be rebased".
     */
    val notRebaseable: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** `getPull` reports `rebaseable` as unknown (null), as GitHub does until it has computed it. */
    @Volatile var hideRebaseable = false
    /** The next this many `getPull` reads fail (502), as a transient GitHub or network error does. */
    @Volatile var getPullFailures = 0
    /** The author edits issue [number]'s text. */
    fun editIssueBody(repo: String, number: Int, body: String) = synchronized(this) {
        repos.getValue(repo).issues.replaceAll { if (it.number == number) it.copy(body = body) else it }
    }
    /** What a login is to every repository, as GitHub's `author_association`; everyone else is a `MEMBER`. */
    val associations = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun associationOf(login: String?): String = associations[login ?: ""] ?: "MEMBER"
    /** The files the pull request from a head branch (`"<repo>:<branch>"`) changes; `src/App.kt` for every other one. */
    val changedFiles = java.util.concurrent.ConcurrentHashMap<String, List<GhChangedFile>>()
    /** [Client.compare] says it could not list every changed file. */
    @Volatile var filesIncomplete = false
    /** Lets tests make comparing commits fail with this HTTP status (e.g. 502). */
    @Volatile var compareFailure: Int? = null
    /** Called right before a pull request is merged, squashed or not (repository, number): what somebody does in that moment. */
    @Volatile var beforeMerge: ((String, Int) -> Unit)? = null
    /** Called before a pull request is read, with how often one was read before. */
    @Volatile var beforePullRead: ((Int) -> Unit)? = null
    /** As if someone changed the base branch of pull request [number]. */
    fun setPullBase(number: Int, base: String) = synchronized(this) { pullMeta.getValue(number).base = base }
    /** How often a pull request was read (`getPull`). */
    val pullReads = java.util.concurrent.atomic.AtomicInteger()
    /** The next this many `getPull` reads report mergeability as not computed yet (null). */
    @Volatile var mergeableComputing = 0
    /** The repository's merge settings, as `getRepo` reports them (null: GitHub leaves the field out). */
    @Volatile var allowRebaseMerge: Boolean? = true
    @Volatile var allowMergeCommit: Boolean? = true
    /** `getRepo` leaves the merge settings out (as GitHub does for some tokens); merging still follows them. */
    @Volatile var hideMergeSettings = false
    /** Lets tests make opening pull requests fail. */
    @Volatile var failCreatePull = false
    /** Per repository: the next this many merges (squash or not) fail with 405, as when the base moved under a pull request. */
    val failNextMerges = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private fun failingMerge(repo: String): Boolean {
        val n = failNextMerges[repo] ?: 0
        if (n <= 0) return false
        failNextMerges[repo] = n - 1
        return true
    }

    /**
     * Logins for which creating a repository fails with 403, as for an organization member without permission to
     * create repositories.
     */
    val createRepoForbiddenFor: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Whether the organization allows internal repositories (an enterprise organization). */
    @Volatile var internalSupported = false

    /** Lets tests make label creation fail with this HTTP status (e.g. 403 for a token without push access). */
    @Volatile var createLabelFailure: Int? = null

    /**
     * Development: creating labels in a repository fails with 403 while `<filesDir>/<repo>/.agern-fake/labels-readonly`
     * exists (an end-to-end test switches it on and off).
     */
    private fun labelsReadOnly(repo: String) = dirFile(repo, ".agern-fake/labels-readonly") != null

    /** Clone URLs by repository instead of `fake://…` (a test with real remotes: local bare repositories). */
    val cloneUrls = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val commentIds = java.util.concurrent.atomic.AtomicLong(1000)
    /** Files written by [GitHubClient.uploadFiles], by `"<repo>:<branch>"` and path. */
    val uploads = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, ByteArray>>()
    /** Makes [GitHubClient.uploadFiles] fail (403). */
    @Volatile var failUpload = false
    /** Lets tests observe each new comment (repository, issue or pull request number, body) as it is created. */
    @Volatile var onComment: ((repo: String, number: Int, body: String) -> Unit)? = null

    /** Deletes comment [id] of [repo], as a person could on GitHub; true when it existed. */
    fun deleteComment(repo: String, id: Long): Boolean = synchronized(this) {
        repos[repo]?.comments?.values?.any { l -> l.removeIf { it.id == id } } == true
    }

    /**
     * Gitlinks (submodule pointers) per `"<repo>:<branch>"`, by path: what [Client.gitlinkAt] answers. A branch starts
     * with the gitlinks of the commit it is created at; moving a branch to a gitlink commit ([Client.createGitlinksCommit])
     * gives it that commit's gitlinks; a merged pull request sets every gitlink of its head that differs on its base.
     */
    val gitlinks = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String>>()
    /** Gitlink commits by SHA: (parent, gitlinks set); and where each branch made by a test or Agern points, by `"<repo>:<branch>"`. */
    private val gitlinkCommits = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Map<String, String>>>()
    private val branchHeads = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** The commit message of each gitlink commit, by SHA. */
    val gitlinkMessages = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Per repository: the next this many updates of a branch without force are refused (422), as when the branch moved. */
    val refuseNextUpdates = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Branches (`"<repo>:<branch>"`) whose deletion fails (403). */
    val failDeleteBranch: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The gitlinks of commit [sha] of [repo]: a gitlink commit's are its parent's plus its own; `sha-<branch>` has the branch's. */
    private fun linksOf(repo: String, sha: String): Map<String, String> {
        gitlinkCommits[sha]?.let { (parent, links) -> return linksOf(repo, parent) + links }
        if (!sha.startsWith("sha-")) return emptyMap()
        return gitlinks["$repo:${sha.removePrefix("sha-")}"]?.toMap().orEmpty()
    }

    /** Points `<repo>:<branch>` at [sha] and gives it that commit's gitlinks. */
    private fun moveBranch(repo: String, branch: String, sha: String) {
        branchHeads["$repo:$branch"] = sha
        val links = linksOf(repo, sha)
        if (links.isEmpty()) gitlinks.remove("$repo:$branch") else gitlinks["$repo:$branch"] = java.util.concurrent.ConcurrentHashMap(links)
    }
    /** Commits ([Client.commitExists]) that do not exist, as `"<repo>:<sha>"`; every other commit does. */
    val missingCommits: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Checks per head branch (`"<repo>:<branch>"`), as GitHub reports them for the branch's current head commit:
     * commit statuses by context (`success`, `pending`, `failure`, `error`) and check runs by name (status, conclusion).
     * A branch with neither has no checks at all.
     */
    val statuses = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String>>()
    val checkRunsByBranch = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, GhCheckRun>>()
    /** Lets tests make reading checks fail with this HTTP status (e.g. 403 for a token without the permission). */
    @Volatile var checksFailure: Int? = null
    /** When set, [checksFailure] applies only to head branches starting with this (e.g. `release/`). */
    @Volatile var checksFailureBranchPrefix: String? = null
    private fun checksFailureFor(sha: String): Int? =
        checksFailure?.takeIf { val prefix = checksFailureBranchPrefix; prefix == null || branchOfSha(sha).startsWith(prefix) }
    /** How often the checks were read (combined status reads). */
    val checkReads = java.util.concurrent.atomic.AtomicInteger()
    /**
     * Lets tests make reading the check runs alone fail with this HTTP status (403: a fine-grained token, which has no
     * Checks permission). [checksFailure] makes both the statuses and the check runs fail.
     */
    @Volatile var checkRunsFailure: Int? = null
    /** Lets tests replace the text of a [checkRunsFailure] (e.g. a rate-limit message). */
    @Volatile var checkRunsFailureMessage: String? = null
    /** How often [Client.checkRuns] was called, refused calls included. */
    val checkRunReads = java.util.concurrent.atomic.AtomicInteger()
    /** The remembered check-runs refusals, keyed by the client's login instead of a token fingerprint. */
    val checkRunsRefusals = CheckRunsRefusals()

    /** Sets (or with null removes) the commit status [context] on [branch]'s head. */
    fun setStatus(repo: String, branch: String, context: String, state: String?) {
        val m = statuses.getOrPut("$repo:$branch") { java.util.concurrent.ConcurrentHashMap() }
        if (state == null) m.remove(context) else m[context] = state
    }

    /** Sets (or with null [status] removes) the check run [name] on [branch]'s head; it keeps its id when it existed. */
    fun setCheckRun(repo: String, branch: String, name: String, status: String?, conclusion: String? = null, url: String? = null) {
        val m = checkRunsByBranch.getOrPut("$repo:$branch") { java.util.concurrent.ConcurrentHashMap() }
        if (status == null) m.remove(name)
        else m[name] = GhCheckRun(name, status, conclusion, url, m[name]?.id?.takeIf { it != 0L } ?: checkRunIds.incrementAndGet())
    }
    private val checkRunIds = java.util.concurrent.atomic.AtomicLong(70_000)

    /** GitHub Actions workflow runs per head branch (`"<repo>:<branch>"`), by workflow name (one run per workflow). */
    val workflowRunsByBranch = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, GhWorkflowRun>>()
    private val workflowRunIds = java.util.concurrent.atomic.AtomicLong(9000)
    /** Lets tests make reading workflow runs alone fail with this HTTP status (e.g. 403 for a token without Actions access). */
    @Volatile var workflowRunsFailure: Int? = null

    /** GitHub Actions jobs per workflow run id, by job name ([setWorkflowJob]). */
    val workflowJobsByRun = java.util.concurrent.ConcurrentHashMap<Long, MutableMap<String, GhCheckRun>>()
    /** Lets tests make reading workflow run jobs fail with this HTTP status. */
    @Volatile var workflowJobsFailure: Int? = null
    /** Which workflow run ids had their jobs read, in order. */
    val workflowJobReads = CopyOnWriteArrayList<Long>()

    /**
     * Sets (or with null [status] removes) the job [name] of the current workflow run of [workflow] on [branch]'s head
     * (set it with [setWorkflowRun] first; a newer run starts without jobs).
     */
    fun setWorkflowJob(
        repo: String, branch: String, workflow: String, name: String, status: String?, conclusion: String? = null, url: String? = null,
    ) {
        val run = workflowRunsByBranch["$repo:$branch"]?.get(workflow) ?: error("no workflow run $workflow on $repo:$branch")
        val m = workflowJobsByRun.getOrPut(run.id) { java.util.concurrent.ConcurrentHashMap() }
        if (status == null) m.remove(name) else m[name] = GhCheckRun(name, status, conclusion, url, m[name]?.id?.takeIf { it != 0L } ?: checkRunIds.incrementAndGet())
    }

    /** Sets (or with null [status] removes) the workflow run of workflow [name] on [branch]'s head; each call is a newer run. */
    fun setWorkflowRun(repo: String, branch: String, name: String, status: String?, conclusion: String? = null, url: String? = null) {
        val m = workflowRunsByBranch.getOrPut("$repo:$branch") { java.util.concurrent.ConcurrentHashMap() }
        if (status == null) m.remove(name)
        else m[name] = GhWorkflowRun(workflowRunIds.incrementAndGet(), name, name.hashCode().toLong(), "pull_request", status, conclusion, url)
    }

    /** A job of a fake workflow run ([setWorkflowJobs]); [log] is what [Client.jobLogTail] serves. */
    data class FakeJob(val name: String, val conclusion: String?, val log: String? = null)

    /** Job logs by job id ([setWorkflowJobs]). */
    private val jobLogs = java.util.concurrent.ConcurrentHashMap<Long, String>()
    /** Lets tests make re-running a workflow run fail with this HTTP status (e.g. 403 for a token without Actions write). */
    @Volatile var rerunFailure: Int? = null

    /**
     * Gives the workflow run of workflow [workflow] on [branch] (set with [setWorkflowRun]) completed [jobs] with their logs
     * (in [workflowJobsByRun]); each also becomes a check run of the same name and id on the branch.
     */
    fun setWorkflowJobs(repo: String, branch: String, workflow: String, jobs: List<FakeJob>) = synchronized(this) {
        for (j in jobs) {
            setWorkflowJob(repo, branch, workflow, j.name, "completed", j.conclusion)
            val run = workflowRunsByBranch["$repo:$branch"]!![workflow]!!
            val job = workflowJobsByRun[run.id]!![j.name]!!
            checkRunsByBranch.getOrPut("$repo:$branch") { java.util.concurrent.ConcurrentHashMap() }[j.name] = job
            if (j.log != null) jobLogs[job.id] = j.log else jobLogs.remove(job.id)
        }
    }

    /**
     * Completes the workflow run of [workflow] on [branch] with [conclusion] (same id), and its jobs that a re-run queued
     * again (their check runs too).
     */
    fun completeWorkflowRun(repo: String, branch: String, workflow: String, conclusion: String) = synchronized(this) {
        val m = workflowRunsByBranch["$repo:$branch"] ?: error("no workflow runs on $branch")
        val wr = m[workflow] ?: error("no workflow run $workflow on $branch")
        m[workflow] = wr.copy(status = "completed", conclusion = conclusion)
        workflowJobsByRun[wr.id]?.let { jobs ->
            for ((name, j) in jobs) if (j.status != "completed") {
                val done = j.copy(status = "completed", conclusion = conclusion)
                jobs[name] = done
                checkRunsByBranch["$repo:$branch"]?.let { if (name in it) it[name] = done }
            }
        }
        Unit
    }

    /** Re-runs requested in the checks files' workflow runs, as `"<repo>:<id>"` ([checksDir]). */
    private val fileReruns: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Where the checks files' workflow runs and jobs were served from, `"<repo>:<id>"` → branch. */
    private val fileRunBranch = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val fileJobBranch = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * GitHub's rules per branch (`"<repo>:<branch>"`, rulesets): what [Client.branchRules] answers and what merging into
     * that branch enforces (required checks on the head, approving reviews). The checks file of a base branch may set them
     * too (`"rules": {"requiredChecks": [...], "requiredApprovals": n}`); this map takes precedence.
     */
    val rules = java.util.concurrent.ConcurrentHashMap<String, GhBranchRules>()
    fun setRules(repo: String, branch: String, r: GhBranchRules?) {
        if (r == null) rules.remove("$repo:$branch") else rules["$repo:$branch"] = r
    }
    /** The rules are enforced, but [Client.branchRules] answers none (as for classic branch protection Agern cannot read). */
    @Volatile var rulesHidden = false
    /** Lets tests make reading the rules fail with this HTTP status. */
    @Volatile var rulesFailure: Int? = null
    /** Approving reviewers per pull request number. */
    val approvals = java.util.concurrent.ConcurrentHashMap<Int, MutableSet<String>>()
    /** Merge calls (squash or not, refused ones included) per pull request number. */
    val mergeCalls = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()
    fun mergeCallsOf(number: Int): Int = mergeCalls[number]?.get() ?: 0

    private fun rulesOf(repo: String, branch: String): GhBranchRules =
        rules["$repo:$branch"] ?: checksFile(repo, branch)?.rules?.let {
            GhBranchRules(it.requiredChecks.toSet(), it.requiredApprovals)
        } ?: GhBranchRules.NONE

    /**
     * GitHub's refusal (405, as a ruleset words it, with real newlines) of merging pull request [number] while a check the
     * base branch's rules require has not succeeded on its head, or an approving review is missing; null when allowed.
     */
    private fun ruleViolation(repo: String, number: Int, m: PullMeta): GitHubException? {
        val r = rulesOf(repo, m.base)
        if (r.requiredChecks.isNotEmpty()) {
            val head = m.head
            val statuses = statuses["$repo:$head"]?.takeIf { it.isNotEmpty() } ?: fileChecks(repo, head)?.statuses.orEmpty()
            val runs = (checkRunsByBranch["$repo:$head"]?.values?.takeIf { it.isNotEmpty() } ?: fileChecks(repo, head)?.checkRuns.orEmpty())
            var expected = 0
            var notOk = 0
            for (c in r.requiredChecks) {
                val st = statuses[c]
                val run = runs.firstOrNull { it.name == c }
                when {
                    st == null && run == null -> { expected++; notOk++ }
                    st != null && st != "success" -> notOk++
                    run != null && (run.status != "completed" || run.conclusion !in setOf("success", "neutral", "skipped")) -> notOk++
                }
            }
            if (notOk > 0) {
                return GitHubException(
                    405,
                    "GitHub merge pull request failed: 405 Repository rule violations found\n\n$notOk of ${r.requiredChecks.size} required " +
                        "status checks have not succeeded: $expected expected.\n\n",
                )
            }
        }
        if (r.requiredApprovals > (approvals[number]?.size ?: 0)) {
            return GitHubException(
                405, "GitHub merge pull request failed: 405 Repository rule violations found\n\nAt least ${r.requiredApprovals} approving review is required by reviewers with write access.\n\n",
            )
        }
        return null
    }

    /** As if someone pushed a commit titled [title] to [branch]: the head SHA of its pull request changes. */
    fun addCommit(repo: String, branch: String, title: String) = synchronized(this) {
        commitList(repo, branch) += title
        actions += "commit $repo $branch $title"
        Unit
    }

    /** The head SHA each squash merge was pinned to, by pull request number (null: merged without one). */
    val squashMergeShas = java.util.concurrent.ConcurrentHashMap<Int, String>()
    /** The commit title each squash merge was given, by pull request number. */
    val squashMergeTitles = java.util.concurrent.ConcurrentHashMap<Int, String>()
    /** The commit message each squash merge was given, by pull request number (none: merged without one). */
    val squashMergeMessages = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /** A free pull request number: [preferred] when given and free, else the next after 1000 and every existing one. */
    private fun freePullNumber(preferred: Int? = null): Int {
        if (preferred != null && preferred > 0 && !pullMeta.containsKey(preferred)) return preferred
        var n = 1000 + pulls.values.sumOf { it.size } + 1
        while (pullMeta.containsKey(n)) n++
        return n
    }

    /**
     * Seeds an open pull request that Agern did not open, as a person on GitHub would (a review run's subject,
     * docs/ARCHITECTURE.md §6 "Review runs"): [head] → [base] by [author]. [headRepo]: the head's repository when it is a
     * fork (`owner/name`; "" for a deleted fork). [number]: the number to use when it is free. Returns the number.
     */
    fun openPull(
        repo: String, head: String, base: String, title: String, body: String, author: String, draft: Boolean = false,
        headRepo: String? = null, number: Int? = null,
    ): Int = synchronized(this) {
        val n = freePullNumber(number)
        pulls.getOrPut("$repo:$head") { mutableListOf() } += GhPull(n, "https://github.com/$org/$repo/pull/$n")
        pullMeta[n] = PullMeta(repo, head, base, title, author = author, draft = draft, headRepo = headRepo)
        pullBodies[n] = body
        actions += "pr-outside $repo $head -> $base #$n"
        n
    }

    /**
     * Development (FACTORY_DEV_FAKE_GITHUB): a directory where each `<repo>/<name>.json` seeds a pull request Agern did not
     * open ([openPull]), once, on the next pull request read of that repository, for an end-to-end test or a developer:
     * `{"number": 7, "head": "feature/x", "base": "main", "title": "Add x", "body": "Fixes #1", "author": "carol",
     * "draft": false, "headRepo": "someone/fork"}` (`number`, `base`, `body`, `author`, `draft` and `headRepo` optional;
     * `base` defaults to `main`, `author` to `someone`). A file that cannot be read is skipped (and not tried again).
     */
    @Volatile var pullsDir: java.nio.file.Path? = null
    private val seededPullFiles: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @kotlinx.serialization.Serializable
    private data class PullFile(
        val number: Int? = null, val head: String, val base: String = "main", val title: String, val body: String = "",
        val author: String = "someone", val draft: Boolean = false, val headRepo: String? = null,
    )

    /** Opens the pull requests of [pullsDir] for [repo] that were not opened yet. */
    private fun seedPullFiles(repo: String) {
        val dir = pullsDir ?: return
        if (repo.contains('/') || repo.startsWith(".")) return
        val d = dir.resolve(repo)
        if (!java.nio.file.Files.isDirectory(d)) return
        val files = runCatching { java.nio.file.Files.list(d).use { l -> l.filter { it.fileName.toString().endsWith(".json") }.sorted().toList() } }
            .getOrDefault(emptyList())
        for (f in files) {
            if (!seededPullFiles.add(f.toString())) continue
            val p = runCatching {
                dk.egernet.factory.AppJson.decodeFromString(PullFile.serializer(), java.nio.file.Files.readString(f))
            }.getOrNull() ?: continue
            openPull(repo, p.head, p.base, p.title, p.body, p.author, p.draft, p.headRepo, p.number)
        }
    }

    /** The head branch of a fake head commit `sha-<branch>-<n>` (as [Client.getPull] reports it). */
    private fun branchOfSha(sha: String): String = sha.removePrefix("sha-").substringBeforeLast('-')

    /**
     * Development (FACTORY_DEV_FAKE_GITHUB): a directory where `<repo>/<branch>.json` sets the checks of that branch's
     * head while the server runs (e.g. `demo-app/release/1.0.json`), for an end-to-end test or a developer:
     * `{"statuses": {"ci/lint": "success"}, "checkRuns": [{"name": "build", "status": "completed", "conclusion": "failure"}]}`,
     * optionally with `"workflowRuns": [{"id": 1, "name": "CI", "workflow_id": 7, "status": "queued"}]`.
     * Checks set with [setStatus], [setCheckRun] or [setWorkflowRun] take precedence. `"conflict": true` makes pull
     * requests with that head conflict, exactly like an entry of [conflicting], while the file says so. `"pull": "merged"`
     * (optionally with `"mergedBy": "carol"`) or `"pull": "closed"` merges or closes an open pull request with that head on
     * its next read, as a person on GitHub would ([mergeOnGitHub], [closePull]). In the file of the default branch
     * (`<repo>/main.json`), `"tags": {"v1.0": "sha-elsewhere"}` makes tags exist while the file lists them and no tag of
     * that name was created in memory ([tags]): a value `@<branch>` is `sha-<branch>-<commits on that branch>`, the fake's
     * merge commit right after a merge into that branch (so `"@main"` is a tag already at the release's merge commit);
     * any other value is the commit itself. `"jobs": {"<workflow run id>": [{"id": 1, "name": "build", "conclusion": "failure",
     * "log": "E: Failed to fetch …"}]}` gives workflow runs jobs and logs; `"rerun": {"statuses", "checkRuns", "workflowRuns"}`
     * are the checks reported once Agern requested a re-run of one of the file's workflow runs (docs/ARCHITECTURE.md §6
     * "Automatic re-run").
     */
    @Volatile var checksDir: java.nio.file.Path? = null

    @kotlinx.serialization.Serializable
    private data class ChecksFile(
        val statuses: Map<String, String> = emptyMap(), val checkRuns: List<GhCheckRun> = emptyList(),
        val workflowRuns: List<GhWorkflowRun> = emptyList(), val conflict: Boolean = false,
        /** `merged` or `closed`: what a person did to the open pull request of this head on GitHub. */
        val pull: String? = null, val mergedBy: String? = null,
        /** In the file of a base branch: GitHub's rules for merging into it ([rules]). */
        val rules: RulesFile? = null,
        /** In the file of the default branch: tags that exist, by name → commit or `@<branch>` ([checksDir]). */
        val tags: Map<String, String> = emptyMap(),
        /** The jobs of workflow runs by workflow run id ([checksDir]). */
        val jobs: Map<String, List<FileJob>> = emptyMap(),
        /** The checks reported once a re-run of one of [workflowRuns] was requested ([checksDir]). */
        val rerun: RerunFile? = null,
    )

    @kotlinx.serialization.Serializable
    private data class FileJob(val id: Long = 0, val name: String = "", val status: String = "completed", val conclusion: String? = null, val log: String? = null)

    @kotlinx.serialization.Serializable
    private data class RerunFile(
        val statuses: Map<String, String> = emptyMap(), val checkRuns: List<GhCheckRun> = emptyList(),
        val workflowRuns: List<GhWorkflowRun> = emptyList(),
    )

    /**
     * The checks of [branch] from its checks file: the `rerun` block once a re-run of one of the file's workflow runs was
     * requested, else the file's own.
     */
    private fun fileChecks(repo: String, branch: String): ChecksFile? {
        val f = checksFile(repo, branch) ?: return null
        val r = f.rerun ?: return f
        return if (f.workflowRuns.any { "$repo:${it.id}" in fileReruns }) f.copy(statuses = r.statuses, checkRuns = r.checkRuns, workflowRuns = r.workflowRuns) else f
    }

    @kotlinx.serialization.Serializable
    private data class RulesFile(val requiredChecks: List<String> = emptyList(), val requiredApprovals: Int = 0)

    /** Whether pull requests from [head] of [repo] conflict: an entry of [conflicting], or the checks file says so. */
    private fun conflicts(repo: String, head: String): Boolean = "$repo:$head" in conflicting || checksFile(repo, head)?.conflict == true

    private fun checksFile(repo: String, branch: String): ChecksFile? {
        val dir = checksDir ?: return null
        if (branch.split('/').any { it == ".." || it.isEmpty() || it.startsWith(".") } || repo.contains('/') || repo.startsWith(".")) return null
        val f = dir.resolve(repo).resolve("$branch.json")
        if (!java.nio.file.Files.isRegularFile(f)) return null
        return runCatching { dk.egernet.factory.AppJson.decodeFromString(ChecksFile.serializer(), java.nio.file.Files.readString(f)) }.getOrNull()
    }

    /** Tags by `"<repo>:<tag>"` → the commit they point at ([Client.tagCommit], [Client.createTag]). */
    val tags = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** A GitHub release with the notes it was created with. */
    data class FakeRelease(val release: GhRelease, val name: String, val body: String)
    /** GitHub releases by `"<repo>:<tag>"` ([Client.releaseByTag], [Client.createRelease]). */
    val ghReleases = java.util.concurrent.ConcurrentHashMap<String, FakeRelease>()
    /** Lets tests make creating a tag fail with this HTTP status (e.g. 502). */
    @Volatile var createTagFailure: Int? = null
    /** Lets tests make creating a GitHub release fail with this HTTP status (e.g. 502). */
    @Volatile var createReleaseFailure: Int? = null

    /**
     * The commit [tag] points at in the checks file of [repo]'s default branch (`"tags": {"v1.0": "@main"}`), for an
     * end-to-end test: `@<branch>` is the fake's merge commit right after a merge into that branch, anything else the sha.
     */
    private fun fileTag(repo: String, tag: String): String? {
        val v = checksFile(repo, "main")?.tags?.get(tag) ?: return null
        if (!v.startsWith("@")) return v
        val branch = v.removePrefix("@")
        return "sha-$branch-${commitList(repo, branch).size}"
    }

    /** As if a person ([by]) merged pull request [number] on GitHub (rebase), outside Agern. */
    fun mergeOnGitHub(number: Int, by: String? = "someone") = synchronized(this) {
        pullMeta.getValue(number).mergedBy = by
        applyMerge(pullMeta.getValue(number), number, "rebase")
    }

    /** Lets tests make updating a pull request's title and body fail with this HTTP status (e.g. 502). */
    @Volatile var updatePullFailure: Int? = null

    /** Lets tests make closing a pull request through the client fail with this HTTP status (e.g. 502). */
    @Volatile var closePullFailure: Int? = null

    /** Lets tests make listing pull requests fail with this HTTP status (e.g. 502). */
    @Volatile var listPullsFailure: Int? = null

    /** Lets tests make requesting reviewers fail with this HTTP status (e.g. 422 for an unknown reviewer). */
    @Volatile var requestReviewersFailure: Int? = null

    /** As if a person closed pull request [number] on GitHub without merging it. */
    fun closePull(number: Int) = synchronized(this) {
        pullMeta.getValue(number).state = "closed"
        pulls.values.forEach { l -> l.replaceAll { if (it.number == number) it.copy(state = "closed") else it } }
    }

    private fun applyMerge(m: PullMeta, number: Int, method: String): String {
        gitlinks["${m.repo}:${m.head}"]?.let { head ->
            val base = gitlinks.getOrPut("${m.repo}:${m.base}") { java.util.concurrent.ConcurrentHashMap() }
            for ((path, sha) in head) if (base[path] != sha) base[path] = sha
        }
        val base = commitList(m.repo, m.base)
        when (method) {
            "squash" -> base += m.title
            else -> {
                val own = commitList(m.repo, m.head).filter { it !in base }
                base += own
                if (method == "merge") base += m.title
            }
        }
        m.state = "closed"
        m.merged = true
        m.mergeCommit = "sha-${m.base}-${base.size}"
        pulls.values.forEach { l -> l.replaceAll { if (it.number == number) it.copy(state = "merged") else it } }
        return m.mergeCommit!!
    }

    override val isFake = true
    override fun cloneUrl(org: String, repo: String) = cloneUrls[repo] ?: "fake://$org/$repo"
    override fun blobUrl(org: String, repo: String, sha: String, path: String) = "https://github.com/$org/$repo/blob/$sha/$path?raw=true"
    override fun tagUrl(org: String, repo: String, tag: String) = "https://github.com/$org/$repo/releases/tag/${GitHub.encodePath(tag)}"

    fun addRepo(
        name: String, description: String? = null, private: Boolean = false, visibleTo: Set<String>? = null, isTemplate: Boolean = false,
    ): Repo = synchronized(this) { Repo(name, description, private, visibleTo, isTemplate = isTemplate).also { repos[name] = it } }

    fun addIssue(repo: String, title: String, body: String, labels: List<String> = emptyList(), author: String = "someone", association: String = associationOf(author)): GhIssue =
        synchronized(this) {
            val r = repos.getValue(repo)
            val now = Instant.now().toString()
            val issue = GhIssue(
                number = (r.issues.maxOfOrNull { it.number } ?: 0) + 1, title = title, state = "open",
                labels = labels.map { GhLabel(it, if (it == "bug") "d73a4a" else "a2eeef") }, user = GhLogin(author),
                createdAt = now, updatedAt = now, htmlUrl = "https://github.com/$org/$repo/issues/${(r.issues.size + 1)}", body = body,
                authorAssociation = association,
            )
            r.issues += issue
            issue
        }

    /**
     * Development (FACTORY_DEV_FAKE_GITHUB): a directory whose `<repo>/<path>` files are on that repository's default
     * branch too, so a developer or an end-to-end test can add and change files (e.g. `.agern/sandbox.yml`) while the
     * server runs. Files set with [setFile] take precedence.
     */
    @Volatile var filesDir: java.nio.file.Path? = null

    /** The file at [path] on [repo]'s default branch, or null (no visibility check: server-side use only). */
    fun fileOf(repo: String, path: String): String? = synchronized(this) {
        repos[repo]?.files?.get(path)
    } ?: dirFile(repo, path)?.let { java.nio.file.Files.readString(it) }

    /** The bytes at [path] on [repo]'s default branch: [setFileBytes], then [setFile] as UTF-8, then [filesDir]. */
    fun fileBytesOf(repo: String, path: String): ByteArray? = synchronized(this) {
        repos[repo]?.let { it.byteFiles[path] ?: it.files[path]?.toByteArray(Charsets.UTF_8) }
    } ?: dirFile(repo, path)?.let { java.nio.file.Files.readAllBytes(it) }

    /** A regular file under [filesDir] for [repo] and [path]; null for paths that could leave the repository's directory. */
    private fun dirFile(repo: String, path: String): java.nio.file.Path? = filesDir?.let { dir ->
        if (path.split('/').any { it == ".." || it.isEmpty() } || repo.contains('/') || repo.startsWith(".")) return@let null
        dir.resolve(repo).resolve(path).takeIf { java.nio.file.Files.isRegularFile(it) }
    }

    /** Puts (or with null removes) a binary file on [repo]'s default branch. */
    fun setFileBytes(repo: String, path: String, bytes: ByteArray?) = synchronized(this) {
        val r = repos.getValue(repo)
        if (bytes == null) r.byteFiles.remove(path) else r.byteFiles[path] = bytes
    }

    /** Puts (or with null removes) a file on [repo]'s default branch. */
    fun setFile(repo: String, path: String, content: String?) = synchronized(this) {
        val r = repos.getValue(repo)
        if (content == null) r.files.remove(path) else r.files[path] = content
    }

    override fun client(token: String): GitHubClient {
        if (!token.startsWith("fake-") || token.length < 6) throw GitHubException(401, "Bad credentials")
        val rest = token.removePrefix("fake-")
        val scopes = if ('~' in rest) parseOAuthScopes(rest.substringAfter('~').replace('+', ',')) ?: emptyList() else listOf("read:org", "repo")
        return Client(rest.substringBefore('~'), scopes)
    }

    companion object {
        /** The request id of every 5xx the fake's failure knobs throw. */
        const val FAKE_REQUEST_ID = "FAKE:0000:0000"
        fun seeded(org: String): FakeGitHub = FakeGitHub(org).apply {
            // Also a template repository, to create new projects from (docs/ARCHITECTURE.md §8 "New project").
            addRepo("demo-app", "A small demo web app used to try Agern without GitHub", private = false, isTemplate = true)
            // A second branch to choose as the project's base branch (docs/ARCHITECTURE.md §6 "Base branch").
            // A long one for the pipeline graph's title check (web/e2e/37-pipeline-titles.spec.ts).
            synchronized(this) { branches.getOrPut("demo-app") { mutableSetOf() } += setOf("dev", "release/2026.12-payments-hotfix") }
            addRepo("private-lab", "Only visible to alice", private = true, visibleTo = setOf("alice"))
            addIssue("demo-app", "Add a dark mode toggle", "Users want a dark mode. Add a toggle in the header that remembers the choice.", listOf("enhancement"))
            addIssue("demo-app", "Crash when the list is empty", "Opening the list view with no items throws a TypeError.", listOf("bug"))
            addIssue("demo-app", "Update dependencies", "Bump all dependencies to their latest minor versions.")
            addIssue("private-lab", "Experiment with caching", "Try an in-memory cache for the slow endpoint.")
            seedWorkspace()
            seedSubmoduleWorkspace()
        }

        /** The `.gitmodules` of the seeded `demo-shop` (docs/ARCHITECTURE.md §5 "Workspace projects"). */
        fun demoShopGitmodules(org: String) = """
            |[submodule "api"]
            |	path = services/api
            |	url = git@github.com:$org/demo-shop-api.git
            |[submodule "web"]
            |	path = web
            |	url = ../demo-shop-web.git
            |	branch = main
            |[submodule "cli"]
            |	path = tools/cli
            |	url = ../demo-ws-tools.git
            |[submodule "vendor/icons"]
            |	path = vendor/icons
            |	url = https://github.com/another-org/icons.git
            |""".trimMargin()

        /** The workspace definition of the seeded `demo-workspace` (docs/ARCHITECTURE.md §3). */
        val DEMO_WORKSPACE_FILE = """
            |# The demo shop and its tools, checked out side by side (docs/ARCHITECTURE.md §5 "Workspace projects").
            |members:
            |  - directory: app
            |    repository: demo-ws-app
            |    branch: dev
            |    label: app
            |  - directory: tools/cli
            |    repository: demo-ws-tools
            |  - directory: lab
            |    repository: demo-ws-lab
            |    label: lab
            |""".trimMargin()
    }

    /**
     * A workspace project: `demo-workspace` with `.agern/workspace.yml` and three members, `demo-ws-app` (base branch
     * `dev`), `demo-ws-tools` (default branch) and `demo-ws-lab` (only alice can read it), and issues with one, no and
     * several member labels.
     */
    fun seedWorkspace() {
        addRepo("demo-workspace", "A workspace: the demo shop app and its tools, side by side")
        addRepo("demo-ws-app", "The shop app of demo-workspace (base branch dev)")
        addRepo("demo-ws-tools", "Command-line tools of demo-workspace")
        addRepo("demo-ws-lab", "Experiments of demo-workspace; only alice can read it", private = true, visibleTo = setOf("alice"))
        synchronized(this) { branches.getOrPut("demo-ws-app") { mutableSetOf() } += "dev" }
        setFile("demo-workspace", ".agern/workspace.yml", DEMO_WORKSPACE_FILE)
        addIssue("demo-workspace", "Show prices with currency", "Prices in the shop app lack the currency sign.", listOf("enhancement", "app"))
        addIssue("demo-workspace", "Add a --dry-run flag to the CLI", "The import command should be able to run without writing.", listOf("demo-ws-tools"))
        addIssue("demo-workspace", "Document the release process", "Nobody knows how a release is made.")
        addIssue("demo-workspace", "Share the price formatter", "The app and the CLI format prices differently.", listOf("app", "demo-ws-tools"))
        addIssue("demo-workspace", "Try a faster search index", "An experiment for the lab.", listOf("lab"))
    }

    /**
     * A workspace built from git submodules: `demo-shop` has no `.agern/workspace.yml`, only a `.gitmodules` with the
     * members `services/api` (`demo-shop-api`, an SSH URL), `web` (`demo-shop-web`, a relative URL) and `tools/cli`
     * (`demo-ws-tools`, whose label no issue carries yet, so it is missing until Agern creates it) and a submodule
     * of another organization (context only), issues labelled with a member's repository name and one without a
     * member label (a run of `demo-shop` itself).
     */
    fun seedSubmoduleWorkspace() {
        addRepo("demo-shop", "A workspace built from git submodules: the shop's API and web app")
        addRepo("demo-shop-api", "The shop's API, a submodule of demo-shop")
        addRepo("demo-shop-web", "The shop's web app, a submodule of demo-shop")
        setFile("demo-shop", ".gitmodules", demoShopGitmodules(org))
        gitlinks["demo-shop:main"] = java.util.concurrent.ConcurrentHashMap(
            mapOf(
                "services/api" to "0".repeat(39) + "1", "web" to "0".repeat(39) + "2", "tools/cli" to "0".repeat(39) + "4",
                "vendor/icons" to "0".repeat(39) + "3",
            ),
        )
        addIssue("demo-shop", "Add a health endpoint", "The load balancer needs GET /health.", listOf("enhancement", "demo-shop-api"))
        addIssue("demo-shop", "Show the cart total in the header", "Users cannot see what the cart costs.", listOf("demo-shop-web"))
        addIssue("demo-shop", "Update the architecture notes", "docs/architecture.md still describes the old checkout.")
    }

    private inner class Client(val login: String, val scopes: List<String>) : GitHubClient {
        private fun canSeePrivate(r: Repo) = !r.private || "repo" in scopes

        private fun repo(org: String, name: String): Repo {
            if (org != this@FakeGitHub.org) throw GitHubException(404, "Not Found")
            val r = (repos[name] ?: repos.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value) ?: throw GitHubException(404, "Not Found")
            if (r.visibleTo != null && login !in r.visibleTo) throw GitHubException(404, "Not Found")
            if (!canSeePrivate(r)) throw GitHubException(404, "Not Found")
            return r
        }

        private fun ghRepo(r: Repo) = GhRepo(
            id = r.id, createdAt = r.createdAt.toString(),
            name = r.name, fullName = "$org/${r.name}", description = r.description, private = r.private,
            defaultBranch = "main", language = "Kotlin", openIssuesCount = r.issues.count { it.state == "open" },
            pushedAt = Instant.now().toString(), htmlUrl = "https://github.com/$org/${r.name}", cloneUrl = cloneUrl(org, r.name),
            allowRebaseMerge = if (hideMergeSettings) null else allowRebaseMerge,
            allowMergeCommit = if (hideMergeSettings) null else allowMergeCommit,
            visibility = r.visibility ?: if (r.private) "private" else "public", isTemplate = r.isTemplate,
        )

        /**
         * The checks GitHub makes before creating [name] with [visibility]: the token's scope, the organization's
         * permission and a free name (case-insensitive, also among repositories the caller cannot see).
         */
        private fun checkCreate(org: String, name: String, visibility: String, takenText: String?) {
            if (org != this@FakeGitHub.org) throw GitHubException(404, "Not Found")
            val canCreate = "repo" in scopes || ("public_repo" in scopes && visibility == "public")
            if (!canCreate) throw GitHubException(404, "Not Found")
            if (login in createRepoForbiddenFor) {
                throw GitHubException(403, "You need admin access to the organization before adding a repository to it.")
            }
            if (repos.keys.any { it.equals(name, ignoreCase = true) }) {
                throw GitHubException(
                    422, "Repository creation failed.", details = listOf(takenText ?: "name: name already exists on this account"),
                )
            }
            if (visibility == "internal" && !internalSupported) {
                throw GitHubException(422, "Repository creation failed.", details = listOf("visibility: internal repositories are not available for this organization"))
            }
        }

        override fun createOrgRepo(
            org: String, name: String, description: String?, visibility: String, autoInit: Boolean,
            gitignoreTemplate: String?, licenseTemplate: String?,
        ): GhRepo = synchronized(this@FakeGitHub) {
            outage()
            checkCreate(org, name, visibility, null)
            val r = Repo(name, description, visibility != "public", visibility = visibility)
            if (autoInit) r.files["README.md"] = "# $name\n" + (description?.let { "\n$it\n" } ?: "")
            if (gitignoreTemplate != null) r.files[".gitignore"] = "# $gitignoreTemplate\n"
            if (licenseTemplate != null) r.files["LICENSE"] = "$licenseTemplate license\n"
            repos[name] = r
            actions += "create-repo $name $visibility"
            ghRepo(r)
        }

        override fun createRepoFromTemplate(org: String, template: String, name: String, description: String?, private: Boolean): GhRepo =
            synchronized(this@FakeGitHub) {
                outage()
                val visibility = if (private) "private" else "public"
                checkCreate(org, name, visibility, "Could not clone: Name already exists on this account")
                val t = repo(org, template)
                if (!t.isTemplate) throw GitHubException(404, "Not Found")
                val r = Repo(name, description, private, visibility = visibility)
                r.files += t.files
                r.byteFiles += t.byteFiles
                repos[name] = r
                actions += "create-repo $name from $template"
                ghRepo(r)
            }

        override fun gitignoreTemplates(): List<String> {
            outage()
            return listOf("Go", "Java", "Kotlin", "Node", "Python", "Swift")
        }

        override fun licenses(): List<GhLicense> {
            outage()
            return listOf(GhLicense("apache-2.0", "Apache License 2.0"), GhLicense("gpl-3.0", "GNU General Public License v3.0"), GhLicense("mit", "MIT License"))
        }

        override fun orgAllowsInternal(org: String): Boolean = internalSupported

        override fun rateLimit(): GhRateLimits {
            outage()
            val now = Instant.now()
            return GhRateLimits(GhRateLimit(5000, 4987, now.plusSeconds(3600), now), GhRateLimit(5000, 5000, now.plusSeconds(3600), now))
        }

        override fun currentUser(): GhUser {
            outage()
            return GhUser(login, login.replaceFirstChar { it.uppercase() }, scopes)
        }

        override fun listOrgRepos(org: String): List<GhRepo> = synchronized(this@FakeGitHub) {
            outage()
            if (org != this@FakeGitHub.org) throw GitHubException(404, "Not Found")
            repos.values.filter { (it.visibleTo == null || login in it.visibleTo) && canSeePrivate(it) }.map(::ghRepo)
        }

        override fun getRepo(org: String, repo: String) = synchronized(this@FakeGitHub) {
            outage()
            getRepoFailure?.let { throw failure(it, "getRepo", "GitHub getRepo failed: $it") }
            runCatching { ghRepo(repo(org, repo)) }.getOrNull()
        }

        override fun listIssues(org: String, repo: String, state: String) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo).issues.filter { state == "all" || it.state == state }.sortedByDescending { it.number }
        }

        override fun getIssue(org: String, repo: String, number: Int) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo).issues.firstOrNull { it.number == number }
        }

        override fun listComments(org: String, repo: String, number: Int) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo).comments[number]?.toList() ?: emptyList()
        }

        override fun createIssue(org: String, repo: String, title: String, body: String, labels: List<String>): GhIssue {
            outage()
            repo(org, repo)
            actions += "create-issue $repo $title"
            return addIssue(repo, title, body, labels, login)
        }

        override fun comment(org: String, repo: String, number: Int, body: String) {
            createComment(org, repo, number, body)
        }

        override fun createComment(org: String, repo: String, number: Int, body: String): Long = synchronized(this@FakeGitHub) {
            outage()
            val r = repo(org, repo)
            val id = commentIds.incrementAndGet()
            r.comments.getOrPut(number) { mutableListOf() } += GhComment(GhLogin(login), body, Instant.now().toString(), id, associationOf(login))
            r.issues.replaceAll { if (it.number == number) it.copy(comments = it.comments + 1) else it }
            actions += "comment $repo#$number ${body.lineSequence().first()}"
            onComment?.invoke(repo, number, body)
            id
        }

        override fun updateComment(org: String, repo: String, commentId: Long, body: String) = synchronized(this@FakeGitHub) {
            outage()
            val r = repo(org, repo)
            val list = r.comments.values.firstOrNull { l -> l.any { it.id == commentId } }
                ?: throw failure(404, "update comment", "GitHub update comment failed: 404 Not Found")
            list.replaceAll { if (it.id == commentId) it.copy(body = body) else it }
            actions += "edit-comment $repo $commentId"
            Unit
        }

        override fun uploadFiles(org: String, repo: String, branch: String, files: Map<String, ByteArray>, message: String): String =
            synchronized(this@FakeGitHub) {
                outage()
                repo(org, repo)
                require(files.isNotEmpty()) { "No file to upload" }
                if (failUpload) throw failure(403, "create blob", "Resource not accessible by personal access token")
                uploads.getOrPut("$repo:$branch") { mutableMapOf() }.putAll(files)
                actions += "upload $repo $branch ${files.size} file(s)"
                "sha-upload-${actions.count { it.startsWith("upload ") }}"
            }

        override fun addLabels(org: String, repo: String, number: Int, labels: List<String>) = synchronized(this@FakeGitHub) {
            outage()
            val r = repo(org, repo)
            r.issues.replaceAll { i -> if (i.number == number) i.copy(labels = (i.labels + labels.map { GhLabel(it) }).distinctBy { it.name }) else i }
            actions += "label $repo#$number ${labels.joinToString(",")}"
            Unit
        }

        override fun removeLabel(org: String, repo: String, number: Int, label: String) = synchronized(this@FakeGitHub) {
            outage()
            val r = repo(org, repo)
            r.issues.replaceAll { i -> if (i.number == number) i.copy(labels = i.labels.filter { it.name != label }) else i }
            actions += "unlabel $repo#$number $label"
            Unit
        }

        override fun closeIssue(org: String, repo: String, number: Int) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo).issues.replaceAll { if (it.number == number) it.copy(state = "closed") else it }
            actions += "close $repo#$number"
            Unit
        }

        override fun findOpenPull(org: String, repo: String, branch: String) = synchronized(this@FakeGitHub) {
            outage()
            pulls["$repo:$branch"]?.firstOrNull { it.state == "open" }
        }

        override fun createPull(org: String, repo: String, head: String, base: String, title: String, body: String): GhPull =
            synchronized(this@FakeGitHub) {
                outage()
                repo(org, repo)
                if (failCreatePull) throw GitHubException(422, "Validation Failed")
                val n = freePullNumber()
                val pr = GhPull(n, "https://github.com/$org/$repo/pull/$n")
                pulls.getOrPut("$repo:$head") { mutableListOf() } += pr
                pullMeta[n] = PullMeta(repo, head, base, title, author = login)
                pullBodies[n] = body
                actions += "pr $repo $head -> $base #$n"
                pr
            }

        override fun getFile(org: String, repo: String, path: String, ref: String): String? {
            outage()
            synchronized(this@FakeGitHub) { repo(org, repo) }
            return fileOf(repo, path)
        }

        override fun getFileBytes(org: String, repo: String, path: String, ref: String, maxBytes: Long): ByteArray? {
            outage()
            synchronized(this@FakeGitHub) { repo(org, repo) }
            return fileBytesOf(repo, path)?.let { if (it.size > maxBytes) it.copyOf(maxBytes.toInt()) else it }
        }

        override fun squashMerge(org: String, repo: String, number: Int, title: String, expectedHeadSha: String?, message: String?) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            beforeMerge?.invoke(repo, number)
            mergeCalls.getOrPut(number) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
            pullMeta[number]?.takeIf { it.repo == repo && it.state == "open" }?.let { m -> ruleViolation(repo, number, m)?.let { throw it } }
            if (failMerge) throw GitHubException(405, "Pull Request is not mergeable")
            pullMeta[number]?.let { if ("$repo:${it.head}" in conflicting) throw GitHubException(405, "Pull Request has merge conflicts") }
            if (failingMerge(repo)) throw GitHubException(405, "Base branch was modified. Review and try the merge again.")
            mergeFailure?.let { if (!mergeFailureAfterMerging) throw failure(it, "merge", "GitHub merge failed: $it") }
            val m = pullMeta[number]
            if (m != null && expectedHeadSha != null && expectedHeadSha != "sha-${m.head}-${commitList(repo, m.head).size}") {
                throw GitHubException(409, "GitHub merge pull request failed: 409 Head branch was modified. Review and try the merge again.")
            }
            if (expectedHeadSha != null) squashMergeShas[number] = expectedHeadSha
            if (message != null) squashMergeMessages[number] = message
            squashMergeTitles[number] = title
            if (m != null) applyMerge(m, number, "squash")
            else pulls.values.forEach { l -> l.replaceAll { if (it.number == number) it.copy(state = "merged") else it } }
            actions += "merge $repo #$number"
            mergeFailure?.let { throw failure(it, "merge", "GitHub merge failed: $it") }
            Unit
        }

        override fun branchSha(org: String, repo: String, branch: String): String? = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            if (branch == "main" || branch in branches[repo].orEmpty()) {
                branchHeads["$repo:$branch"]?.takeIf { gitlinkCommits.containsKey(it) } ?: "sha-$branch"
            } else null
        }

        override fun createBranch(org: String, repo: String, branch: String, sha: String) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            if (failCreateBranch) throw GitHubException(403, "Resource not accessible by personal access token")
            createBranchFailure?.let { throw failure(it, "create branch", "GitHub create branch failed: $it") }
            if (branch == "main" || branch in branches[repo].orEmpty()) throw GitHubException(422, "Reference already exists")
            branches.getOrPut(repo) { mutableSetOf() } += branch
            // The new branch has the commits of the branch whose tip it starts at (`sha-<branch>`).
            val from = sha.removePrefix("sha-").takeIf { sha.startsWith("sha-") && (it == "main" || it in branches[repo].orEmpty()) } ?: "main"
            commits["$repo:$branch"] = commitList(repo, from).toMutableList()
            moveBranch(repo, branch, sha)
            actions += "branch $repo $branch"
            Unit
        }

        override fun tagCommit(org: String, repo: String, tag: String): String? = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            tags["$repo:$tag"] ?: fileTag(repo, tag)
        }

        override fun createTag(org: String, repo: String, tag: String, sha: String) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            createTagFailure?.let { throw failure(it, "create tag", "GitHub create tag failed: $it") }
            if (tags.containsKey("$repo:$tag") || fileTag(repo, tag) != null) throw GitHubException(422, "GitHub create tag failed: 422 Reference already exists")
            tags["$repo:$tag"] = sha
            actions += "tag $repo $tag $sha"
            Unit
        }

        override fun releaseByTag(org: String, repo: String, tag: String): GhRelease? = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            ghReleases["$repo:$tag"]?.release
        }

        override fun createRelease(org: String, repo: String, tag: String, name: String, body: String): GhRelease = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            createReleaseFailure?.let { throw failure(it, "create release", "GitHub create release failed: $it") }
            if (ghReleases.containsKey("$repo:$tag")) {
                throw GitHubException(422, "GitHub create release failed: 422 Validation Failed", details = listOf("tag_name: already_exists"))
            }
            if (!tags.containsKey("$repo:$tag") && fileTag(repo, tag) == null) throw GitHubException(422, "GitHub create release failed: 422 Validation Failed")
            val rel = GhRelease("https://github.com/$org/$repo/releases/tag/${GitHub.encodePath(tag)}")
            ghReleases["$repo:$tag"] = FakeRelease(rel, name, body)
            actions += "release $repo $tag"
            rel
        }

        override fun getPull(org: String, repo: String, number: Int): GhPullInfo? = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            beforePullRead?.invoke(pullReads.get())
            pullReads.incrementAndGet()
            if (getPullFailures > 0) {
                getPullFailures--
                throw failure(502, "GET pull request", "GitHub GET pull request failed: 502 Bad Gateway", "Bad Gateway")
            }
            seedPullFiles(repo)
            val m = pullMeta[number]?.takeIf { it.repo == repo } ?: return@synchronized null
            if (m.state == "open" && !m.merged) {
                checksFile(repo, m.head)?.let { f ->
                    when (f.pull) {
                        "merged" -> mergeOnGitHub(number, f.mergedBy ?: "someone")
                        "closed" -> closePull(number)
                    }
                }
            }
            val computing = mergeableComputing > 0
            if (computing) mergeableComputing--
            val clean = !conflicts(repo, m.head)
            GhPullInfo(
                number = number, htmlUrl = "https://github.com/$org/$repo/pull/$number", state = m.state, merged = m.merged,
                mergeable = if (m.state != "open" || computing) null else clean,
                rebaseable = if (m.state != "open" || computing || hideRebaseable) null else "$repo:${m.head}" !in notRebaseable,
                mergeableState = if (m.state != "open" || computing) "unknown" else if (clean) "clean" else "dirty",
                head = GhRef(
                    m.head, "sha-${m.head}-${commitList(repo, m.head).size}",
                    when (m.headRepo) { null -> GhHeadRepo("$org/$repo"); "" -> null; else -> GhHeadRepo(m.headRepo) },
                ),
                base = GhRef(m.base, "sha-${m.base}", GhHeadRepo("$org/$repo")),
                mergeCommitSha = m.mergeCommit, mergedBy = m.mergedBy?.let { GhLogin(it) },
                title = m.title, body = pullBodies[number], draft = m.draft, user = m.author?.let { GhLogin(it) },
                authorAssociation = associationOf(m.author),
            )
        }

        override fun listPulls(org: String, repo: String, base: String, state: String): List<GhPullListItem> = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            listPullsFailure?.let { throw failure(it, "list pull requests", "GitHub list pull requests failed: $it") }
            seedPullFiles(repo)
            pullMeta.entries.filter { (_, m) -> m.repo == repo && m.base == base }
                .filter { (_, m) -> state == "all" || (state == "open") == (m.state == "open") }
                .sortedByDescending { it.key }
                .map { (n, m) ->
                    GhPullListItem(
                        number = n, htmlUrl = "https://github.com/$org/$repo/pull/$n", state = m.state,
                        mergedAt = if (m.merged) "2026-01-01T00:00:00Z" else null, title = m.title, draft = m.draft,
                        user = m.author?.let { GhLogin(it) },
                        head = GhRef(
                            m.head, "sha-${m.head}-${commitList(repo, m.head).size}",
                            when (m.headRepo) { null -> GhHeadRepo("$org/$repo"); "" -> null; else -> GhHeadRepo(m.headRepo) },
                        ),
                        base = GhRef(m.base, "sha-${m.base}", GhHeadRepo("$org/$repo")),
                    )
                }
        }

        override fun requestReviewers(org: String, repo: String, number: Int, reviewers: List<String>, teamReviewers: List<String>) =
            synchronized(this@FakeGitHub) {
                repo(org, repo)
                if (reviewers.isEmpty() && teamReviewers.isEmpty()) return@synchronized
                requestReviewersFailure?.let { throw GitHubException(it, "Reviews may only be requested from collaborators.") }
                actions += "reviewers $repo #$number ${reviewers.joinToString(",")} teams=${teamReviewers.joinToString(",")}"
                Unit
            }

        override fun updatePull(org: String, repo: String, number: Int, title: String, body: String) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            updatePullFailure?.let { throw failure(it, "update pull request", "GitHub update pull request failed: $it") }
            val m = pullMeta[number]?.takeIf { it.repo == repo } ?: throw GitHubException(404, "Not Found")
            m.title = title
            pullBodies[number] = body
            actions += "update-pr $repo #$number"
            Unit
        }

        override fun closePull(org: String, repo: String, number: Int) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            closePullFailure?.let { throw failure(it, "close pull request", "GitHub close pull request failed: $it") }
            val m = pullMeta[number]?.takeIf { it.repo == repo } ?: throw GitHubException(404, "Not Found")
            if (!m.merged) {
                m.state = "closed"
                closePullList(number)
            }
            actions += "close-pr $repo #$number"
            Unit
        }

        override fun mergePull(org: String, repo: String, number: Int, method: String, commitTitle: String?, expectedHeadSha: String?): String? =
            synchronized(this@FakeGitHub) {
                outage()
                repo(org, repo)
                require(method in NON_SQUASH_MERGE_METHODS) { "Unsupported merge method $method" }
                beforeMerge?.invoke(repo, number)
                val m = pullMeta[number]?.takeIf { it.repo == repo } ?: throw GitHubException(404, "Not Found")
                mergeCalls.getOrPut(number) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                if (m.state == "open") ruleViolation(repo, number, m)?.let { throw it }
                if (method == "rebase" && allowRebaseMerge == false) throw GitHubException(405, "Rebase merges are not allowed on this repository.")
                if (method == "merge" && allowMergeCommit == false) throw GitHubException(405, "Merge commits are not allowed on this repository.")
                if (m.state != "open") throw GitHubException(405, "Pull Request is not mergeable")
                if (failMerge || conflicts(repo, m.head)) throw GitHubException(405, "Pull Request is not mergeable")
                if (failingMerge(repo)) throw GitHubException(405, "Base branch was modified. Review and try the merge again.")
                if (expectedHeadSha != null && expectedHeadSha != "sha-${m.head}-${commitList(repo, m.head).size}") {
                    throw GitHubException(409, "GitHub merge pull request failed: 409 Head branch was modified. Review and try the merge again.")
                }
                if (method == "rebase" && "$repo:${m.head}" in notRebaseable) throw GitHubException(405, "This branch can't be rebased")
                if (commitTitle != null) m.title = commitTitle
                val sha = applyMerge(m, number, method)
                actions += "merge-$method $repo #$number"
                sha
            }

        override fun deleteBranch(org: String, repo: String, branch: String) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            if (branch == "main") throw GitHubException(422, "Cannot delete the default branch")
            if ("$repo:$branch" in failDeleteBranch) throw GitHubException(403, "Resource not accessible by personal access token")
            branches[repo]?.remove(branch)
            branchHeads.remove("$repo:$branch")
            gitlinks.remove("$repo:$branch")
            commits.remove("$repo:$branch")
            // As on GitHub: open pull requests from a deleted branch are closed.
            pullMeta.forEach { (n, m) -> if (m.repo == repo && m.head == branch && m.state == "open") { m.state = "closed"; closePullList(n) } }
            // As on GitHub: when the head branch of a merged pull request is deleted, open pull requests based on it are
            // retargeted to that pull request's base.
            pullMeta.values.firstOrNull { it.repo == repo && it.head == branch && it.merged }?.let { merged ->
                pullMeta.forEach { (n, m) ->
                    if (m.repo == repo && m.base == branch && m.state == "open" && !m.merged) {
                        m.base = merged.base
                        actions += "retarget-pr $repo #$n -> ${merged.base}"
                    }
                }
            }
            actions += "delete-branch $repo $branch"
            Unit
        }

        override fun combinedStatus(org: String, repo: String, sha: String): GhCombinedStatus = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            checksFailureFor(sha)?.let { throw failure(it, "GET commit status", "GitHub GET commit status failed: $it Resource not accessible by personal access token") }
            checkReads.incrementAndGet()
            val branch = branchOfSha(sha)
            val set = statuses["$repo:$branch"]?.takeIf { it.isNotEmpty() } ?: fileChecks(repo, branch)?.statuses.orEmpty()
            val list = set.map { (c, st) -> GhCommitStatus(c, st) }.sortedBy { it.context }
            val state = when {
                list.isEmpty() -> "pending" // as GitHub: no statuses at all reads as pending with total_count 0
                list.any { it.state == "failure" || it.state == "error" } -> "failure"
                list.any { it.state == "pending" } -> "pending"
                else -> "success"
            }
            GhCombinedStatus(state, list.size, list)
        }

        override fun checkRuns(org: String, repo: String, sha: String): List<GhCheckRun> = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            checkRunReads.incrementAndGet()
            checksFailureFor(sha)?.let { throw failure(it, "GET check runs", "GitHub GET check runs failed: $it Resource not accessible by personal access token") }
            checkRunsFailure?.let {
                throw failure(it, "GET check runs", "GitHub GET check runs failed: $it " + (checkRunsFailureMessage ?: "Resource not accessible by personal access token"))
            }
            val branch = branchOfSha(sha)
            (checkRunsByBranch["$repo:$branch"]?.values?.takeIf { it.isNotEmpty() } ?: fileChecks(repo, branch)?.checkRuns.orEmpty())
                .sortedBy { it.name }
        }

        override fun workflowRuns(org: String, repo: String, sha: String): List<GhWorkflowRun> = synchronized(this@FakeGitHub) {
            repo(org, repo)
            workflowRunsFailure?.let { throw GitHubException(it, "GitHub GET workflow runs failed: $it Resource not accessible by personal access token") }
            val branch = branchOfSha(sha)
            (workflowRunsByBranch["$repo:$branch"]?.values?.takeIf { it.isNotEmpty() }
                ?: fileChecks(repo, branch)?.workflowRuns.orEmpty().onEach { fileRunBranch["$repo:${it.id}"] = branch })
                .sortedByDescending { it.id }
        }

        override fun workflowRunJobs(org: String, repo: String, runId: Long): List<GhCheckRun> = synchronized(this@FakeGitHub) {
            repo(org, repo)
            workflowJobReads += runId
            workflowJobsFailure?.let { throw failure(it, "GET workflow run jobs", "GitHub GET workflow run jobs failed: $it Resource not accessible by personal access token") }
            workflowJobsByRun[runId]?.let { return@synchronized it.values.sortedBy { j -> j.name } }
            val branch = fileRunBranch["$repo:$runId"] ?: return@synchronized emptyList()
            checksFile(repo, branch)?.jobs?.get(runId.toString()).orEmpty().map { j ->
                fileJobBranch["$repo:${j.id}"] = branch
                GhCheckRun(j.name, j.status, j.conclusion, null, j.id)
            }
        }

        override fun checkRunsRefused(org: String, repo: String) = checkRunsRefusals.refused(login, org, repo)
        override fun rememberCheckRunsRefused(org: String, repo: String) = checkRunsRefusals.remember(login, org, repo)

        override fun jobLogTail(org: String, repo: String, jobId: Long, maxBytes: Int): String? = synchronized(this@FakeGitHub) {
            repo(org, repo)
            workflowJobsFailure?.let { throw GitHubException(it, "GitHub GET job log failed: $it Resource not accessible by personal access token") }
            val log = jobLogs[jobId]
                ?: fileJobBranch["$repo:$jobId"]?.let { b -> checksFile(repo, b)?.jobs?.values?.flatten()?.firstOrNull { it.id == jobId }?.log }
            log?.takeLast(maxBytes)
        }

        override fun rerunWorkflowRun(org: String, repo: String, runId: Long, failedOnly: Boolean): Unit = synchronized(this@FakeGitHub) {
            repo(org, repo)
            rerunFailure?.let { throw GitHubException(it, "GitHub re-run workflow run failed: $it Resource not accessible by personal access token") }
            actions += "${if (failedOnly) "rerun-failed-jobs" else "rerun"} $repo $runId"
            for ((key, m) in workflowRunsByBranch) {
                if (!key.startsWith("$repo:")) continue
                val branch = key.removePrefix("$repo:")
                val (name, wr) = m.entries.firstOrNull { it.value.id == runId }?.toPair() ?: continue
                m[name] = wr.copy(status = "queued", conclusion = null)
                workflowJobsByRun[runId]?.let { jobs ->
                    for ((jobName, j) in jobs) if (j.conclusion !in setOf("success", "neutral", "skipped")) {
                        val queued = j.copy(status = "queued", conclusion = null)
                        jobs[jobName] = queued
                        checkRunsByBranch["$repo:$branch"]?.let { if (jobName in it) it[jobName] = queued }
                    }
                }
                return@synchronized
            }
            fileReruns += "$repo:$runId"
            Unit
        }

        override fun branchRules(org: String, repo: String, branch: String): GhBranchRules = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            rulesFailure?.let { throw GitHubException(it, "GitHub GET branch rules failed: $it Resource not accessible by personal access token") }
            if (rulesHidden) GhBranchRules.NONE else rulesOf(repo, branch)
        }

        override fun approvingReviews(org: String, repo: String, number: Int): Int = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            approvals[number]?.size ?: 0
        }

        /** The commits of a fake head `sha-<branch>-<n>` are the first n titles of its branch, with those SHAs. */
        override fun compare(org: String, repo: String, base: String, head: String): GhComparison = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            compareFailure?.let { throw failure(it, "compare commits", "GitHub compare commits failed: $it") }
            val branch = branchOfSha(head)
            val n = head.substringAfterLast('-').toIntOrNull() ?: 0
            fun titles(b: String, count: Int = Int.MAX_VALUE) = commitList(repo, b).take(count)
            val own = if (base.startsWith("sha-")) titles(branchOfSha(base), base.substringAfterLast('-').toIntOrNull() ?: Int.MAX_VALUE) else titles(base)
            val commits = titles(branch, n).mapIndexedNotNull { i, t -> if (t in own) null else "sha-$branch-${i + 1}" }
            GhComparison(commits, true, changedFiles["$repo:$branch"] ?: listOf(GhChangedFile("src/App.kt")), !filesIncomplete)
        }

        override fun commitExists(org: String, repo: String, sha: String): Boolean = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            "$repo:$sha" !in missingCommits
        }

        override fun gitlinkAt(org: String, repo: String, path: String, ref: String): String? = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            gitlinks["$repo:$ref"]?.get(path)
        }

        override fun createGitlinksCommit(org: String, repo: String, parentSha: String, links: Map<String, String>, message: String): String =
            synchronized(this@FakeGitHub) {
                outage()
                repo(org, repo)
                require(links.isNotEmpty()) { "No gitlink to set" }
                val commit = "sha-gitlink-${gitlinkCommits.size + 1}"
                gitlinkCommits[commit] = parentSha to links.toMap()
                for ((path, sha) in links) actions += "gitlink-commit $repo $path $sha"
                gitlinkMessages[commit] = message
                commit
            }

        override fun forceUpdateBranch(org: String, repo: String, branch: String, sha: String, force: Boolean) = synchronized(this@FakeGitHub) {
            outage()
            repo(org, repo)
            if (branch != "main" && branch !in branches[repo].orEmpty()) throw GitHubException(422, "Reference does not exist")
            if (!force) {
                val n = refuseNextUpdates[repo] ?: 0
                val current = branchHeads["$repo:$branch"]?.takeIf { gitlinkCommits.containsKey(it) } ?: "sha-$branch"
                if (n > 0) refuseNextUpdates[repo] = n - 1
                if (n > 0 || gitlinkCommits[sha]?.first != current) throw GitHubException(422, "Update is not a fast forward")
            }
            moveBranch(repo, branch, sha)
            actions += "update-branch $repo $branch"
            Unit
        }

        override fun listLabels(org: String, repo: String): List<GhLabel> = synchronized(this@FakeGitHub) {
            outage()
            val r = repo(org, repo)
            // As on GitHub, every label an issue carries exists in the repository.
            (r.labels.values + r.issues.flatMap { it.labels }).distinctBy { it.name.lowercase() }
        }

        override fun createLabel(org: String, repo: String, name: String, color: String, description: String): Boolean =
            synchronized(this@FakeGitHub) {
                outage()
                val r = repo(org, repo)
                createLabelFailure?.let { throw failure(it, "create label", "Resource not accessible by personal access token") }
                if (labelsReadOnly(repo)) throw GitHubException(403, "Resource not accessible by personal access token")
                if (listLabels(org, repo).any { it.name.equals(name, ignoreCase = true) }) return@synchronized false
                r.labels[name.lowercase()] = GhLabel(name, color)
                actions += "create-label $repo $name"
                true
            }

        private fun closePullList(number: Int) =
            pulls.values.forEach { l -> l.replaceAll { if (it.number == number) it.copy(state = "closed") else it } }
    }
}
