package dk.egernet.factory

import dk.egernet.factory.agent.AgentCommand
import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.agent.AgentLauncher
import dk.egernet.factory.agent.AgentProcess
import dk.egernet.factory.agent.LaunchSpec
import dk.egernet.factory.db.intOrNull
import dk.egernet.factory.db.uuid
import dk.egernet.factory.git.GitOps
import dk.egernet.factory.github.GhIssue
import dk.egernet.factory.github.GhPull
import dk.egernet.factory.github.GhRelease
import dk.egernet.factory.github.GhRepo
import dk.egernet.factory.github.GitHub
import dk.egernet.factory.github.GitHubClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Something that happened in a recorded scenario; [seq] is its place in the one order of all events. */
internal sealed class GoldenEvent(val seq: Long)

/** A row of `runs` ([role] null) or `stages` was created or changed; the old values are null for a created one. */
internal class RowEvent(
    seq: Long, val tx: Long, val created: Boolean, val runId: UUID, val role: String?,
    val status: Pair<String?, String?>, val round: Pair<Int?, Int?>, val model: Pair<String?, String?> = null to null,
    val verdict: Pair<String?, String?> = null to null,
) : GoldenEvent(seq)

/** A call out of Agern: an agent launch, a push or a GitHub write. [error]: what it threw. */
internal sealed class CallEvent(seq: Long) : GoldenEvent(seq) { @Volatile var error: String? = null }

internal class LaunchEvent(
    seq: Long, val runId: UUID?, val round: Int?, val spec: LaunchSpec, val tools: List<String>, val scope: String,
) : CallEvent(seq) { @Volatile var process: FakeProcess? = null }

internal class PushEvent(seq: Long, val kind: String, val branch: String) : CallEvent(seq)

internal class GitHubEvent(seq: Long, val operation: String, val repo: String, val fields: List<Pair<String, Any?>>) : CallEvent(seq)

/** Where the recording wrappers report a call. */
internal interface CallLog {
    /** Runs [call]; while recording, records what [event] makes of the next place in the order, and the error if it fails. */
    fun <T> record(event: (seq: Long) -> CallEvent, call: (CallEvent?) -> T): T
}

/**
 * Sorts what has no order of its own, so that a recording is the same every time:
 * - the four reviewers run in parallel: a contiguous block of reviewer launches and reviewer stage updates of one run and
 *   round is sorted by [REVIEWER_ROLES], keeping the order of each reviewer's own events;
 * - one SQL statement that closes several stages changes them in no particular order: contiguous stage updates of one
 *   transaction are sorted by [PIPELINE_ROLES].
 * Nothing else is moved, and the creation of a stage never is.
 */
internal fun sortParallel(events: List<GoldenEvent>): List<GoldenEvent> {
    fun sorted(list: List<GoldenEvent>, key: (GoldenEvent) -> Any?, order: (GoldenEvent) -> Int): List<GoldenEvent> {
        val out = mutableListOf<GoldenEvent>()
        var i = 0
        while (i < list.size) {
            val k = key(list[i])
            var end = i + 1
            if (k != null) while (end < list.size && key(list[end]) == k) end++
            out += list.subList(i, end).let { block -> if (k == null) block else block.sortedBy(order) }
            i = end
        }
        return out
    }
    fun role(e: GoldenEvent): String? = when (e) {
        is RowEvent -> e.role.takeIf { !e.created }
        is LaunchEvent -> e.spec.kind
        else -> null
    }
    val statements = sorted(events, { e -> (e as? RowEvent)?.takeIf { role(it) != null }?.tx }, { PIPELINE_ROLES.indexOf(role(it)) })
    return sorted(
        statements,
        { e ->
            if (role(e) !in REVIEWER_ROLES) null
            else when (e) { is RowEvent -> e.runId to e.round.second; is LaunchEvent -> e.runId to e.round; else -> null }
        },
        { REVIEWER_ROLES.indexOf(role(it)) },
    )
}

/**
 * Records what the pipeline does in one [TestWorld], at the boundaries of the orchestrator only: the rows of `runs` and
 * `stages` (by database triggers), agent launches, git pushes and GitHub writes. One database sequence orders them all.
 * Pass [github], [git] and [launcher] to the world, call [install], and [begin] where the recording starts.
 */
