package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Checks before a run is merged (docs/ARCHITECTURE.md §6 "Checks before a merge"). */
class RunChecksTest {
    private val clock = MutableClock()
    private val world = TestWorld(clock = clock, twoFactor = false)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")
    private val extraServices = CopyOnWriteArrayList<Services>()

    @AfterTest fun tearDown() {
        extraServices.forEach { it.stop() }
        runBlocking {
            for (svc in extraServices) withTimeoutOrNull(10_000) { svc.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        }
        world.close()
    }

    /** Called on the builder's thread with the run's branch, before anything is pushed. */
    @Volatile private var onBuild: (String) -> Unit = {}
    /** Called on the approver's thread before it answers. */
    @Volatile private var beforeApproval: () -> Unit = {}
    @Volatile private var approverVerdict = "APPROVE"

    init {
        s.orchestrator.checksPollMillis = 20
        s.releaseMerger.checksSettleSeconds = 0
        world.launcher.stage = { p ->
            when (p.spec.kind) {
                "spec-writer" -> { p.init(); p.result("## Spec\nDo the thing."); p.exit(0) }
                "builder" -> {
                    Regex("on branch `([^`]+)`").find(p.spec.prompt ?: "")?.groupValues?.get(1)?.let { onBuild(it) }
                    p.init(); p.result("Built it."); p.exit(0)
                }
                "approver" -> {
                    beforeApproval()
                    p.init()
                    p.result(null, buildJsonObject { put("verdict", approverVerdict); put("summary", "approver says $approverVerdict") })
                    p.exit(0)
                }
                else -> {
                    p.init()
                    p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "fine"); put("findings", buildJsonArray { }) })
                    p.exit(0)
                }
            }
        }
    }

    private fun issue(title: String) = gh.addIssue("demo-app", title, "body").number
    private fun start(n: Int) = runBlocking { s.orchestrator.start(alice, "demo-app", n, null) }
    private fun await(id: UUID, vararg statuses: String) = world.awaitRun(id, statuses.toSet())
    private fun ended(id: UUID) = await(id, RunStatus.MERGED, RunStatus.NEEDS_HUMAN, RunStatus.FAILED, RunStatus.CANCELLED)
    private fun headOf(run: RunRecord) = "sha-${run.branch}-${gh.commitsOf("demo-app", run.branch!!).size}"
    private fun comments(n: Int) = gh.client("fake-alice").listComments("test-org", "demo-app", n).map { it.body ?: "" }
    private fun code(block: suspend () -> Unit) = assertFailsWith<ApiException> { runBlocking { block() } }.let { it.status.value to it.code }

    /** A run whose approver approved and that now waits for its checks; [setUp] sets the checks on its branch first. */
    private fun waitingRun(title: String, setUp: (String) -> Unit = { gh.setCheckRun("demo-app", it, "build", "in_progress") }): RunRecord {
        onBuild = setUp
        val run = start(issue(title))
        return await(run.id, RunStatus.WAITING_FOR_CHECKS)
    }

    private fun eventually(what: String, cond: () -> Boolean) = runBlocking {
        withTimeoutOrNull(10_000) { while (!cond()) delay(20) } ?: error("not reached: $what")
    }

    // ------------------------------------------------------------ outcomes

    @Test
    fun `passed checks merge at once, pinned to the evaluated head`() {
        onBuild = { gh.setCheckRun("demo-app", it, "build", "completed", "success") }
        val run = ended(start(issue("Green")).id)
        assertEquals(RunStatus.MERGED, run.status, run.error)
        assertEquals(headOf(run), gh.squashMergeShas[run.prNumber!!])
        val checks = s.runs.toDto(run).checks!!
        assertEquals("passed", checks.state)
        assertEquals(headOf(run), checks.sha)
        assertNull(checks.waitingSince)
        assertTrue(comments(run.issueNumber).any { it.contains("**Agern: merged**") && it.contains("approved by the approver agent") })
    }

    @Test
    fun `pending checks wait and merge by themselves when they pass`() {
        val run = waitingRun("Pending")
        val dto = s.runs.toDto(run)
        assertEquals("pending", dto.checks!!.state)
        assertEquals(listOf(RunCheckItemDto("build", "pending")), dto.checks!!.items)
        assertNotNull(dto.checks!!.waitingSince)
        assertEquals(clock.now.plus(Duration.ofMinutes(60)).toString().take(16), dto.checks!!.deadline!!.take(16))
        assertNotNull(s.orchestrator.job(run.id), "a job waits for the checks")
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals(headOf(done), gh.squashMergeShas[done.prNumber!!])
        assertNull(s.runs.toDto(done).checks!!.deadline)
    }

    @Test
    fun `the wait ends in needs_human after the time limit`() {
        val run = waitingRun("Slow")
        clock.advance(Duration.ofMinutes(61))
        val done = ended(run.id)
        assertEquals(RunStatus.NEEDS_HUMAN, done.status)
        assertEquals(FailureKind.CHECKS, done.failureKind)
        assertEquals(FailedStep.MERGE, done.failedStep)
        assertTrue(done.error!!.contains("did not finish within 60 minutes"), done.error)
        assertTrue(done.error!!.contains("Approve again to wait again, or merge anyway on the run page."), done.error)
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
    }

    @Test
    fun `failed checks need a human, are named on the issue and the pull request, and a later approval merges`() {
        onBuild = {
            gh.setCheckRun("demo-app", it, "build", "completed", "failure", url = "https://github.com/test-org/demo-app/runs/1")
            gh.setStatus("demo-app", it, "ci/lint", "success")
        }
        val run = ended(start(issue("Red")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertEquals(FailureKind.CHECKS, run.failureKind)
        assertEquals(FailedStep.MERGE, run.failedStep)
        assertTrue(run.error!!.contains("[build](https://github.com/test-org/demo-app/runs/1) (failure)"), run.error)
        assertTrue(run.error!!.contains("`${headOf(run).take(7)}`"), run.error)
        assertFalse(run.error!!.contains("did not run to completion"))
        assertTrue(comments(run.issueNumber).any { it.startsWith("**Agern: needs a human.**") && it.contains("[build]") })
        assertTrue(comments(run.prNumber!!).any { it.startsWith("**Agern: not merged.**") && it.contains("[build]") })
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
        val checks = s.runs.toDto(run).checks!!
        assertEquals("failed", checks.state)
        assertEquals(listOf(RunCheckItemDto("build", "failed", "failure", "https://github.com/test-org/demo-app/runs/1")), checks.items)

        // Approving again evaluates the current head from scratch.
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        val merged = runBlocking { s.orchestrator.approve(alice, run.id) }
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertNull(merged.failureKind)
        assertTrue(comments(run.issueNumber).any { it.contains("**Agern: merged**") && it.contains("(approved by @alice)") })
    }

    @Test
    fun `the not merged comment is on the pull request before the run needs a human`() {
        onBuild = { gh.setCheckRun("demo-app", it, "build", "completed", "failure") }
        val seen = CopyOnWriteArrayList<String>()
        val runId = java.util.concurrent.atomic.AtomicReference<UUID>()
        gh.onComment = { _, _, body ->
            if (body.startsWith("**Agern: not merged.**")) {
                seen += runCatching { s.runs.get(runId.get())!!.status }.getOrElse { "error: $it" }
            }
        }
        // The checks are read after the build, so the run's id is known before the comment can come.
        runId.set(start(issue("Red first")).id)
        val run = ended(runId.get())
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertEquals(1, seen.size, "one not merged comment")
        assertFalse(seen.single() == RunStatus.NEEDS_HUMAN || seen.single().startsWith("error"), "status when the comment was posted: ${seen.single()}")
    }

    @Test
    fun `startup failures and cancellations fail with a re-run hint, an unstarted workflow waits`() {
        s.orchestrator.checksRerunGraceMillis = 0
        onBuild = { gh.setWorkflowRun("demo-app", it, "CI", "completed", "startup_failure", url = "https://github.com/test-org/demo-app/actions/runs/7") }
        val first = await(start(issue("Startup")).id, RunStatus.WAITING_FOR_CHECKS)
        // A startup failure has no jobs: the whole workflow run is re-run, once.
        assertEquals(1, gh.actions.count { it.startsWith("rerun demo-app ") }, gh.actions.toString())
        gh.completeWorkflowRun("demo-app", first.branch!!, "CI", "startup_failure")
        val startup = ended(first.id)
        assertEquals(1, gh.actions.count { it.startsWith("rerun demo-app ") })
        assertEquals(RunStatus.NEEDS_HUMAN, startup.status)
        assertTrue(startup.error!!.contains("[CI](https://github.com/test-org/demo-app/actions/runs/7) (startup\\_failure)"), startup.error)
        assertTrue(startup.error!!.contains("Some checks did not run to completion"), startup.error)

        onBuild = { gh.setCheckRun("demo-app", it, "build", "completed", "cancelled") }
        val cancelled = ended(start(issue("Cancelled")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, cancelled.status)
        assertTrue(cancelled.error!!.contains("Re-run them on GitHub, then approve again."), cancelled.error)

        // Queued, not started: no check runs at all, only the workflow run shows it.
        val queued = waitingRun("Queued") { gh.setWorkflowRun("demo-app", it, "CI", "queued") }
        assertEquals("pending", s.runs.toDto(queued).checks!!.state)
        gh.setWorkflowRun("demo-app", queued.branch!!, "CI", "completed", "success")
        assertEquals(RunStatus.MERGED, ended(queued.id).status)
    }

    @Test
    fun `when the head moves while waiting the approval ends, whatever the new head's checks say`() {
        val red = waitingRun("Moves red")
        val firstHead = headOf(red)
        gh.addCommit("demo-app", red.branch!!, "a human fix")
        gh.setCheckRun("demo-app", red.branch!!, "build", "completed", "failure")
        val blocked = ended(red.id)
        assertEquals(RunStatus.NEEDS_HUMAN, blocked.status)
        assertEquals(firstHead, s.runs.toDto(blocked).checks!!.sha)
        assertEquals(headOf(blocked), blocked.mergeTarget!!.headSha)

        val green = waitingRun("Moves green")
        gh.addCommit("demo-app", green.branch!!, "another commit")
        gh.setCheckRun("demo-app", green.branch!!, "build", "completed", "success")
        val lapsed = ended(green.id)
        assertEquals(RunStatus.NEEDS_HUMAN, lapsed.status)
        assertTrue("has a new commit" in lapsed.mergeTarget!!.lapsed!!, lapsed.error)
        assertEquals(0, gh.mergeCallsOf(lapsed.prNumber!!))
    }

    @Test
    fun `no checks wait out the settle period, counted from the push`() {
        s.orchestrator.checksSettleSeconds = 60
        val run = waitingRun("No checks") { }
        val dto = s.runs.toDto(run)
        assertEquals("awaiting", dto.checks!!.state)
        assertTrue(dto.checks!!.detail.startsWith("No checks yet"), dto.checks!!.detail)
        clock.advance(Duration.ofSeconds(61))
        val merged = ended(run.id)
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertEquals("none", s.runs.toDto(merged).checks!!.state)

        // Pushed by Agern longer ago than the settle period: merged at the first evaluation.
        onBuild = { branch -> world.git.headSha = "sha-$branch-0" }
        beforeApproval = { clock.advance(Duration.ofSeconds(90)) }
        val pushed = ended(start(issue("Pushed long ago")).id)
        assertEquals(RunStatus.MERGED, pushed.status, pushed.error)
        assertEquals("none", s.runs.toDto(pushed).checks!!.state)
    }

    @Test
    fun `with the settle period at 0 a run without checks merges at once`() {
        val run = ended(start(issue("Zero settle")).id)
        assertEquals(RunStatus.MERGED, run.status, run.error)
        assertEquals("none", s.runs.toDto(run).checks!!.state)
    }

    @Test
    fun `a refused checks read needs a human at once, a transient one waits`() {
        onBuild = { gh.checksFailure = 403 }
        val run = ended(start(issue("Refused")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertEquals(FailureKind.CHECKS, run.failureKind)
        assertTrue(run.error!!.contains("Could not read the checks of #${run.prNumber}"), run.error)
        assertTrue(run.error!!.contains(PERMISSION_SENTENCE), run.error)
        assertFalse(run.error!!.contains("checks and Actions"), run.error)

        val transient = waitingRun("Transient") { gh.checksFailure = 502 }
        assertEquals("unknown", s.runs.toDto(transient).checks!!.state)
        gh.checksFailure = null
        assertEquals(RunStatus.MERGED, ended(transient.id).status)
    }

    // ------------------------------------------------------------ check runs refused: the Actions API

    /** Sets a green workflow run `CI` with a green job `build` on [branch], and refuses the check runs. */
    private fun actionsOnly(branch: String, jobStatus: String = "completed", jobConclusion: String? = "success") {
        gh.checkRunsFailure = 403
        val done = jobStatus == "completed"
        gh.setWorkflowRun("demo-app", branch, "CI", if (done) "completed" else "in_progress", if (done) jobConclusion else null)
        gh.setWorkflowJob("demo-app", branch, "CI", "build", jobStatus, jobConclusion, url = "https://github.com/test-org/demo-app/actions/runs/1/job/2")
        gh.setStatus("demo-app", branch, "ci/lint", "success")
    }

    @Test
    fun `with check runs refused, green jobs merge without a human`() {
        onBuild = { actionsOnly(it) }
        val run = ended(start(issue("Actions green")).id)
        assertEquals(RunStatus.MERGED, run.status, run.error)
        val checks = s.runs.toDto(run).checks!!
        assertEquals("passed", checks.state)
        assertTrue(checks.detail.endsWith(ChecksSummary.VIA_ACTIONS_NOTE), checks.detail)
        assertEquals(1, gh.checkRunReads.get())
    }

    @Test
    fun `with check runs refused, a job in progress waits and merges when it passes`() {
        val run = waitingRun("Actions pending") { actionsOnly(it, "in_progress", null) }
        val checks = s.runs.toDto(run).checks!!
        assertEquals("pending", checks.state)
        assertTrue(checks.detail.startsWith("Pending: "), checks.detail)
        assertTrue(checks.detail.contains("build"), checks.detail)
        assertTrue(checks.detail.endsWith(ChecksSummary.VIA_ACTIONS_NOTE), checks.detail)
        assertTrue(checks.items.any { it.name == "build" && it.state == "pending" }, checks.items.toString())

        gh.setWorkflowJob("demo-app", run.branch!!, "CI", "build", "completed", "success")
        gh.workflowRunsByBranch["demo-app:${run.branch}"]!!.computeIfPresent("CI") { _, wr -> wr.copy(status = "completed", conclusion = "success") }
        val merged = ended(run.id)
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertEquals(1, gh.checkRunReads.get())
    }

    @Test
    fun `with check runs refused, a failed job needs a human naming the job`() {
        onBuild = { actionsOnly(it, "completed", "failure") }
        val run = ended(start(issue("Actions red")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertEquals(FailureKind.CHECKS, run.failureKind)
        assertTrue(run.error!!.contains("[build](https://github.com/test-org/demo-app/actions/runs/1/job/2) (failure)"), run.error)
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
    }

    @Test
    fun `with check runs and workflow runs refused, the run needs a human and is not merged`() {
        onBuild = {
            actionsOnly(it)
            gh.workflowRunsFailure = 403
        }
        val run = ended(start(issue("Nothing readable")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertEquals(FailureKind.CHECKS, run.failureKind)
        assertTrue(run.error!!.contains("Could not read the checks of #${run.prNumber}"), run.error)
        assertTrue(run.error!!.contains(PERMISSION_SENTENCE), run.error)
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
    }

    @Test
    fun `a pull request closed on GitHub while waiting is not merged and cancels the run`() {
        val run = waitingRun("Closed")
        gh.closePull(run.prNumber!!)
        val done = ended(run.id)
        assertEquals(RunStatus.CANCELLED, done.status)
        assertEquals("Pull request #${run.prNumber} was closed on GitHub without being merged.", done.error)
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
    }

    @Test
    fun `a pull request merged on GitHub while waiting ends the run merged on GitHub`() {
        val run = waitingRun("Merged outside")
        gh.mergeOnGitHub(run.prNumber!!, by = "carol")
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status)
        assertTrue(done.mergedOnGitHub)
        assertEquals("carol", done.mergedBy)
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") || it.startsWith("close demo-app") })
    }

    // ------------------------------------------------------------ waiting state

    @Test
    fun `cancel stops the wait`() {
        val run = waitingRun("Cancel me")
        val cancelled = runBlocking { s.orchestrator.cancel(alice, run.id) }
        assertEquals(RunStatus.CANCELLED, cancelled.status)
        assertNull(s.orchestrator.job(run.id))
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        runBlocking { delay(200) }
        assertEquals(RunStatus.CANCELLED, s.runs.get(run.id)!!.status)
        assertTrue(gh.actions.none { it.startsWith("merge demo-app") })
    }

    @Test
    fun `a waiting run is active, refuses the advisor and blocks another run of the issue`() {
        val run = waitingRun("Active")
        assertEquals(409 to "run_not_waiting", code { s.orchestrator.talk(alice, run.id, "hi") })
        assertEquals(409 to "active_run_exists", code { s.orchestrator.start(alice, "demo-app", run.issueNumber, null) })
        assertTrue(s.runs.list("demo-app", activeOnly = true).any { it.id == run.id })
        assertTrue(s.runs.list(null, activeOnly = false, statuses = setOf(RunStatus.WAITING_FOR_CHECKS)).any { it.id == run.id })
        assertEquals(0, s.runs.countInProgress())
    }

    @Test
    fun `the owner's approval waits too, and the replies say so`() {
        approverVerdict = "ESCALATE"
        onBuild = { gh.setCheckRun("demo-app", it, "build", "queued") }
        val run = ended(start(issue("Escalated")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val reply = runBlocking { s.factory.handleCommand(chat, alice, "/factory approve ${run.id}") }
        assertEquals(
            "Run ${run.id} is waiting for checks on `${headOf(run).take(7)}` (Pending: build); it merges by itself when they pass.", reply,
        )
        assertEquals(RunStatus.WAITING_FOR_CHECKS, s.runs.get(run.id)!!.status)
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        val merged = ended(run.id)
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertTrue(comments(run.issueNumber).any { it.contains("**Agern: merged**") && it.contains("(approved by @alice)") })
    }

    @Test
    fun `factory_approve_run has no way to override the checks`() {
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val token = s.mcpRegistry.issue(McpGrant(chat.id, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS))
        val tools = runBlocking { AppJson.parseToJsonElement(s.mcp.handle(token, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").second!!) }
            .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
        val approve = tools.single { it["name"]!!.jsonPrimitive.content == "factory_approve_run" }
        // `update` starts "Update and merge" (a new review and approval); it never merges past the checks.
        // `closeIssue` only chooses the issue's fate (docs/ARCHITECTURE.md §6 "Partial delivery").
        assertEquals(setOf("runId", "update", "closeIssue"), approve["inputSchema"]!!.jsonObject["properties"]!!.jsonObject.keys)
        assertTrue(approve["description"]!!.jsonPrimitive.content.contains("waits for the checks"))
        assertTrue(tools.none { t -> t["name"]!!.jsonPrimitive.content.let { it.contains("anyway") || it.contains("override") } })
        val help = runBlocking { s.factory.handleCommand(chat, alice, "/factory help") }
        assertFalse(help.contains("anyway"), help)
    }

    @Test
    fun `a waiting run survives a restart and goes on waiting`() {
        val run = waitingRun("Restart")
        val deadline = s.runs.get(run.id)!!.checksDeadline
        s.stop()
        assertEquals(RunStatus.WAITING_FOR_CHECKS, s.runs.get(run.id)!!.status)
        val s2 = Services(world.cfg, s.db, gh, world.git, world.launcher, clock = clock)
        extraServices += s2
        s2.orchestrator.checksPollMillis = 20
        s2.recoverAfterRestart()
        val after = s2.runs.get(run.id)!!
        assertEquals(RunStatus.WAITING_FOR_CHECKS, after.status)
        assertEquals(deadline, after.checksDeadline)
        assertNotNull(s2.orchestrator.job(run.id))
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        val done = runBlocking {
            withTimeoutOrNull(10_000) {
                while (s2.runs.get(run.id)!!.status != RunStatus.MERGED) delay(20)
            }
            s2.runs.get(run.id)!!
        }
        assertEquals(RunStatus.MERGED, done.status, done.error)
    }

    // ------------------------------------------------------------ merge anyway

    @Test
    fun `the owner merges anyway from needs_human, recorded on the run, the pull request and the issue`() {
        world.user("bob")
        val bob = s.users.byUsername("bob")!!
        onBuild = { gh.setCheckRun("demo-app", it, "e2e", "completed", "failure") }
        val run = ended(start(issue("Override")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        val sha = headOf(run)
        assertEquals(403 to "forbidden", code { s.orchestrator.mergeAnyway(bob, run.id, sha) })
        assertEquals(409 to "checks_changed", code { s.orchestrator.mergeAnyway(alice, run.id, "sha-other") })
        val merged = runBlocking { s.orchestrator.mergeAnyway(alice, run.id, sha) }
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertEquals(sha, gh.squashMergeShas[run.prNumber!!])
        val checks = s.runs.toDto(merged).checks!!
        assertEquals("alice", checks.overriddenBy)
        assertNotNull(checks.overriddenAt)
        assertEquals("Failed: e2e", checks.detail)
        assertTrue(comments(run.prNumber!!).any { it == "**Agern:** @alice merged this pull request although its checks had not passed on `${sha.take(7)}` (Failed: e2e)." })
        assertTrue(comments(run.issueNumber).any { it.contains("**Agern: merged**") && it.contains("(approved by @alice, despite checks: Failed: e2e)") })
        // Nothing left to override.
        assertEquals(409 to "run_not_overridable", code { s.orchestrator.mergeAnyway(alice, run.id, sha) })
    }

    @Test
    fun `the owner merges anyway while waiting, and a head that moved since is not merged`() {
        val run = waitingRun("Override waiting")
        val merged = runBlocking { s.orchestrator.mergeAnyway(alice, run.id, headOf(run)) }
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertNull(s.orchestrator.job(run.id))
        assertEquals("alice", s.runs.toDto(merged).checks!!.overriddenBy)

        onBuild = { gh.setCheckRun("demo-app", it, "build", "completed", "failure") }
        val red = ended(start(issue("Override moved")).id)
        val seen = headOf(red)
        gh.addCommit("demo-app", red.branch!!, "pushed after the owner looked")
        assertEquals(409 to "approval_target_changed", code { s.orchestrator.mergeAnyway(alice, red.id, seen) })
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(red.id)!!.status)
        assertNull(gh.squashMergeShas[red.prNumber!!])
    }

    @Test
    fun `merge anyway over HTTP is owner only and bound to the head`() = io.ktor.server.testing.testApplication {
        application { agernModule(s) }
        world.user("bob")
        suspend fun login(user: String, pw: String) = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }.also { c ->
            assertEquals(200, c.post("/api/auth/login") {
                header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"username":"$user","password":"$pw"}""")
            }.status.value)
        }
        val a = login("alice", "pw-a")
        val b = login("bob", "pw-b")
        onBuild = { gh.setCheckRun("demo-app", it, "build", "completed", "failure") }
        val run = ended(start(issue("Override HTTP")).id)
        suspend fun post(c: io.ktor.client.HttpClient, sha: String) = c.post("/api/runs/${run.id}/merge-anyway") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"headSha":"$sha"}""")
        }
        assertEquals(403, post(b, headOf(run)).status.value)
        val changed = post(a, "abc")
        assertEquals(409, changed.status.value)
        assertTrue(changed.bodyAsText().contains("checks_changed"))
        val ok = post(a, headOf(run))
        assertEquals(200, ok.status.value, ok.bodyAsText())
        val dto = AppJson.parseToJsonElement(ok.bodyAsText()).jsonObject
        assertEquals("merged", dto["status"]!!.jsonPrimitive.content)
        assertEquals("alice", dto["checks"]!!.jsonObject["overriddenBy"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------ release runs

    private fun release(name: String, issues: List<Int>): ReleaseRecord = runBlocking {
        val r = s.releases.create(alice, "demo-app", name, "")
        s.releases.assign(alice, "demo-app", issues, r.id)
        s.releaseStore.get(r.id)!!
    }

    private fun ReleaseRecord.issue(n: Int) = issues.single { it.number == n }

    @Test
    fun `release runs pass the same gate, their issue stays running while they wait`() {
        val red = issue("Release red")
        val green = issue("Release green")
        onBuild = { branch ->
            if (branch.contains("release-red")) gh.setCheckRun("demo-app", branch, "build", "completed", "failure")
            else gh.setCheckRun("demo-app", branch, "build", "in_progress")
        }
        val r = release("gate", listOf(red, green))
        runBlocking { s.releases.start(alice, r.id) }
        // The failed one is held; the release goes on with the next issue, which waits for its checks.
        eventually("red held") { s.releaseStore.get(r.id)!!.issue(red).state == ReleaseIssueState.HELD }
        val redRun = s.runs.get(s.releaseStore.get(r.id)!!.issue(red).runId!!)!!
        assertEquals(FailureKind.CHECKS, redRun.failureKind)
        eventually("green waiting") {
            s.releaseStore.get(r.id)!!.issue(green).runId?.let { s.runs.get(it)?.status } == RunStatus.WAITING_FOR_CHECKS
        }
        val greenRun = s.runs.get(s.releaseStore.get(r.id)!!.issue(green).runId!!)!!
        assertEquals(ReleaseIssueState.RUNNING, s.releaseStore.get(r.id)!!.issue(green).state)
        assertTrue(gh.actions.none { it == "merge demo-app #${greenRun.prNumber}" })
        gh.setCheckRun("demo-app", greenRun.branch!!, "build", "completed", "success")
        eventually("green merged") { s.releaseStore.get(r.id)!!.issue(green).state == ReleaseIssueState.MERGED }
        assertEquals(headOf(greenRun), gh.squashMergeShas[greenRun.prNumber!!])
        assertTrue(comments(green).any { it.contains("**Agern: merged** pull request #${greenRun.prNumber} into `release/gate`") })
    }

    @Test
    fun `the wait limit is configured in minutes`() {
        val base = mapOf("FACTORY_MASTER_KEY" to java.util.Base64.getEncoder().encodeToString(ByteArray(32)), "FACTORY_GITHUB_ORG" to "o")
        assertEquals(60L, Config.fromEnv(base).runChecksWaitMinutes)
        assertEquals(5L, Config.fromEnv(base + ("FACTORY_RUN_CHECKS_WAIT_MINUTES" to "5")).runChecksWaitMinutes)
        for (bad in listOf("0", "1441", "soon")) {
            assertFailsWith<IllegalArgumentException> { Config.fromEnv(base + ("FACTORY_RUN_CHECKS_WAIT_MINUTES" to bad)) }
        }
    }
    // ------------------------------------------------------------ GitHub's rules on the base branch (issue #145)

    private fun requireOnMain(vararg checks: String) =
        gh.setRules("demo-app", "main", dk.egernet.factory.github.GhBranchRules(checks.toSet()))

    @Test
    fun `a required check that has not reported keeps the approver's merge waiting, and it merges once it reports`() {
        requireOnMain("ci/required")
        val run = await(start(issue("Required by rules")).id, RunStatus.WAITING_FOR_CHECKS)
        val checks = s.runs.toDto(run).checks!!
        assertEquals("pending", checks.state)
        assertTrue(checks.byRules)
        assertEquals("main", checks.base)
        assertEquals(listOf(RunCheckItemDto("ci/required", "pending", required = true, expected = true)), checks.items)
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
        // Never merged anyway over the rules.
        assertEquals(409 to "rules_block_merge", code { s.orchestrator.mergeAnyway(alice, run.id, checks.sha) })
        gh.setStatus("demo-app", run.branch!!, "ci/required", "success")
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals(1, gh.mergeCallsOf(done.prNumber!!))
    }

    @Test
    fun `the owner's approval of a needs_human run waits for a required check too`() {
        requireOnMain("ci/required")
        approverVerdict = "ESCALATE"
        val run = ended(start(issue("Escalated, rules")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        val approved = runBlocking { s.orchestrator.approve(alice, run.id) }
        assertEquals(RunStatus.WAITING_FOR_CHECKS, approved.status)
        assertTrue(s.runs.toDto(approved).checks!!.byRules)
        gh.setStatus("demo-app", run.branch!!, "ci/required", "success")
        assertEquals(RunStatus.MERGED, ended(run.id).status)
    }

    @Test
    fun `a 405 for required checks Agern could not read waits instead of needing a human`() {
        requireOnMain("ci/required")
        gh.rulesHidden = true
        s.orchestrator.ruleRetryMillis = 60_000
        val run = await(start(issue("Hidden rules")).id, RunStatus.WAITING_FOR_CHECKS)
        val pr = run.prNumber!!
        eventually("refused once") { gh.mergeCallsOf(pr) == 1 }
        val checks = s.runs.toDto(s.runs.get(run.id)!!).checks!!
        assertEquals("pending", checks.state)
        assertTrue(checks.byRules)
        assertEquals("GitHub's rules on `main` require 1 status checks; 1 have not succeeded yet (1 have not reported).", checks.detail)
        Thread.sleep(200)
        assertEquals(1, gh.mergeCallsOf(pr), "not tried again within the interval")
        gh.setStatus("demo-app", run.branch!!, "ci/required", "success")
        clock.advance(Duration.ofSeconds(61))
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals(2, gh.mergeCallsOf(pr))
    }

    @Test
    fun `another rule violation is explained once, on one line, and needs a human`() {
        gh.setRules("demo-app", "main", dk.egernet.factory.github.GhBranchRules(requiredApprovals = 1))
        gh.rulesHidden = true
        val run = ended(start(issue("Needs a review")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        val expected = "GitHub's rules on `main` require an approving review of pull request #${run.prNumber}. Ask a reviewer to approve it on GitHub, then approve again."
        assertTrue(run.error!!.startsWith(expected), run.error)
        assertFalse(run.error!!.contains("\n"), run.error)
    }

    // ------------------------------------------------------------ automatic re-run (issue #172)

    private fun reruns(id: UUID) = s.runs.toDto(s.runs.get(id)!!).checkReruns
    private fun dto(id: UUID) = s.runs.toDto(s.runs.get(id)!!)

    @Test
    fun `a cancelled workflow run is re-run once and the run merges when it passes`() {
        s.orchestrator.checksRerunGraceMillis = 0
        onBuild = { gh.setWorkflowRun("demo-app", it, "Manual (screenshots and PDF)", "completed", "cancelled") }
        val run = await(start(issue("Cancelled manual")).id, RunStatus.WAITING_FOR_CHECKS)
        assertEquals(1, gh.actions.count { it.startsWith("rerun-failed-jobs demo-app ") }, gh.actions.toString())
        val rerun = reruns(run.id).single()
        assertEquals(headOf(run), rerun.sha)
        assertEquals(listOf(RunCheckRerunItemDto("Manual (screenshots and PDF)", "cancelled")), rerun.items)
        assertEquals("pending", dto(run.id).checks!!.state)
        assertTrue(comments(run.prNumber!!).none { it.startsWith("**Agern: not merged.**") }, "no comment for a re-run")
        gh.completeWorkflowRun("demo-app", run.branch!!, "Manual (screenshots and PDF)", "success")
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals(1, reruns(run.id).size, "the re-run stays on the run")
        assertEquals(1, gh.actions.count { it.startsWith("rerun-failed-jobs demo-app ") })
    }

    @Test
    fun `a re-run that fails again needs a human, and a failed read in the grace period keeps waiting`() {
        s.orchestrator.checksRerunGraceMillis = 120_000
        onBuild = { gh.setWorkflowRun("demo-app", it, "CI", "completed", "timed_out") }
        val run = await(start(issue("Times out twice")).id, RunStatus.WAITING_FOR_CHECKS)
        // GitHub still reports the old conclusion right after the request: within the grace period that waits.
        gh.completeWorkflowRun("demo-app", run.branch!!, "CI", "timed_out")
        Thread.sleep(300)
        assertEquals(RunStatus.WAITING_FOR_CHECKS, s.runs.get(run.id)!!.status)
        assertEquals("Re-running: CI", dto(run.id).checks!!.detail)
        clock.advance(Duration.ofMinutes(3))
        val done = ended(run.id)
        assertEquals(RunStatus.NEEDS_HUMAN, done.status)
        assertEquals(FailureKind.CHECKS, done.failureKind)
        assertTrue(done.error!!.contains("Agern re-ran CI once on this commit; the checks failed again."), done.error)
        assertTrue(done.error!!.contains("Re-run them on GitHub, then approve again."), done.error)
        assertEquals(1, gh.actions.count { it.startsWith("rerun-failed-jobs demo-app ") })
    }

    @Test
    fun `a failed job with an infrastructure marker is re-run, a plain test failure is not`() {
        s.orchestrator.checksRerunGraceMillis = 0
        onBuild = {
            gh.setWorkflowRun("demo-app", it, "Debian install", "completed", "failure")
            gh.setWorkflowJobs("demo-app", it, "Debian install", listOf(
                dk.egernet.factory.github.FakeGitHub.FakeJob("install", "failure", "Get:1 ...\nE: Failed to fetch http://archive.ubuntu.com/x.deb\n"),
                dk.egernet.factory.github.FakeGitHub.FakeJob("lint", "success"),
            ))
        }
        val run = await(start(issue("Apt hiccup")).id, RunStatus.WAITING_FOR_CHECKS)
        assertEquals(listOf(RunCheckRerunItemDto("Debian install", "infrastructure", "E: Failed to fetch")), reruns(run.id).single().items)
        assertEquals("pending", dto(run.id).checks!!.state)
        gh.completeWorkflowRun("demo-app", run.branch!!, "Debian install", "success")
        assertEquals(RunStatus.MERGED, ended(run.id).status)

        onBuild = {
            gh.setWorkflowRun("demo-app", it, "Tests", "completed", "failure")
            gh.setWorkflowJobs("demo-app", it, "Tests", listOf(dk.egernet.factory.github.FakeGitHub.FakeJob("unit", "failure", "3 tests failed")))
        }
        val red = ended(start(issue("Real failure")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, red.status)
        assertTrue(reruns(red.id).isEmpty())
        assertEquals(1, gh.actions.count { it.startsWith("rerun-failed-jobs demo-app ") })
    }

    @Test
    fun `with rerunChecks off nothing is re-run`() {
        s.projectSettings.put("demo-app", ProjectSettingsDto(rerunChecks = false), alice.id)
        onBuild = { gh.setWorkflowRun("demo-app", it, "CI", "completed", "cancelled") }
        val run = ended(start(issue("No re-run")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertTrue(gh.actions.none { it.startsWith("rerun") }, gh.actions.toString())
        assertTrue(reruns(run.id).isEmpty())
    }

    @Test
    fun `a refused re-run needs a human and says so`() {
        gh.rerunFailure = 403
        onBuild = { gh.setWorkflowRun("demo-app", it, "CI", "completed", "cancelled") }
        val run = ended(start(issue("Refused re-run")).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertTrue(run.error!!.contains("Agern could not re-run them (Resource not accessible by personal access token)."), run.error)
        assertTrue(reruns(run.id).isEmpty())
    }

    // ------------------------------------------------------------ watching after failed checks (issue #172)

    /** A run that needs a human because its check run `build` failed on its head. */
    private fun failedRun(title: String): RunRecord {
        onBuild = { gh.setCheckRun("demo-app", it, "build", "completed", "failure") }
        val run = ended(start(issue(title)).id)
        assertEquals(RunStatus.NEEDS_HUMAN, run.status, run.error)
        assertEquals(FailureKind.CHECKS, run.failureKind)
        return run
    }

    private fun watch() = runBlocking { s.orchestrator.watchChecksOnce() }

    @Test
    fun `checks that turn green on the watched head merge without a new approval`() {
        val run = failedRun("Re-run on GitHub")
        val checks = dto(run.id).checks!!
        assertEquals(clock.now.plus(Duration.ofMinutes(60)).toString().take(16), checks.watchUntil!!.take(16))
        assertTrue(run.error!!.contains("Agern keeps watching `${headOf(run).take(7)}` until"), run.error)
        // Still failing: nothing happens.
        watch()
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        watch()
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertNull(done.failureKind)
        assertEquals(headOf(run), gh.squashMergeShas[run.prNumber!!])
        assertTrue(comments(run.issueNumber).any { it.contains("**Agern: merged**") && it.contains("approved by the approver agent") })
        assertEquals(1, comments(run.issueNumber).count { it.startsWith("**Agern: needs a human.**") })
        assertTrue(gh.actions.any { it == "unlabel demo-app#${run.issueNumber} needs-human" }, gh.actions.toString())
    }

    @Test
    fun `while watched, re-run checks that are pending show as pending, then merge`() {
        val run = failedRun("Watched pending")
        gh.setCheckRun("demo-app", run.branch!!, "build", "in_progress")
        watch()
        val d = dto(run.id)
        assertEquals(RunStatus.NEEDS_HUMAN, d.status)
        assertEquals("pending", d.checks!!.state)
        assertNotNull(d.checks!!.watchUntil)
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        watch()
        assertEquals(RunStatus.MERGED, ended(run.id).status)
    }

    @Test
    fun `a new commit ends the watch, nothing merges by itself, and an approval merges`() {
        val run = failedRun("Watched moved")
        gh.addCommit("demo-app", run.branch!!, "a fix")
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        watch()
        val d = dto(run.id)
        assertEquals(RunStatus.NEEDS_HUMAN, d.status)
        assertNull(d.checks!!.watchUntil)
        assertEquals(headOf(s.runs.get(run.id)!!), d.checks!!.sha)
        assertEquals("passed", d.checks!!.state)
        assertNull(s.orchestrator.job(run.id))
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
        val target = d.mergeTarget!!
        assertEquals(headOf(run) to false, target.headSha to target.reviewed)
        assertEquals(409 to "approval_target_unreviewed", code { s.orchestrator.approve(alice, run.id) })
        val merged = runBlocking { s.orchestrator.approve(alice, run.id, headSha = target.headSha, base = target.base) }
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
    }

    @Test
    fun `after the deadline the watch ends and green checks do not merge`() {
        val run = failedRun("Watched too long")
        clock.advance(Duration.ofMinutes(61))
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        watch()
        assertNull(s.runs.get(run.id)!!.checksWatchSha)
        watch()
        Thread.sleep(100)
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
    }

    @Test
    fun `the owner's approval during a watch clears it and waits for the checks`() {
        val run = failedRun("Approved while watched")
        gh.setCheckRun("demo-app", run.branch!!, "build", "in_progress")
        val approved = runBlocking { s.orchestrator.approve(alice, run.id) }
        assertEquals(RunStatus.WAITING_FOR_CHECKS, approved.status)
        assertNull(s.runs.get(run.id)!!.checksWatchSha)
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        val done = ended(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        assertEquals(headOf(done), gh.squashMergeShas[done.prNumber!!])
    }

    @Test
    fun `a watch survives a restart`() {
        val run = failedRun("Watched restart")
        s.stop()
        val s2 = Services(world.cfg, s.db, gh, world.git, world.launcher, clock = clock)
        extraServices += s2
        s2.recoverAfterRestart()
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        runBlocking { s2.orchestrator.watchChecksOnce() }
        val done = runBlocking {
            withTimeoutOrNull(10_000) { while (s2.runs.get(run.id)!!.status != RunStatus.MERGED) delay(20) }
            s2.runs.get(run.id)!!
        }
        assertEquals(RunStatus.MERGED, done.status, done.error)
    }

    @Test
    fun `opening the run re-reads the checks of the current head and never merges`() {
        s.orchestrator.outsideCheckMillis = 0
        val run = failedRun("Refresh on view")
        gh.setCheckRun("demo-app", run.branch!!, "build", "in_progress")
        val pending = runBlocking { s.factory.getRun(alice, run.id) }
        assertEquals(RunStatus.NEEDS_HUMAN, pending.status)
        assertEquals("pending", pending.checks!!.state)
        gh.setCheckRun("demo-app", run.branch!!, "build", "completed", "success")
        val green = runBlocking { s.factory.getRun(alice, run.id) }
        assertEquals("passed", green.checks!!.state)
        Thread.sleep(100)
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
        // A GitHub problem answers the stored state.
        gh.checksFailure = 502
        assertEquals(RunStatus.NEEDS_HUMAN, runBlocking { s.factory.getRun(alice, run.id) }.status)
    }

    private companion object {
        const val PERMISSION_SENTENCE = "The run owner's GitHub token needs read access to commit statuses and Actions (fine-grained token: " +
            "the repository permissions \"Commit statuses\" and \"Actions\", read-only; classic token: the `repo` scope)."
    }
}
