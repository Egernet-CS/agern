package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.github.GhBranchRules
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Approving a release while its checks are running, and GitHub's rules on the target branch (issue #145;
 * docs/ARCHITECTURE.md §6 "Approval", "Approved, waiting for checks", "Checks", "GitHub refuses the merge").
 */
class ReleaseApprovalWaitTest {
    private val clock = MutableClock(java.time.Instant.now())
    private val world = TestWorld(twoFactor = false, clock = clock)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")
    private val bob = world.user("bob")
    private val admin = world.user("root", admin = true)
    private val extraServices = CopyOnWriteArrayList<Services>()
    private val behaviour = ConcurrentHashMap<String, String>()

    @AfterTest fun tearDown() {
        extraServices.forEach { it.stop() }
        runBlocking {
            for (svc in extraServices) withTimeoutOrNull(10_000) { svc.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        }
        world.close()
    }

    init {
        s.releaseMerger.mergeablePollMillis = 20
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo it.")
                "builder" -> p.result("Built it.")
                "approver" -> p.result(null, buildJsonObject { put("verdict", "APPROVE"); put("summary", "ok") })
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "ok"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
    }

    // ------------------------------------------------------------ helpers

    private fun issue(title: String) = gh.addIssue("demo-app", title, "body").number

    private fun awaitRelease(id: UUID, what: String, services: Services = s, cond: (ReleaseRecord) -> Boolean): ReleaseRecord =
        runBlocking {
            withTimeoutOrNull(15_000) {
                while (true) {
                    val r = services.releaseLocks.of(id).withLock { services.releaseStore.get(id)!! }
                    if (cond(r)) return@withTimeoutOrNull r
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") null
            } ?: error("not reached: $what (${services.releaseStore.get(id)})")
        }

    /** A manual release of [n] issues, started and ready with its pull request and its checks read. */
    private fun ready(name: String, vararg titles: String): ReleaseRecord {
        val r = runBlocking {
            val r = s.releases.create(alice, "demo-app", name, "", null)
            s.releases.assign(alice, "demo-app", titles.map { issue(it) }, r.id)
            s.releases.start(alice, r.id)
            r
        }
        return awaitRelease(r.id, "ready with checks") {
            it.status == ReleaseStatus.READY && it.prNumber != null && it.checksSha != null && it.checksDetail != null &&
                it.mergeState == ReleaseMergeState.CLEAN
        }
    }

    private fun get(id: UUID) = s.releaseStore.get(id)!!
    private fun tick(services: Services = s) = runBlocking { services.releaseMerger.tick() }
    private fun comments(n: Int) = gh.client("fake-alice").listComments("test-org", "demo-app", n).map { it.body ?: "" }
    private fun approve(id: UUID, despiteChecks: Boolean = false, by: dk.egernet.factory.db.UserRecord = alice) =
        runBlocking { s.releases.approve(by, id, despiteChecks) }
    private fun code(block: () -> Unit): ApiException = kotlin.test.assertFailsWith<ApiException> { block() }
    private fun requireOnMain(vararg checks: String, approvals: Int = 0) =
        gh.setRules("demo-app", "main", GhBranchRules(checks.toSet(), approvals))

    // ------------------------------------------------------------ approve while checks are pending

    @Test
    fun `approving with pending checks records the approval, and the next evaluation merges once they pass`() {
        gh.setCheckRun("demo-app", "release/w1", "build", "in_progress")
        val r = ready("w1", "Waits for CI")
        assertEquals(ReleaseChecksState.PENDING, r.checksState)
        val pr = r.prNumber!!
        val approved = approve(r.id)
        assertEquals(ReleaseStatus.READY, approved.status)
        assertEquals(0, gh.mergeCallsOf(pr), "no merge call while waiting")
        val dto = approved.toDto()
        assertEquals("alice", dto.approval?.by?.username)
        assertEquals(ReleaseGateState.WAITING, dto.gate?.state)
        assertFalse(dto.gate!!.byRules)
        assertEquals(listOf("approved"), dto.history.map { it.kind })
        assertEquals(1, comments(pr).count { it.contains("@alice approved release `w1`") && it.contains("when the checks on `${r.checksSha!!.take(7)}` have passed") })
        // Approving again keeps it: no second comment or entry.
        approve(r.id)
        assertEquals(1, comments(pr).count { it.contains("approved release `w1`") })
        assertEquals(1, get(r.id).events.size)
        assertEquals(FactoryService.approvedReply(get(r.id)), "Release \"w1\" is approved and waits for checks on pull request #$pr (Pending: build); Agern merges it when they pass.")
        tick()
        assertEquals(0, gh.mergeCallsOf(pr))
        gh.setCheckRun("demo-app", "release/w1", "build", "completed", "success")
        tick()
        val done = awaitRelease(r.id, "released") { it.status == ReleaseStatus.RELEASED }
        assertEquals(alice.id, done.releasedById)
        assertFalse(done.releasedAutomatically)
        assertNull(done.approvedAt)
        assertEquals(1, gh.mergeCallsOf(pr))
        assertTrue("merge-rebase demo-app #$pr" in gh.actions)
        assertEquals(listOf("tagged", "released", "approved"), get(r.id).events.map { it.kind }, "tagged after the merge (§6 \"Tag and GitHub release\")")
    }

    @Test
    fun `a failing check while approved merges nothing and withdraws the approval, with one comment`() {
        gh.setCheckRun("demo-app", "release/w2", "tests", "in_progress")
        val r = ready("w2", "Goes red")
        approve(r.id)
        gh.setCheckRun("demo-app", "release/w2", "tests", "completed", "failure", "https://ci.example/tests/1")
        tick()
        tick()
        val after = get(r.id)
        assertEquals(ReleaseStatus.READY, after.status)
        assertNull(after.approvedAt)
        assertEquals(0, gh.mergeCallsOf(r.prNumber!!))
        val sha7 = after.checksSha!!.take(7)
        assertEquals("Not released: tests (failure) on `$sha7` of pull request #${r.prNumber}. The approval by alice was withdrawn.", after.notice)
        val failed = comments(r.prNumber!!).filter { it.contains("not released:") }
        assertEquals(1, failed.size, failed.toString())
        assertTrue(failed.single().contains("[tests](https://ci.example/tests/1) (failure)"), failed.single())
        val dto = after.toDto()
        assertEquals(ReleaseGateState.BLOCKED, dto.gate?.state)
        assertEquals("https://ci.example/tests/1", dto.checks!!.items.single().url)
        assertEquals("checks_failed", dto.history.first().kind)
    }

    @Test
    fun `a new commit while approved withdraws the approval, also when the new head is green`() {
        gh.setStatus("demo-app", "release/w3", "ci", "pending")
        val r = ready("w3", "Moves on")
        approve(r.id)
        val oldSha = get(r.id).checksSha!!
        gh.addCommit("demo-app", "release/w3", "Another commit")
        gh.setStatus("demo-app", "release/w3", "ci", "success")
        tick()
        val after = get(r.id)
        assertEquals(ReleaseStatus.READY, after.status)
        assertNull(after.approvedAt)
        assertEquals(0, gh.mergeCallsOf(r.prNumber!!))
        val text = "The approval by alice was withdrawn: `release/w3` has a new commit (`${oldSha.take(7)}` → `${after.checksSha!!.take(7)}`). " +
            "Look at it, then approve again."
        assertEquals(text, after.notice)
        assertEquals(1, comments(r.prNumber!!).count { it == "**Agern:** @alice, the approval by alice was withdrawn: `release/w3` has a new commit (`${oldSha.take(7)}` → `${after.checksSha!!.take(7)}`). Look at it, then approve again." })
        assertEquals("approval_withdrawn", after.events.first().kind)
        tick()
        assertEquals(text, get(r.id).notice, "the notice stays")
        assertEquals(0, gh.mergeCallsOf(r.prNumber!!))
    }

    // ------------------------------------------------------------ GitHub's rules

    @Test
    fun `a required check that has not reported is pending, counted and listed, and merged once it reports success`() {
        requireOnMain("ci/required")
        gh.setStatus("demo-app", "release/w4", "ci/other", "success")
        val r = ready("w4", "Needs the required check")
        assertEquals(ReleaseChecksState.PENDING, r.checksState)
        val checks = r.toDto().checks!!
        assertEquals(1, checks.passed)
        assertEquals(2, checks.total)
        val item = checks.items.single()
        assertEquals("ci/required", item.name)
        assertTrue(item.required && item.expected)
        assertEquals("pending", item.state)
        assertEquals("Pending: ci/required (not reported yet)", r.checksDetail)
        val gate = r.toDto().gate!!
        assertEquals(ReleaseGateState.WAITING, gate.state)
        assertTrue(gate.byRules)
        // Not over the rules, not even on purpose.
        approve(r.id, despiteChecks = true)
        assertEquals(0, gh.mergeCallsOf(r.prNumber!!))
        assertNotNull(get(r.id).approvedAt)
        gh.setStatus("demo-app", "release/w4", "ci/required", "success")
        tick()
        assertEquals(ReleaseStatus.RELEASED, awaitRelease(r.id, "released") { it.status == ReleaseStatus.RELEASED }.status)
        assertEquals(1, gh.mergeCallsOf(r.prNumber!!))
    }

    @Test
    fun `a failed required check refuses the approval by rules, also despite checks`() {
        requireOnMain("ci/required")
        gh.setStatus("demo-app", "release/w5", "ci/required", "failure")
        val r = ready("w5", "Red and required")
        val gate = r.toDto().gate!!
        assertEquals(ReleaseGateState.BLOCKED, gate.state)
        assertTrue(gate.byRules)
        for (despite in listOf(false, true)) {
            val e = code { approve(r.id, despiteChecks = despite) }
            assertEquals("release_rules_blocking", e.code)
            assertEquals("Required checks failed: ci/required. GitHub's rules on `main` do not let Agern merge this. Nothing was merged.", e.message)
        }
        assertEquals(0, gh.mergeCallsOf(r.prNumber!!))
        assertNull(get(r.id).approvedAt)
    }

    @Test
    fun `failed checks no rule requires refuse a plain approval, and despiteChecks releases anyway`() {
        gh.setCheckRun("demo-app", "release/w6", "lint", "completed", "failure")
        val r = ready("w6", "Red but wanted")
        val e = code { approve(r.id) }
        assertEquals("release_checks_blocking", e.code)
        assertEquals(
            "Checks have not passed on pull request #${r.prNumber} (Failed: lint). Nothing was merged. Approve on the release page to release " +
                "anyway, or fix the checks.",
            e.message,
        )
        assertEquals(0, gh.mergeCallsOf(r.prNumber!!))
        assertEquals(ReleaseStatus.RELEASED, approve(r.id, despiteChecks = true).status)
    }

    @Test
    fun `pending checks no rule requires are released at once with despiteChecks`() {
        gh.setCheckRun("demo-app", "release/w7", "slow", "queued")
        val r = ready("w7", "Not waiting")
        assertEquals(ReleaseStatus.RELEASED, approve(r.id, despiteChecks = true).status)
        assertEquals(1, gh.mergeCallsOf(r.prNumber!!))
    }

    @Test
    fun `a required review blocks by rules until the pull request is approved on GitHub`() {
        requireOnMain(approvals = 1)
        val r = ready("w8", "Needs a review")
        val gate = r.toDto().gate!!
        assertEquals(ReleaseGateState.BLOCKED, gate.state)
        assertTrue(gate.byRules)
        assertEquals("Pull request #${r.prNumber} needs 1 approving review and has 0. (required by the repository's rules on `main`)", gate.reason)
        assertEquals("release_rules_blocking", code { approve(r.id) }.code)
        gh.approvals[r.prNumber!!] = mutableSetOf("carol")
        runBlocking { s.releases.check(alice, r.id) }
        assertEquals(ReleaseGateState.CLEAR, get(r.id).toDto().gate?.state)
        assertEquals(ReleaseStatus.RELEASED, approve(r.id).status)
    }

    @Test
    fun `rules Agern cannot read - the 405 is explained once, the approval waits and is retried after the interval`() {
        requireOnMain("ci/required")
        gh.rulesHidden = true
        s.releaseMerger.mergeRetryMillis = 60_000
        val r = ready("w9", "Hidden rules")
        assertEquals(ReleaseChecksState.NONE, r.checksState, "Agern does not see the rule")
        val pr = r.prNumber!!
        val approved = approve(r.id)
        assertEquals(ReleaseStatus.READY, approved.status)
        assertNotNull(approved.approvedAt, "the approving call records the approval")
        assertEquals(1, gh.mergeCallsOf(pr))
        val text = "GitHub's rules on `main` require 1 status checks; 1 have not succeeded yet (1 have not reported). Agern will merge when they pass."
        assertEquals(text, approved.notice)
        assertFalse(approved.notice!!.contains("\\n") || approved.notice!!.contains("\n"))
        val dto = approved.toDto()
        assertEquals(ReleaseGateState.WAITING, dto.gate?.state)
        assertTrue(dto.gate!!.byRules)
        assertEquals(listOf("approved", "merge_refused"), dto.history.map { it.kind })
        // Not tried again before the interval.
        tick()
        tick()
        assertEquals(1, gh.mergeCallsOf(pr))
        clock.advance(java.time.Duration.ofSeconds(61))
        tick()
        assertEquals(2, gh.mergeCallsOf(pr))
        val twice = get(r.id)
        assertEquals(text, twice.notice, "the notice holds the text once")
        assertEquals(2, twice.events.count { it.kind == "merge_refused" })
        assertNotNull(twice.approvedAt)
        gh.setStatus("demo-app", "release/w9", "ci/required", "success")
        tick()
        assertEquals(2, gh.mergeCallsOf(pr), "still within the interval")
        clock.advance(java.time.Duration.ofSeconds(61))
        tick()
        val done = awaitRelease(r.id, "released") { it.status == ReleaseStatus.RELEASED }
        assertEquals(alice.id, done.releasedById)
        assertEquals(3, gh.mergeCallsOf(pr))
    }

    // ------------------------------------------------------------ withdrawing

    @Test
    fun `the owner or an admin withdraws an approval, others may not, and none pending is refused`() {
        gh.setStatus("demo-app", "release/wd", "ci", "pending")
        val r = ready("wd", "Withdraw me")
        assertEquals("release_not_approved", code { runBlocking { s.releases.withdrawApproval(alice, r.id) } }.code)
        approve(r.id)
        assertEquals(403, code { runBlocking { s.releases.withdrawApproval(bob, r.id) } }.status.value)
        val w = runBlocking { s.releases.withdrawApproval(alice, r.id) }
        assertNull(w.approvedAt)
        assertEquals("Approval withdrawn by alice.", w.events.first().text)
        assertEquals("alice", w.events.first().actor)
        assertEquals(1, comments(r.prNumber!!).count { it.contains("withdrew the approval of release `wd`") })
        approve(r.id)
        val byAdmin = runBlocking { s.releases.withdrawApproval(admin, r.id) }
        assertNull(byAdmin.approvedAt)
        assertEquals("Approval withdrawn by root.", byAdmin.events.first().text)
        gh.setStatus("demo-app", "release/wd", "ci", "success")
        tick()
        assertEquals(ReleaseStatus.READY, get(r.id).status, "withdrawn: nothing merges it")
    }

    @Test
    fun `a pending approval survives a restart and merges afterwards`() {
        gh.setStatus("demo-app", "release/wr", "ci", "pending")
        val r = ready("wr", "Across a restart")
        approve(r.id)
        s.stop()
        gh.setStatus("demo-app", "release/wr", "ci", "success")
        val s2 = Services(world.cfg, s.db, gh, world.git, world.launcher, clock = clock)
        extraServices += s2
        s2.releaseMerger.mergeablePollMillis = 20
        s2.releaseMerger.checksSettleSeconds = 0
        s2.orchestrator.checksSettleSeconds = 0
        s2.start()
        val done = awaitRelease(r.id, "released after the restart", s2) { it.status == ReleaseStatus.RELEASED }
        assertEquals(alice.id, done.releasedById)
        assertEquals(1, gh.mergeCallsOf(r.prNumber!!))
    }

    @Test
    fun `the approve tool has no way to override the checks`() = runBlocking {
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val token = s.mcpRegistry.issue(McpGrant(chat.id, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS))
        val tools = AppJson.parseToJsonElement(s.mcp.handle(token, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").second!!)
            .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
        val tool = tools.single { it["name"]!!.jsonPrimitive.content == "factory_approve_release" }
        assertEquals(setOf("release"), tool["inputSchema"]!!.jsonObject["properties"]!!.jsonObject.keys)
        assertTrue(tool["description"]!!.jsonPrimitive.content.contains("Agern merges once they pass"))
    }
}