internal class GoldenRecorder : CallLog {
    private lateinit var services: Services
    private val calls = CopyOnWriteArrayList<CallEvent>()
    @Volatile private var from = Long.MAX_VALUE
    /** Why the scenario itself is no valid recording (e.g. the reviewers did not run in parallel). */
    val problems = CopyOnWriteArrayList<String>()

    val recording: Boolean get() = from != Long.MAX_VALUE

    fun github(inner: GitHub): GitHub = RecordingGitHub(inner, this)
    fun git(inner: GitOps): GitOps = RecordingGit(inner, this)
    fun launcher(inner: AgentLauncher): AgentLauncher = object : AgentLauncher {
        override fun launch(spec: LaunchSpec): AgentProcess = record({ seq -> launchEvent(seq, spec) }) { e ->
            inner.launch(spec).also { p -> (e as? LaunchEvent)?.process = p as FakeProcess }
        }
    }

    /** Adds the sequence, the log table and the triggers to the world's own test database. */
    fun install(services: Services) {
        this.services = services
        services.db.conn { c -> c.createStatement().use { st -> INSTALL.forEach { st.execute(it) } } }
    }

    fun begin() {
        check(!recording) { "The recording has begun already" }
        from = next()
    }

    private fun next(): Long = services.db.queryOne("SELECT nextval('golden_seq') AS n") { it.getLong("n") }!!

    override fun <T> record(event: (seq: Long) -> CallEvent, call: (CallEvent?) -> T): T {
        if (!recording) return call(null)
        val e = event(next())
        calls += e
        try {
            return call(e)
        } catch (x: Throwable) {
            e.error = x.message ?: x.javaClass.simpleName
            throw x
        }
    }

    /** The grant is read now: the token is revoked when the stage ends. */
    private fun launchEvent(seq: Long, spec: LaunchSpec): LaunchEvent {
        val token = Regex("Bearer ([^\"]+)").find(spec.mcpConfigJson)?.groupValues?.get(1) ?: error("No MCP token for the ${spec.kind}")
        val grant = services.mcpRegistry.lookup(token) ?: error("The MCP token of the ${spec.kind} has no grant")
        val round = services.db.queryOne("SELECT round FROM stages WHERE session_id = ?", spec.sessionId) { it.getInt("round") }
        return LaunchEvent(seq, grant.runId, round, spec, grant.tools.sorted(), grant.sandboxScope.name)
    }

    /** How much was recorded so far: unchanged for a while means nothing happens any more. */
    private fun size(): Int = calls.size + services.db.queryOne("SELECT count(*) AS n FROM golden_log") { it.getInt("n") }!!

    /** Waits until the jobs of every recorded run have ended and nothing was recorded for [quietMs]. */
    fun finish(quietMs: Long = 500, timeoutMs: Long = 30_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        var size = size()
        var since = System.nanoTime()
        while (true) {
            check(System.nanoTime() < deadline) { "The scenario did not come to rest within $timeoutMs ms" }
            Thread.sleep(20)
            val now = size()
            if (now != size || allRuns().any { services.orchestrator.job(it) != null }) {
                size = now
                since = System.nanoTime()
            } else if (System.nanoTime() - since >= quietMs * 1_000_000) return
        }
    }

    private fun rows(): List<RowEvent> = services.db.query("SELECT * FROM golden_log ORDER BY seq") { rs ->
        RowEvent(
            rs.getLong("seq"), rs.getLong("tx"), rs.getString("op") == "INSERT", rs.uuid("run_id"), rs.getString("role"),
            rs.getString("old_status") to rs.getString("new_status"), rs.intOrNull("old_round") to rs.intOrNull("new_round"),
            rs.getString("old_model") to rs.getString("new_model"), rs.getString("old_verdict") to rs.getString("new_verdict"),
        )
    }

    /** Every run of the world in the order of creation, also those from before [begin]. */
    private fun allRuns(): List<UUID> = rows().filter { it.role == null && it.created }.map { it.runId }

