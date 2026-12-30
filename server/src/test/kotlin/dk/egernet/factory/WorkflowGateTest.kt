package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.WorkflowFile
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.pipeline.WorkflowGate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A run's workflow files wait for its owner before anything is pushed (docs/ARCHITECTURE.md §6 "Workflow files"): real git with
 * a local bare repository as `origin`, and fake builders that commit in their worktree.
 */
class WorkflowGateTest {
    private val ci = ".github/workflows/ci.yml"
    private val remotes: Path = Files.createTempDirectory("agern-workflow-gate")
    private val origin: Path = remotes.resolve("demo-app.git")
    private val outside: Path = remotes.resolve("outside")
    private val git = OutsideCommitsTest.OutsideGit(CliGitOps(System.getenv("PATH") ?: "/usr/bin:/bin", "https://github.invalid/", localOnly = false))
    private val world = TestWorld(twoFactor = false, gitOps = git)
    private val s = world.services
    private val alice = world.user("alice")
    private val bob = world.user("bob")
    private val extra = CopyOnWriteArrayList<Services>()

    /** What the builder does in its worktree, by the number of builders so far. */
    @Volatile private var build: (Path, Int) -> Unit = { wt, _ -> write(wt, "feature.txt", "feature\n") }
    @Volatile private var changesOnce = false
    @Volatile private var approver = "APPROVE"
    private val prompts = CopyOnWriteArrayList<String>()