    /** The files of [scenario]: its own and the shared system prompts and schemas it names. Call [finish] first. */
    fun render(scenario: String, dataDir: Path): Map<String, String> {
        check(recording) { "Nothing was recorded" }
        val rows = rows()
        val events = (rows.filter { it.seq > from } + calls).sortedBy { it.seq }
        val shared = sortedMapOf<String, String>()
        val text = buildString {
            append("Golden file of the scenario '$scenario': what the pipeline does, in order (server/README.md \"Golden files\").\n")
            sortParallel(events).forEach { append('\n'); event(it, shared) }
            val recorded = events.mapNotNull { (it as? RowEvent)?.runId }.toSet()
            rows.filter { it.role == null && it.created && it.runId in recorded }.forEach { append('\n'); finalState(it.runId) }
        }
        val normalizer = GoldenNormalizer(rows.filter { it.role == null && it.created }.map { it.runId }, dataDir)
        return linkedMapOf("$scenario.txt" to normalizer.apply(text)) + shared.mapValues { normalizer.apply(it.value) }
    }

    private fun StringBuilder.event(e: GoldenEvent, shared: MutableMap<String, String>) {
        when (e) {
            is RowEvent -> row(e)
            is LaunchEvent -> launch(e, shared)
            is PushEvent -> append("== git push (${e.kind}) ${e.branch}\n")
            is GitHubEvent -> {
                append("== github ${e.operation} ${e.repo}\n")
                for ((name, value) in e.fields) field(name, value)
            }
        }
        (e as? CallEvent)?.error?.let { append("failed: $it\n") }
    }

    private fun StringBuilder.field(name: String, value: Any?) {
        val text = when (value) {
            null -> "(none)"
            is Collection<*> -> if (value.isEmpty()) "(none)" else value.joinToString(", ")
            else -> value.toString()
        }
        append(name).append(if ('\n' in text) ":\n" else ": ").append(text).append('\n')
    }

    private fun StringBuilder.row(e: RowEvent) {
        append("== ").append(if (e.role == null) "run ${e.runId}" else "stage ${e.role}, run ${e.runId}, round ${e.round.second}")
        append(if (e.created) " created: " else ": ")
        fun part(name: String, v: Pair<Any?, Any?>): String? = when {
            e.created -> v.second?.let { "$name $it" }
            v.first == v.second -> null
            else -> "$name ${v.first ?: "(none)"} -> ${v.second ?: "(none)"}"
        }
        append(listOfNotNull(
            part("status", e.status), part("round", e.round).takeIf { e.role == null || !e.created }, part("model", e.model), part("verdict", e.verdict),
        ).joinToString(", ")).append('\n')
    }

    private fun StringBuilder.launch(e: LaunchEvent, shared: MutableMap<String, String>) {
        val spec = e.spec
        append("== launch ${spec.kind}, run ${e.runId}, ${e.round?.let { "round $it" } ?: "no stage"}\n")
        append("model: ${spec.model}\nworking directory: ${spec.workDir}\narguments:\n")
        val args = AgentCommand.args("claude", spec, "<mcp-config>").toMutableList()
        fun share(flag: String, path: String, content: (String) -> String) {
            val i = args.indexOf(flag).takeIf { it >= 0 } ?: return
            val text = content(args[i + 1]).trimEnd() + "\n"
            val before = shared.put(path, text)
            if (before != null && before != text) problems += "$path differs within the scenario:\n" + unifiedDiff("first", "later", before, text)
            args[i + 1] = "<golden/$path>"
        }
        val workspace = if ("This project is a workspace" in spec.appendSystemPrompt.orEmpty()) "-workspace" else ""
        share("--append-system-prompt", "system/${spec.kind}$workspace.txt") { it }
        share("--json-schema", "schema/${if (spec.kind == "approver") "approval" else "review"}.json") {
            PRETTY.encodeToString(JsonElement.serializer(), AppJson.parseToJsonElement(it))
        }
        args.forEachIndexed { i, a ->
            // A flag's value goes on the flag's line.
            if (i > 0 && !a.startsWith("-") && args[i - 1].startsWith("-")) append(' ').append(a) else append(if (i == 0) "  " else "\n  ").append(a)
        }
        append("\nMCP tools:\n")
        e.tools.forEach { append("  ").append(it).append('\n') }
        append("sandbox scope: ${e.scope}\n")
        spec.prompt?.let { append("--- task prompt\n").append(it.trimEnd('\n')).append('\n') }
        // A steerable stage gets its task prompt as the first message.
        for (line in e.process?.written.orEmpty().drop(if (spec.steerable) 1 else 0)) {
            append("--- message on stdin\n").append(messageText(line).trimEnd('\n')).append('\n')
        }
        append("--- end of launch\n")
    }

    private fun messageText(line: String): String {
        val content = AppJson.parseToJsonElement(line).jsonObject["message"]?.jsonObject?.get("content") ?: return line
        return runCatching { content.jsonPrimitive.contentOrNull }.getOrNull() ?: content.toString()
    }

    private fun StringBuilder.finalState(runId: UUID) {
        val r = services.runs.get(runId)!!
        append("== final state of run $runId\n")
        field("status", r.status)
        field("round", r.round)
        field("max rounds", r.maxRounds)
        field("base branch", r.baseBranch)
        field("merge policy", r.mergePolicy)
        field("partial", r.partial)
        field("failure kind", r.failureKind)
        field("failed step", r.failedStep)
        field("error", r.error)
        append("stages (role | round | model | status | verdict | summary):\n")
        for (s in services.runs.stages(runId)) {
            append(listOf(s.role, s.round, s.model, s.status, s.verdict ?: "-", s.summary?.replace("\n", "\\n") ?: "-").joinToString(" | ", "  ", "\n"))
        }
    }

    private companion object {
        val PRETTY = Json { prettyPrint = true }

        /** Only the columns that are recorded: a new column of these tables does not disturb the triggers. */
        val INSTALL = listOf(
            "CREATE SEQUENCE golden_seq",
            """CREATE TABLE golden_log (
                seq BIGINT PRIMARY KEY, tx BIGINT NOT NULL, op TEXT NOT NULL, run_id UUID NOT NULL, role TEXT,
                old_status TEXT, new_status TEXT, old_round INT, new_round INT, old_model TEXT, new_model TEXT, old_verdict TEXT, new_verdict TEXT
            )""",
            """CREATE FUNCTION golden_run() RETURNS trigger LANGUAGE plpgsql AS ${'$'}golden${'$'}
            BEGIN
                IF TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM NEW.status OR OLD.round IS DISTINCT FROM NEW.round THEN
                    INSERT INTO golden_log(seq, tx, op, run_id, old_status, new_status, old_round, new_round)
                    VALUES (nextval('golden_seq'), txid_current(), TG_OP, NEW.id, OLD.status, NEW.status, OLD.round, NEW.round);
                END IF;
                RETURN NULL;
            END ${'$'}golden${'$'}""",
            """CREATE FUNCTION golden_stage() RETURNS trigger LANGUAGE plpgsql AS ${'$'}golden${'$'}
            BEGIN
                IF TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM NEW.status OR OLD.round IS DISTINCT FROM NEW.round
                    OR OLD.model IS DISTINCT FROM NEW.model OR OLD.verdict IS DISTINCT FROM NEW.verdict THEN
                    INSERT INTO golden_log(seq, tx, op, run_id, role, old_status, new_status, old_round, new_round, old_model, new_model, old_verdict, new_verdict)
                    VALUES (nextval('golden_seq'), txid_current(), TG_OP, NEW.run_id, NEW.role, OLD.status, NEW.status, OLD.round, NEW.round,
                        OLD.model, NEW.model, OLD.verdict, NEW.verdict);
                END IF;
                RETURN NULL;
            END ${'$'}golden${'$'}""",
            "CREATE TRIGGER golden_run AFTER INSERT OR UPDATE OF status, round ON runs FOR EACH ROW EXECUTE FUNCTION golden_run()",
            "CREATE TRIGGER golden_stage AFTER INSERT OR UPDATE OF status, round, model, verdict ON stages FOR EACH ROW EXECUTE FUNCTION golden_stage()",
        )
    }
}

/** Records the four pushes; a default method of [inner] that calls another of them stays inside it, so each push counts once. */
private class RecordingGit(private val inner: GitOps, private val log: CallLog) : GitOps by inner {
    private fun push(kind: String, branch: String, call: () -> Unit) = log.record({ PushEvent(it, kind, branch) }) { call() }