    init {
        gitIn(remotes, "init", "-q", "--bare", "-b", "main", "$origin")
        gitIn(remotes, "clone", "-q", "$origin", "$outside")
        gitIn(outside, "checkout", "-q", "-b", "main")
        onMain(ci, "on: push\n")
        world.github.cloneUrls["demo-app"] = "$origin"
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo it.")
                "builder" -> { prompts += p.spec.prompt.orEmpty(); build(p.spec.workDir, prompts.size); p.result("Done.") }
                "approver" -> p.result(null, buildJsonObject { put("verdict", approver); put("summary", "approver: $approver") })
                else -> {
                    val changes = changesOnce && p.spec.kind == "code"
                    if (changes) changesOnce = false
                    p.result(null, buildJsonObject {
                        put("verdict", if (changes) "CHANGES" else "PASS"); put("summary", "ok")
                        put("findings", buildJsonArray { if (changes) add(buildJsonObject { put("severity", "major"); put("file", "x"); put("detail", "Fix it") }) })
                    })
                }
            }
            p.exit(0)
        }
    }

    @AfterTest fun tearDown() {
        extra.forEach { it.stop() }
        world.close()
        remotes.toFile().deleteRecursively()
    }

    private fun gitIn(cwd: Path, vararg args: String): String {
        val pb = ProcessBuilder(listOf("git", "-c", "user.name=T", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false") + args)
            .directory(cwd.toFile()).redirectErrorStream(true)
        pb.environment()["HOME"] = "$remotes"
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0) { "git ${args.joinToString(" ")} in $cwd failed: $out" }
        return out
    }

    /** Commits [file] in [repo], unless it is like that already (a builder may run again in an update round). */
    private fun write(repo: Path, file: String, text: String) {
        val f = repo.resolve(file)
        if (Files.exists(f) && Files.readString(f) == text) return
        Files.createDirectories(f.parent); Files.writeString(f, text)
        gitIn(repo, "add", "-A", "--", file); gitIn(repo, "commit", "-q", "-m", "Change $file")
    }

    private fun onMain(file: String, text: String) { write(outside, file, text); gitIn(outside, "push", "-q", "origin", "main") }
    private fun policy(p: String) = s.projectSettings.put("demo-app", ProjectSettingsDto(mergePolicy = p), alice.id)
    private fun await(id: UUID): RunRecord = world.awaitRun(id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN, 60_000)
    private fun run(): RunRecord = await(runBlocking { s.orchestrator.start(alice, "demo-app", 1, null) }.id)
    private fun review(id: UUID) = s.runs.toDto(s.runs.get(id)!!).workflowReview
    private fun allow(id: UUID, key: String = review(id)!!.key) = runBlocking { s.factory.decideWorkflows(alice, id, key, allow = true) }
    private fun code(block: () -> Unit) = assertFailsWith<ApiException> { block() }.code
    private fun onRemote(branch: String?, file: String): String? = runCatching { gitIn(origin, "show", "refs/heads/$branch:$file") }.getOrNull()
    private fun eventually(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 60_000
        while (!cond()) { check(System.currentTimeMillis() < until) { "timed out waiting for: $what" }; Thread.sleep(20) }
    }

    /** [r] waits before its first push: nothing of it is on GitHub. */
    private fun assertWaits(r: RunRecord) {
        assertEquals(RunStatus.NEEDS_HUMAN, r.status, r.error)
        assertEquals(FailureKind.WORKFLOWS_UNAPPROVED, r.failureKind)
        assertTrue(git.pushes.isEmpty(), "${git.pushes}")
        assertNull(r.prNumber)
        assertNull(onRemote(r.branch, ci))
    }

    @Test
    fun `a changed workflow is pushed only after the owner allowed it, also with an automatic merge policy`() {
        policy(MergePolicy.AUTOMATIC)
        build = { wt, _ -> write(wt, ci, "on: [push, pull_request]\u202e\n") }
        val r = run()
        assertWaits(r)
        assertContains(r.error!!, "The branch changes `$ci`.")
        assertEquals(listOf(RunWorkflowFileDto(ci, "changed")), review(r.id)!!.files)
        val shown = runBlocking { s.factory.workflowReview(alice, r.id) }
        assertContains(shown.diff!!, "-on: push\n+on: [push, pull_request]\u202e\n")
        assertTrue(s.runs.stages(r.id).none { it.status in setOf("pending", "running") })
        // Only the owner, only what was shown, and not through the merge approval.
        assertEquals("forbidden", code { runBlocking { s.factory.decideWorkflows(bob, r.id, shown.key, true) } })
        assertEquals("workflow_review_changed", code { allow(r.id, "0".repeat(64)) })
        assertEquals("workflow_review_pending", code { runBlocking { s.orchestrator.approve(alice, r.id) } })
        assertTrue(git.pushes.isEmpty())

        allow(r.id, shown.key)
        val done = await(r.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals("on: [push, pull_request]\u202e\n", onRemote(done.branch, ci))
        assertEquals(1, prompts.size, "the build is not repeated")
        assertNull(review(r.id))
        assertEquals("run_not_waiting", code { allow(r.id, shown.key) })
    }

    @Test
    fun `a workflow that main changed meanwhile waits too, an ordinary file does not`() {
        build = { wt, _ -> onMain("README.md", "new\n"); onMain(ci, "on: workflow_dispatch\n"); write(wt, "feature.txt", "x\n") }
        val r = run()
        assertWaits(r)
        assertEquals(listOf(RunWorkflowFileDto(ci, "outdated")), review(r.id)!!.files)
        assertContains(r.error!!, "did not change `$ci`, but the version in it is not the current one of `main`")
        allow(r.id)
        await(r.id)
        assertTrue(git.pushes.isNotEmpty())
    }

    @Test
    fun `a run without such changes is pushed at once`() {
        build = { wt, _ -> onMain("README.md", "new\n"); write(wt, "feature.txt", "x\n") }
        val r = run()
        assertEquals(RunStatus.MERGED, r.status, r.error)
        assertNull(s.runs.workflowReviews.get(r.id))
    }

    @Test
    fun `an approval holds for later commits until a workflow file changes again`() {
        changesOnce = true
        build = { wt, n -> if (n == 1) write(wt, ci, "one\n") else write(wt, "fix.txt", "fix\n") }
        val r = run()
        assertWaits(r)
        allow(r.id)
        val done = await(r.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals(1, done.round)
        assertEquals("fix\n", onRemote(done.branch, "fix.txt"))
    }

    @Test
    fun `an approval lapses when a workflow file changes after it`() {
        changesOnce = true
        build = { wt, n -> write(wt, ci, "version $n\n") }
        val r = run()
        val first = review(r.id)!!.key
        allow(r.id)
        val again = await(r.id)
        assertEquals(RunStatus.NEEDS_HUMAN, again.status, again.error)
        assertEquals(FailureKind.WORKFLOWS_UNAPPROVED, again.failureKind)
        assertEquals("version 1\n", onRemote(again.branch, ci))
        assertEquals("workflow_review_changed", code { allow(r.id, first) })
        // The open pull request is not merged at its older commit meanwhile.
        assertNotNull(again.prNumber)
        assertEquals("workflow_review_pending", code { runBlocking { s.orchestrator.approve(alice, r.id) } })
        allow(r.id)
        val done = await(r.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals("version 2\n", onRemote(done.branch, ci))
    }

    @Test
    fun `rejected, the run ends and a run that continues from it is asked about again`() {
        build = { wt, n -> if (n == 1) write(wt, ci, "bad\n") else write(wt, "more.txt", "x\n") }
        val r = run()
        val ended = runBlocking { s.factory.decideWorkflows(alice, r.id, review(r.id)!!.key, allow = false) }
        assertEquals(RunStatus.FAILED, ended.status)
        assertContains(ended.error!!, "@alice did not allow the branch's workflow files: `$ci`")
        assertNull(ended.workflowReview)
        assertEquals(RetryMode.CONTINUE, s.orchestrator.retryOptions(s.runs.get(r.id)!!).recommended)
        val next = await(runBlocking { s.orchestrator.retry(alice, r.id, RetryMode.CONTINUE) }.id)
        assertContains(prompts.last(), "did not allow the branch's workflow files")
        assertWaits(next)
        // Continued without a decision: again a new run that asks.
        val third = await(runBlocking { s.orchestrator.retry(alice, next.id, RetryMode.CONTINUE) }.id)
        assertEquals(RunStatus.FAILED, s.runs.get(next.id)!!.status)
        assertWaits(third)
    }

    @Test
    fun `the run still waits after a server restart and goes on from there`() {
        build = { wt, _ -> write(wt, ci, "changed\n") }
        val r = run()
        // Allowed, but the server stopped before the run went on.
        assertTrue(s.runs.workflowReviews.approve(r.id, review(r.id)!!.key, "alice"))
        val after = Services(world.cfg, s.db, world.github, git, world.launcher).also { extra += it }
        after.recoverAfterRestart()
        assertWaits(after.runs.get(r.id)!!)
        after.orchestrator.checksSettleSeconds = 0
        runBlocking { after.factory.decideWorkflows(alice, r.id, after.runs.toDto(after.runs.get(r.id)!!).workflowReview!!.key, allow = true) }
        val done = await(r.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals("changed\n", onRemote(done.branch, ci))
    }

    @Test
    fun `the run goes on by itself when the conversation takes the change back`() {
        build = { wt, _ -> write(wt, ci, "changed\n"); write(wt, "feature.txt", "x\n") }
        val r = run()
        val wt = s.workspaces.runDir("alice", "demo-app", r.id)
        world.launcher.advisor = { p, _ -> p.init(); write(wt, ci, "on: push\n"); p.result("Taken back.") }
        runBlocking { s.factory.talkToRun(alice, r.id, "Leave the workflow alone") }
        eventually("the run merged") { s.runs.get(r.id)!!.status == RunStatus.MERGED }
        assertEquals("on: push\n", onRemote(r.branch, ci))
        assertEquals(1, prompts.size)
    }

    @Test
    fun `a change from the conversation of a finished run waits before its follow-up review`() {
        approver = "ESCALATE"
        val r = run()
        assertEquals(RunStatus.NEEDS_HUMAN, r.status, r.error)
        val pushed = git.pushes.size
        val wt = s.workspaces.runDir("alice", "demo-app", r.id)
        world.launcher.advisor = { p, _ -> p.init(); write(wt, ci, "changed\n"); p.result("Changed.") }
        runBlocking { s.factory.talkToRun(alice, r.id, "Change the workflow") }
        eventually("the review waits") { s.runs.get(r.id)!!.reviewState == ReviewState.REQUIRED && review(r.id) != null }
        assertEquals(pushed, git.pushes.size)
        assertEquals("on: push\n", onRemote(r.branch, ci))
        eventually("the agent is idle") { !s.agents.isAdvisorBusy(s.runs.get(r.id)!!.advisorSessionId!!) }
        allow(r.id)
        eventually("the follow-up review is done") { s.runs.get(r.id)!!.reviewState == ReviewState.NONE }
        assertEquals("changed\n", onRemote(r.branch, ci))
        assertNull(review(r.id))
    }

    @Test
    fun `a conflict resolved in an update round waits, and the round runs again once it is allowed`() {
        approver = "ESCALATE"
        build = { wt, _ ->
            if (Files.exists(gitDir(wt).resolve("MERGE_HEAD"))) { Files.writeString(wt.resolve(ci), "resolved\n"); gitIn(wt, "add", "-A"); gitIn(wt, "commit", "-q", "--no-edit") }
            else write(wt, ci, "mine\n")
        }
        val r = run()
        allow(r.id)
        assertEquals(RunStatus.NEEDS_HUMAN, await(r.id).status)
        onMain(ci, "theirs\n")
        runBlocking { s.factory.updateRun(alice, r.id) }
        eventually("the round stopped") { review(r.id) != null && s.orchestrator.job(r.id) == null }
        assertEquals("mine\n", onRemote(r.branch, ci))
        assertContains(s.runs.get(r.id)!!.error!!, "did not finish: Not pushed: GitHub runs the workflows")
        allow(r.id)
        eventually("the second round pushed") { onRemote(r.branch, ci) == "resolved\n" }
        eventually("the round is over") { s.orchestrator.job(r.id) == null }
    }

    private fun gitDir(wt: Path) = wt.resolve(gitIn(wt, "rev-parse", "--git-dir").trim())

    @Test
    fun `what cannot be shown in full cannot be allowed`() {
        build = { wt, _ -> write(wt, ci, "# padding\n".repeat(WorkflowGate.MAX_DIFF / 10) + "on: push\n") }
        val r = run()
        assertWaits(r)
        assertFalse(review(r.id)!!.showable)
        assertNull(runBlocking { s.factory.workflowReview(alice, r.id) }.diff)
        assertEquals("workflow_diff_too_large", code { allow(r.id) })
        assertTrue(git.pushes.isEmpty())
    }

    @Test
    fun `no agent or token has a tool for it`() {
        val tools = McpRegistry.CHAT_TOOLS + McpRegistry.STAGE_TOOLS + McpRegistry.PERSONAL_TOOLS
        assertTrue(tools.none { "workflow" in it }, "$tools")
    }

    @Test
    fun `the key covers paths, modes and contents, not the order`() {
        val a = WorkflowFile("a", WorkflowFile.CHANGED, "100644", "1"); val b = WorkflowFile("b", WorkflowFile.OUTDATED, "100644", "2")
        val key = WorkflowGate.key(listOf(a, b))
        assertEquals(key, WorkflowGate.key(listOf(b, a)))
        for (other in listOf(listOf(a), listOf(a, b.copy(blob = "3")), listOf(a, b.copy(mode = "120000")), listOf(a, b.copy(path = "c")))) assertTrue(key != WorkflowGate.key(other), "$other")
    }

    @Test
    fun `a workspace member is compared with its own base branch`() {
        val w = TestWorld(twoFactor = false)
        try {
            w.launcher.stage = { p ->
                p.init()
                if (p.spec.kind == "spec-writer" || p.spec.kind == "builder") p.result("## Spec\nDo it.")
                else p.result(null, buildJsonObject { put("verdict", if (p.spec.kind == "approver") "APPROVE" else "PASS"); put("summary", "ok"); put("findings", buildJsonArray { }) })
                p.exit(0)
            }
            w.git.deleteWorktrees = true
            w.git.workflowAnswer = { _, _ -> listOf(WorkflowFile(ci, WorkflowFile.CHANGED, "100644", "1")) }
            val owner = w.user("alice")
            val id = runBlocking { w.services.orchestrator.start(owner, "demo-workspace", 1, null) }.id
            val r = w.awaitRun(id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN)
            assertEquals(FailureKind.WORKFLOWS_UNAPPROVED, r.failureKind, r.error)
            assertEquals(listOf<Pair<String, String?>>("dev" to null), w.git.workflowChecks.toList())
            assertTrue(w.git.pushes.isEmpty())
            runBlocking { w.services.factory.decideWorkflows(owner, id, w.services.runs.toDto(r).workflowReview!!.key, allow = true) }
            assertEquals(RunStatus.MERGED, w.awaitRun(id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN).status)
            assertEquals(1, w.git.pushes.size)
        } finally {
            w.close()
        }
    }
}