    override fun push(id: AgentIdentity, worktree: Path, branch: String, home: Path) =
        push("normal", branch) { inner.push(id, worktree, branch, home) }
    override fun pushCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) =
        push("normal", branch) { inner.pushCommit(id, worktree, branch, sha, home) }
    override fun pushFastForward(id: AgentIdentity, worktree: Path, branch: String, home: Path) =
        push("fast-forward", branch) { inner.pushFastForward(id, worktree, branch, home) }
    override fun pushFastForwardCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) =
        push("fast-forward", branch) { inner.pushFastForwardCommit(id, worktree, branch, sha, home) }
}

private class RecordingGitHub(private val inner: GitHub, private val log: CallLog) : GitHub by inner {
    override fun client(token: String): GitHubClient = RecordingGitHubClient(inner.client(token), log)
}

/**
 * Records every write with its full content. The reads are delegated; [READS] names them, so that a method that is new in
 * [GitHubClient] must be put in one of the two places ([GoldenFilesTest]).
 */
internal class RecordingGitHubClient(private val inner: GitHubClient, private val log: CallLog) : GitHubClient by inner {
    private fun <T> write(operation: String, org: String, repo: String, vararg fields: Pair<String, Any?>, call: () -> T): T =
        log.record({ GitHubEvent(it, operation, "$org/$repo", fields.toList()) }) { call() }

    override fun createIssue(org: String, repo: String, title: String, body: String, labels: List<String>): GhIssue =
        write("createIssue", org, repo, "title" to title, "labels" to labels, "body" to body) { inner.createIssue(org, repo, title, body, labels) }
    override fun comment(org: String, repo: String, number: Int, body: String) =
        write("comment", org, repo, "number" to number, "body" to body) { inner.comment(org, repo, number, body) }
    override fun createComment(org: String, repo: String, number: Int, body: String): Long =
        write("createComment", org, repo, "number" to number, "body" to body) { inner.createComment(org, repo, number, body) }
    override fun updateComment(org: String, repo: String, commentId: Long, body: String) =
        write("updateComment", org, repo, "comment" to commentId, "body" to body) { inner.updateComment(org, repo, commentId, body) }
    override fun uploadFiles(org: String, repo: String, branch: String, files: Map<String, ByteArray>, message: String): String =
        write("uploadFiles", org, repo, "branch" to branch, "files" to files.keys.sorted(), "message" to message) { inner.uploadFiles(org, repo, branch, files, message) }
    override fun addLabels(org: String, repo: String, number: Int, labels: List<String>) =
        write("addLabels", org, repo, "number" to number, "labels" to labels) { inner.addLabels(org, repo, number, labels) }
    override fun removeLabel(org: String, repo: String, number: Int, label: String) =
        write("removeLabel", org, repo, "number" to number, "label" to label) { inner.removeLabel(org, repo, number, label) }
    override fun closeIssue(org: String, repo: String, number: Int) =
        write("closeIssue", org, repo, "number" to number) { inner.closeIssue(org, repo, number) }
    override fun createPull(org: String, repo: String, head: String, base: String, title: String, body: String): GhPull =
        write("createPull", org, repo, "head" to head, "base" to base, "title" to title, "body" to body) { inner.createPull(org, repo, head, base, title, body) }
    override fun squashMerge(org: String, repo: String, number: Int, title: String, expectedHeadSha: String?, message: String?) =
        write("squashMerge", org, repo, "number" to number, "title" to title, "expected head" to expectedHeadSha, "message" to message) {
            inner.squashMerge(org, repo, number, title, expectedHeadSha, message)
        }
    override fun createBranch(org: String, repo: String, branch: String, sha: String) =
        write("createBranch", org, repo, "branch" to branch, "sha" to sha) { inner.createBranch(org, repo, branch, sha) }
    override fun createTag(org: String, repo: String, tag: String, sha: String) =
        write("createTag", org, repo, "tag" to tag, "sha" to sha) { inner.createTag(org, repo, tag, sha) }
    override fun createRelease(org: String, repo: String, tag: String, name: String, body: String): GhRelease =
        write("createRelease", org, repo, "tag" to tag, "name" to name, "body" to body) { inner.createRelease(org, repo, tag, name, body) }
    override fun requestReviewers(org: String, repo: String, number: Int, reviewers: List<String>, teamReviewers: List<String>) =
        write("requestReviewers", org, repo, "number" to number, "reviewers" to reviewers, "teams" to teamReviewers) {
            inner.requestReviewers(org, repo, number, reviewers, teamReviewers)
        }
    override fun updatePull(org: String, repo: String, number: Int, title: String, body: String) =
        write("updatePull", org, repo, "number" to number, "title" to title, "body" to body) { inner.updatePull(org, repo, number, title, body) }
    override fun closePull(org: String, repo: String, number: Int) =
        write("closePull", org, repo, "number" to number) { inner.closePull(org, repo, number) }
    override fun mergePull(org: String, repo: String, number: Int, method: String, commitTitle: String?, expectedHeadSha: String?): String? =
        write("mergePull", org, repo, "number" to number, "method" to method, "title" to commitTitle, "expected head" to expectedHeadSha) {
            inner.mergePull(org, repo, number, method, commitTitle, expectedHeadSha)
        }
    override fun deleteBranch(org: String, repo: String, branch: String) =
        write("deleteBranch", org, repo, "branch" to branch) { inner.deleteBranch(org, repo, branch) }
    override fun rerunWorkflowRun(org: String, repo: String, runId: Long, failedOnly: Boolean) =
        write("rerunWorkflowRun", org, repo, "workflow run" to runId, "failed only" to failedOnly) { inner.rerunWorkflowRun(org, repo, runId, failedOnly) }
    override fun createGitlinkCommit(org: String, repo: String, parentSha: String, path: String, sha: String, message: String): String =
        write("createGitlinkCommit", org, repo, "parent" to parentSha, "path" to path, "sha" to sha, "message" to message) {
            inner.createGitlinkCommit(org, repo, parentSha, path, sha, message)
        }
    override fun createGitlinksCommit(org: String, repo: String, parentSha: String, links: Map<String, String>, message: String): String =
        write("createGitlinksCommit", org, repo, "parent" to parentSha, "links" to links.toSortedMap(), "message" to message) {
            inner.createGitlinksCommit(org, repo, parentSha, links, message)
        }
    override fun forceUpdateBranch(org: String, repo: String, branch: String, sha: String, force: Boolean) =
        write("forceUpdateBranch", org, repo, "branch" to branch, "sha" to sha, "force" to force) { inner.forceUpdateBranch(org, repo, branch, sha, force) }
    override fun createLabel(org: String, repo: String, name: String, color: String, description: String): Boolean =
        write("createLabel", org, repo, "name" to name, "color" to color, "description" to description) { inner.createLabel(org, repo, name, color, description) }
    override fun createOrgRepo(
        org: String, name: String, description: String?, visibility: String, autoInit: Boolean, gitignoreTemplate: String?, licenseTemplate: String?,
    ): GhRepo = write(
        "createOrgRepo", org, name, "description" to description, "visibility" to visibility, "readme" to autoInit,
        "gitignore" to gitignoreTemplate, "license" to licenseTemplate,
    ) { inner.createOrgRepo(org, name, description, visibility, autoInit, gitignoreTemplate, licenseTemplate) }
    override fun createRepoFromTemplate(org: String, template: String, name: String, description: String?, private: Boolean): GhRepo =
        write("createRepoFromTemplate", org, name, "template" to template, "description" to description, "private" to private) {
            inner.createRepoFromTemplate(org, template, name, description, private)
        }

    companion object {
        /** The methods that change nothing on GitHub (`rememberCheckRunsRefused` only keeps a note in memory). */
        val READS = setOf(
            "currentUser", "listOrgRepos", "getRepo", "listIssues", "getIssue", "listComments", "findOpenPull", "getFile", "getFileBytes", "branchSha",
            "tagCommit", "releaseByTag", "getPull", "listPulls", "combinedStatus", "checkRuns", "workflowRuns", "workflowRunJobs", "checkRunsRefused",
            "rememberCheckRunsRefused", "branchRules", "jobLogTail", "approvingReviews", "compare", "commitExists", "gitlinkAt", "listLabels", "rateLimit",
            "gitignoreTemplates", "licenses", "orgAllowsInternal",
        )
    }
}
