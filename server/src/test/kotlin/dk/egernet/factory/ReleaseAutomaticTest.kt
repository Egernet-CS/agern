package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.github.CheckItem
import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.github.GhCheckRun
import dk.egernet.factory.github.GhCombinedStatus
import dk.egernet.factory.github.GhCommitStatus
import dk.egernet.factory.github.GhWorkflowRun
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.pipeline.ReleaseModePolicy
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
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
 * Release mode: manual or automatic release, and the checks on the release pull request
 * (docs/ARCHITECTURE.md §6 "Releasing", "Release mode", "Checks").
 */
class ReleaseAutomaticTest {
    private val clock = MutableClock(java.time.Instant.now())
    private val world = TestWorld(twoFactor = false, clock = clock)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")
    private val extraServices = CopyOnWriteArrayList<Services>()

    @AfterTest fun tearDown() {
        gates.keys.forEach { gates[it] = true }
        extraServices.forEach { it.stop() }
        // The extra services share the world's pool: wait until none of their coroutines uses it before it is closed.
        runBlocking {
            for (svc in extraServices) withTimeoutOrNull(10_000) { svc.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        }
        world.close()
    }

    // ------------------------------------------------------------ scripted agents, per issue title

    private val behaviour = ConcurrentHashMap<String, String>()
    private val gates = ConcurrentHashMap<String, Boolean>()

    init {
        s.releaseMerger.mergeablePollMillis = 20
        // Most tests are about other rules: "no checks" is green at once. The settle tests set it themselves.
        s.releaseMerger.checksSettleSeconds = 0
        world.launcher.stage = { p ->
            val title = Regex("Issue #\\d+: (.+)").find(p.spec.prompt ?: "")?.groupValues?.get(1)?.trim() ?: ""
            val b = behaviour[title] ?: "ok"
            when (p.spec.kind) {
                "spec-writer" -> { p.init(); p.result("## Spec\nDo the thing."); p.exit(0) }
                "builder" -> { p.init(); p.result("Built it."); p.exit(0) }
                "approver" -> {
                    p.init()
                    if (b == "gate") while (!p.killed && gates[title] != true) Thread.sleep(10)
                    val v = if (b == "escalate") "ESCALATE" else "APPROVE"
                    p.result(null, buildJsonObject { put("verdict", v); put("summary", "approver says $v") }); p.exit(0)
                }
                else -> {
                    p.init()
                    p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "fine"); put("findings", buildJsonArray { }) })
                    p.exit(0)
                }
            }
        }
    }

    private fun issue(title: String, b: String = "ok"): Int {
        behaviour[title] = b
        return gh.addIssue("demo-app", title, "body").number
    }

    private fun release(name: String, issues: List<Int>, mode: String? = null, by: UserRecord = alice): ReleaseRecord = runBlocking {
        val r = s.releases.create(by, "demo-app", name, "", mode)
        if (issues.isNotEmpty()) s.releases.assign(by, "demo-app", issues, r.id)
        s.releaseStore.get(r.id)!!
    }

    private fun start(id: UUID) = runBlocking { s.releases.start(alice, id) }

    private fun awaitRelease(id: UUID, what: String, services: Services = s, cond: (ReleaseRecord) -> Boolean): ReleaseRecord =
        runBlocking {
            withTimeoutOrNull(15_000) {
                while (true) {
                    val r = services.releaseStore.get(id)!!
                    if (cond(r)) return@withTimeoutOrNull r
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") null
            } ?: error("not reached: $what (${services.releaseStore.get(id)})")
        }

    /**
     * Ready, with the pull request open and its checks read, as the evaluation that read them left it: that
     * evaluation stores the checks first and the merge method, merge state and the automatic decision after them, all
     * under the release's mutex, so the record is read again once it holds that mutex.
     */
    private fun awaitChecked(id: UUID, state: String, services: Services = s): ReleaseRecord {
        awaitRelease(id, "ready with checks $state", services) {
            // checksSha is stored before the checks are read, and `unknown` is also the state before the first read:
            // the detail is written with the result, so it marks a finished read.
            it.status == ReleaseStatus.READY && it.prNumber != null && it.checksSha != null && it.checksDetail != null &&
                it.checksState == state
        }
        return runBlocking { services.releaseLocks.of(id).withLock { services.releaseStore.get(id)!! } }
    }

    private fun awaitReleased(id: UUID, services: Services = s) =
        awaitRelease(id, "released", services) { it.status == ReleaseStatus.RELEASED && !it.cleanupPending }

    /** Waits until [cond] holds (side effects that follow a state change, e.g. comments). */
    private fun eventually(what: String, cond: () -> Boolean) = runBlocking {
        withTimeoutOrNull(10_000) { while (!cond()) delay(20) } ?: error("not reached: $what")
    }

    /** One periodic re-evaluation; it takes each release's mutex, so an evaluation still running finishes first. */
    private fun tick(services: Services = s) = runBlocking { services.releaseMerger.tick() }
    private fun merges() = gh.actions.count { it.startsWith("merge-") }
    private fun comments(n: Int) = gh.client("fake-alice").listComments("test-org", "demo-app", n).map { it.body ?: "" }
    private fun issueState(n: Int) = gh.client("fake-alice").getIssue("test-org", "demo-app", n)!!.state
    private fun code(block: () -> Unit): String = kotlin.test.assertFailsWith<ApiException> { block() }.code

    // ------------------------------------------------------------ the two modes

    @Test
    fun `a manual release is never merged without approval, even when everything is green`() {
        val n = issue("Manual one")
        gh.setCheckRun("demo-app", "release/m", "build", "completed", "success")
        val r0 = release("m", listOf(n))
        assertEquals(ReleaseMode.MANUAL, r0.mode)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.PASSED)
        assertEquals("1 check passed", r.checksDetail)
        assertEquals(ReleaseMergeState.CLEAN, r.mergeState)
        assertTrue(gh.pullBodies[r.prNumber!!]!!.contains("Release mode: **manual**. Approved and merged from Agern by the release owner"))
        eventually("ready comment") { comments(r.prNumber!!).any { it.contains("is ready to release") } }
        assertTrue(comments(r.prNumber!!).single { it.contains("is ready to release") }.contains("can approve it on"))
        repeat(3) { tick() }
        runBlocking { s.releases.check(alice, r.id) }
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(0, merges())
        assertEquals("open", issueState(n))
        val done = runBlocking { s.releases.approve(alice, r.id) }
        assertEquals(ReleaseStatus.RELEASED, done.status)
        assertFalse(done.releasedAutomatically)
        assertEquals(alice.id, done.releasedById)
    }

    @Test
    fun `an automatic release is merged once ready, complete, clean and green, exactly as an approval by its owner`() {
        val nums = listOf(issue("Auto one"), issue("Auto two"))
        val r0 = release("a", nums, mode = ReleaseMode.AUTOMATIC)
        assertEquals(ReleaseMode.AUTOMATIC, r0.mode)
        start(r0.id)
        val done = awaitReleased(r0.id)
        val pr = done.prNumber!!
        // The same merge as an approval: rebase, one commit per issue, as the owner.
        assertEquals(1, gh.actions.count { it == "merge-rebase demo-app #$pr" })
        assertEquals(listOf("Initial commit", "Auto one (#${nums[0]})", "Auto two (#${nums[1]})"), gh.commitsOf("demo-app", "main"))
        assertEquals(alice.id, done.releasedById)
        assertTrue(done.releasedAutomatically)
        assertEquals(ReleaseMergeMethod.REBASE, done.mergeMethod)
        assertEquals(ReleaseChecksState.NONE, done.checksState, "a repository without checks counts as green")
        val dto = done.toDto()
        assertEquals("alice", dto.releasedBy?.username)
        assertTrue(dto.releasedAutomatically)
        assertEquals("automatic", dto.mode)
        // The same clean-up: issues closed with a comment that says it was automatic, branch deleted.
        for (n in nums) {
            assertEquals("closed", issueState(n))
            val c = comments(n).last()
            assertTrue(c.startsWith("**Agern: released** in release `a`") && c.contains("Released automatically by Agern for @alice"), c)
        }
        assertTrue("delete-branch demo-app release/a" in gh.actions)
        assertTrue(gh.pullBodies[pr]!!.contains("Release mode: **automatic**. Agern merges this pull request for the release owner"))
        eventually("ready comment") { comments(pr).any { it.contains("is ready to release") } }
        assertTrue(comments(pr).single { it.contains("is ready to release") }.contains("It is set to release automatically"))
        // Nothing more happens afterwards.
        tick()
        assertEquals(1, merges())
    }

    @Test
    fun `pending checks wait, and the periodic re-evaluation merges once they have passed`() {
        gh.setCheckRun("demo-app", "release/p", "build", "in_progress")
        gh.setStatus("demo-app", "release/p", "ci/lint", "success")
        val r0 = release("p", listOf(issue("Waits for CI")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.PENDING)
        assertEquals("Pending: build", r.checksDetail)
        assertNotNull(r.checksSha)
        tick()
        tick()
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(0, merges())
        assertNull(s.releaseStore.get(r.id)!!.notice, "waiting is not a problem")

        // The ticker (shortened) notices when the checks finish: there is no webhook.
        s.releaseMerger.periodicMillis = 50
        val ticker = s.releaseMerger.startTicker()
        try {
            gh.setCheckRun("demo-app", "release/p", "build", "completed", "success")
            val done = awaitReleased(r.id)
            assertTrue(done.releasedAutomatically)
            assertEquals(ReleaseChecksState.PASSED, done.checksState)
            assertEquals("2 checks passed", done.checksDetail)
        } finally {
            ticker.cancel()
        }
        assertEquals(1, merges())
    }

    @Test
    fun `failed checks leave an automatic release ready with a notice and one comment, until they pass`() {
        gh.setStatus("demo-app", "release/f", "ci/build", "failure")
        val r0 = release("f", listOf(issue("Breaks CI")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.FAILED)
        val pr = r.prNumber!!
        val failureComments = { comments(pr).count { it.startsWith("**Agern:** checks failed on this release pull request (Failed: ci/build).") } }
        eventually("failure comment") { failureComments() == 1 }
        val withNotice = awaitRelease(r.id, "notice") { it.notice != null }
        assertTrue(withNotice.notice!!.startsWith("Checks failed on pull request #$pr (Failed: ci/build)"), withNotice.notice)
        repeat(3) { tick() }
        runBlocking { s.releases.check(alice, r.id) }
        assertEquals(1, failureComments(), "one comment per head commit")
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(0, merges())

        // Re-run and green: released automatically on the next re-evaluation.
        gh.setStatus("demo-app", "release/f", "ci/build", "success")
        tick()
        val done = awaitReleased(r.id)
        assertTrue(done.releasedAutomatically)
        assertNull(done.notice)
        assertEquals(1, merges())
    }

    @Test
    fun `a manual release shows its checks and can be released over a failed check on purpose`() {
        gh.setCheckRun("demo-app", "release/mf", "tests", "completed", "failure")
        gh.setCheckRun("demo-app", "release/mf", "lint", "completed", "skipped")
        val r0 = release("mf", listOf(issue("Red but wanted")))
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.FAILED)
        assertEquals("Failed: tests", r.checksDetail)
        assertEquals(
            ReleaseChecksDto("failed", "Failed: tests", r.checksSha, passed = 1, total = 2, items = listOf(RunCheckItemDto("tests", "failed", "failure"))),
            r.toDto().checks,
        )
        tick()
        assertNull(s.releaseStore.get(r.id)!!.notice, "manual: shown on the page, no notice")
        assertEquals(0, comments(r.prNumber!!).count { it.contains("checks failed") }, "manual: no comment")
        // A plain approval is refused; releasing over checks no rule requires is an explicit choice (issue #145).
        assertEquals("release_checks_blocking", code { runBlocking { s.releases.approve(alice, r.id) } })
        val done = runBlocking { s.releases.approve(alice, r.id, despiteChecks = true) }
        assertEquals(ReleaseStatus.RELEASED, done.status)
        assertFalse(done.releasedAutomatically)
    }

    @Test
    fun `checks that cannot be read hold an automatic release with a notice`() {
        // Only the release pull request's checks: the issue's own run must merge first (its gate reads them too).
        gh.checksFailureBranchPrefix = "release/"
        gh.checksFailure = 403
        val r0 = release("u", listOf(issue("Unreadable")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.UNKNOWN)
        assertTrue(r.checksDetail!!.startsWith("Could not read the checks: "), r.checksDetail)
        val noticed = awaitRelease(r.id, "notice") { it.notice != null }
        assertTrue(noticed.notice!!.contains("It is not released automatically until they can be read"), noticed.notice)
        tick()
        assertEquals(0, merges())
        gh.checksFailure = null
        tick()
        assertTrue(awaitReleased(r.id).releasedAutomatically)
    }

    // ------------------------------------------------------------ blockers are never overridden

    @Test
    fun `held issues block an automatic release until they are resolved, then it releases by itself`() {
        val ok = issue("Solid")
        val doubtful = issue("Doubtful", "escalate")
        val r0 = release("h", listOf(ok, doubtful), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitRelease(r0.id, "ready, incomplete") { it.status == ReleaseStatus.READY && it.held.isNotEmpty() }
        repeat(2) { tick() }
        assertNull(s.releaseStore.get(r.id)!!.prNumber)
        assertEquals(0, merges())
        // The owner approves the held run: it merges into the release branch, and the release goes out by itself.
        runBlocking { s.orchestrator.approve(alice, r.issues.single { it.number == doubtful }.runId!!) }
        val done = awaitReleased(r.id)
        assertTrue(done.releasedAutomatically)
        assertEquals("closed", issueState(doubtful))
        assertEquals(1, merges())
    }

    @Test
    fun `a conflict blocks an automatic release until it is resolved`() {
        val n = issue("Clash", "gate")
        val r0 = release("c", listOf(n), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        gh.conflicting += "demo-app:release/c"
        gates["Clash"] = true
        val r = awaitRelease(r0.id, "conflict") { it.status == ReleaseStatus.READY && it.mergeState == ReleaseMergeState.CONFLICT }
        eventually("conflict comment") { comments(r.prNumber!!).any { it.contains("no longer merges cleanly") } }
        repeat(2) { tick() }
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(0, merges())
        gh.conflicting -= "demo-app:release/c"
        tick()
        assertTrue(awaitReleased(r.id).releasedAutomatically)
    }

    @Test
    fun `a repository that only allows squash merges blocks an automatic release`() {
        gh.allowRebaseMerge = false
        gh.allowMergeCommit = false
        val r0 = release("sq", listOf(issue("Squash only")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.NONE)
        assertEquals(ReleaseMergeMethod.UNAVAILABLE, r.mergeMethod)
        repeat(2) { tick() }
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(0, merges())
        // Merge commits allowed: the documented second choice, as for an approval.
        gh.allowMergeCommit = true
        tick()
        awaitReleased(r.id)
        assertEquals(1, gh.actions.count { it == "merge-merge demo-app #${r.prNumber}" })
    }

    @Test
    fun `an automatic release GitHub cannot rebase is merged with a merge commit`() {
        gh.notRebaseable += "demo-app:release/anr"
        val r0 = release("anr", listOf(issue("Auto not rebaseable")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val done = awaitReleased(r0.id)
        assertTrue(done.releasedAutomatically)
        assertEquals(ReleaseMergeMethod.MERGE, done.mergeMethod)
        assertEquals(listOf("merge-merge demo-app #${done.prNumber}"), gh.actions.filter { it.startsWith("merge-") })
    }

    // ------------------------------------------------------------ manual releases in the periodic re-evaluation

    @Test
    fun `a manual ready release merged on GitHub is finished by the periodic round, which never merges it`() {
        val n = issue("Merged outside")
        val r0 = release("mo", listOf(n))
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.NONE)
        assertEquals(ReleaseMode.MANUAL, r.mode)
        // Clean and green: the periodic round reconciles it with one read of the pull request and merges nothing.
        val reads = gh.pullReads.get()
        val checkReads = gh.checkReads.get()
        repeat(3) { tick() }
        assertEquals(reads + 3, gh.pullReads.get(), "one pull request read per round")
        assertEquals(checkReads, gh.checkReads.get(), "no checks read while the head is unchanged")
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(0, merges())

        // A transient GitHub error neither replaces the notice nor comments.
        s.releaseStore.setNotice(r.id, "A useful notice")
        val before = comments(r.prNumber!!).size
        gh.getPullFailures = 1
        tick()
        assertEquals("A useful notice", s.releaseStore.get(r.id)!!.notice)
        assertEquals(before, comments(r.prNumber!!).size)
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)

        // A person merges it on GitHub: the next round finishes it exactly as a check would.
        gh.mergeOnGitHub(r.prNumber!!)
        tick()
        val done = awaitReleased(r.id)
        assertNull(done.releasedById, "merged outside Agern")
        assertFalse(done.releasedAutomatically)
        assertNotNull(done.mergeSha)
        assertEquals(0, merges(), "Agern merged nothing")
        assertEquals("closed", issueState(n))
        eventually("released comment") { comments(n).any { it.contains("It was merged on GitHub.") } }
        assertTrue("delete-branch demo-app release/mo" in gh.actions)
    }

    @Test
    fun `the periodic round notices a manual release's pull request closed or turned conflicting on GitHub`() {
        val r0 = release("mc", listOf(issue("Closed outside")))
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.NONE)
        // The release branch stops merging cleanly: the round records the conflict and comments once.
        gh.conflicting += "demo-app:release/mc"
        repeat(2) { tick() }
        assertEquals(ReleaseMergeState.CONFLICT, s.releaseStore.get(r.id)!!.mergeState)
        assertEquals(1, comments(r.prNumber!!).count { it.contains("no longer merges cleanly") })
        gh.conflicting.clear()
        tick()
        assertEquals(ReleaseMergeState.CLEAN, s.releaseStore.get(r.id)!!.mergeState)

        // Closed on GitHub without merging: forgotten, with a notice; nothing reopens or merges it by itself.
        gh.closePull(r.prNumber!!)
        tick()
        val closed = s.releaseStore.get(r.id)!!
        assertEquals(ReleaseStatus.READY, closed.status)
        assertNull(closed.prNumber)
        assertTrue(closed.notice!!.contains("was closed on GitHub without being merged"), closed.notice)
        val pullsBefore = gh.actions.count { it.startsWith("pr demo-app release/mc") }
        tick()
        assertEquals(pullsBefore, gh.actions.count { it.startsWith("pr demo-app release/mc") })
        assertEquals(0, merges())
        // "Check again" opens a new one.
        val again = runBlocking { s.releases.check(alice, r.id) }
        assertNotNull(again.prNumber)
        assertTrue(again.prNumber != r.prNumber)
    }

    @Test
    fun `an owner without a GitHub token blocks an automatic release`() {
        gh.setStatus("demo-app", "release/t", "ci", "pending")
        val r0 = release("t", listOf(issue("Tokenless")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        awaitChecked(r0.id, ReleaseChecksState.PENDING)
        tick() // the evaluation that saw the pending checks has finished
        val token = s.users.byId(alice.id)!!.githubTokenEnc
        s.users.setGithub(alice.id, null, null)
        gh.setStatus("demo-app", "release/t", "ci", "success")
        tick()
        val blocked = s.releaseStore.get(r0.id)!!
        assertEquals(ReleaseStatus.READY, blocked.status)
        assertTrue(blocked.notice!!.contains("no GitHub token"), blocked.notice)
        assertEquals(0, merges())
        s.users.setGithub(alice.id, "alice", token)
        tick()
        assertTrue(awaitReleased(r0.id).releasedAutomatically)
    }

    @Test
    fun `a merge GitHub refuses is not retried automatically for the same commit, but check again retries it`() {
        gh.setStatus("demo-app", "release/rf", "ci", "pending")
        val r0 = release("rf", listOf(issue("Refused")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.PENDING)
        tick()
        gh.failMerge = true
        gh.setStatus("demo-app", "release/rf", "ci", "success")
        tick()
        val refused = s.releaseStore.get(r.id)!!
        assertEquals(ReleaseStatus.READY, refused.status)
        assertEquals("Merging pull request #${r.prNumber} failed: Pull Request is not mergeable", refused.notice)
        val refusedComments = { comments(r.prNumber!!).count { it.startsWith("**Agern:** merging release `rf` automatically failed") } }
        assertEquals(1, refusedComments())
        gh.failMerge = false
        repeat(2) { tick() }
        val waiting = s.releaseStore.get(r.id)!!
        assertEquals(ReleaseStatus.READY, waiting.status, "not tried again for the same commit")
        assertTrue(waiting.notice!!.startsWith("GitHub refused the automatic merge"), waiting.notice)
        assertEquals(1, refusedComments())
        val done = runBlocking { s.releases.check(alice, r.id) }
        assertEquals(ReleaseStatus.RELEASED, done.status)
        assertTrue(done.releasedAutomatically)
    }

    // ------------------------------------------------------------ the settle period for "no checks"

    @Test
    fun `no checks right after the pull request opens is not green until the settle period has passed`() {
        s.releaseMerger.checksSettleSeconds = 120
        val r0 = release("settle", listOf(issue("No CI yet")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.AWAITING)
        assertTrue(r.checksDetail!!.startsWith("No checks yet; waiting for them to appear until "), r.checksDetail)
        assertEquals("awaiting", r.toDto().checks!!.state)
        clock.advance(java.time.Duration.ofSeconds(119))
        repeat(2) { tick() }
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r.id)!!.status)
        assertEquals(ReleaseChecksState.AWAITING, s.releaseStore.get(r.id)!!.checksState)
        assertEquals(0, merges())
        assertNull(s.releaseStore.get(r.id)!!.notice, "waiting is not a problem")
        // Still no checks once the period is over: none, green, merged by the periodic re-evaluation.
        clock.advance(java.time.Duration.ofSeconds(2))
        tick()
        val done = awaitReleased(r.id)
        assertTrue(done.releasedAutomatically)
        assertEquals(ReleaseChecksState.NONE, done.checksState)
    }

    @Test
    fun `the settle period is configured in seconds`() {
        val base = mapOf("FACTORY_MASTER_KEY" to java.util.Base64.getEncoder().encodeToString(ByteArray(32)), "FACTORY_GITHUB_ORG" to "o")
        assertEquals(120L, Config.fromEnv(base).releaseChecksSettleSeconds)
        assertEquals(0L, Config.fromEnv(base + ("FACTORY_RELEASE_CHECKS_SETTLE_SECONDS" to "0")).releaseChecksSettleSeconds)
        kotlin.test.assertFailsWith<IllegalArgumentException> { Config.fromEnv(base + ("FACTORY_RELEASE_CHECKS_SETTLE_SECONDS" to "-1")) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { Config.fromEnv(base + ("FACTORY_RELEASE_CHECKS_SETTLE_SECONDS" to "soon")) }
    }

    @Test
    fun `checks that appear during the settle period are waited for and merged on green`() {
        s.releaseMerger.checksSettleSeconds = 120
        val r0 = release("appear", listOf(issue("CI starts late")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        awaitChecked(r0.id, ReleaseChecksState.AWAITING)
        clock.advance(java.time.Duration.ofSeconds(10))
        gh.setCheckRun("demo-app", "release/appear", "build", "queued")
        tick()
        assertEquals(ReleaseChecksState.PENDING, s.releaseStore.get(r0.id)!!.checksState)
        // Long after the period: pending still waits (only "no checks at all" settles).
        clock.advance(java.time.Duration.ofMinutes(10))
        tick()
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r0.id)!!.status)
        assertEquals(0, merges())
        gh.setCheckRun("demo-app", "release/appear", "build", "completed", "success")
        tick()
        assertTrue(awaitReleased(r0.id).releasedAutomatically)
    }

    @Test
    fun `the settle period is measured from when the head was first seen, across a restart`() {
        s.releaseMerger.checksSettleSeconds = 120
        val r0 = release("settle-rs", listOf(issue("Restarted while waiting")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val first = awaitChecked(r0.id, ReleaseChecksState.AWAITING)
        tick()
        clock.advance(java.time.Duration.ofSeconds(100))
        s.stop()
        val s2 = Services(world.cfg, s.db, gh, world.git, world.launcher, clock = clock)
        extraServices += s2
        s2.releaseMerger.mergeablePollMillis = 20
        s2.releaseMerger.checksSettleSeconds = 120
        s2.start()
        // The recovery re-evaluates: 100 s after the head was first seen, still waiting.
        awaitRelease(r0.id, "re-evaluated after the restart", s2) { it.checksState == ReleaseChecksState.AWAITING }
        tick(s2)
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r0.id)!!.status)
        assertEquals(first.checksSha, s.releaseStore.get(r0.id)!!.checksSha)
        // 130 s after it was first seen (not 30 s after the restart): settled and merged.
        clock.advance(java.time.Duration.ofSeconds(30))
        tick(s2)
        assertTrue(awaitReleased(r0.id, s2).releasedAutomatically)
        assertEquals(1, merges())
    }

    @Test
    fun `a manual release shows that its checks have not appeared yet`() {
        s.releaseMerger.checksSettleSeconds = 120
        val r0 = release("settle-m", listOf(issue("Manual, no CI yet")))
        start(r0.id)
        awaitChecked(r0.id, ReleaseChecksState.AWAITING)
        assertTrue(r0.id in s.releaseStore.periodicIds(), "polled so the page shows when the period ends")
        clock.advance(java.time.Duration.ofSeconds(121))
        tick()
        assertEquals(ReleaseChecksState.NONE, s.releaseStore.get(r0.id)!!.checksState)
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(r0.id)!!.status, "manual: never merged by itself")
        assertEquals(ReleaseStatus.RELEASED, runBlocking { s.releases.approve(alice, r0.id) }.status)
    }

    // ------------------------------------------------------------ restart and concurrency

    @Test
    fun `after a restart an automatic release that became green is merged`() {
        gh.setStatus("demo-app", "release/rs", "ci", "pending")
        val r0 = release("rs", listOf(issue("Across a restart")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        awaitChecked(r0.id, ReleaseChecksState.PENDING)
        tick()
        s.stop()
        gh.setStatus("demo-app", "release/rs", "ci", "success")
        val s2 = Services(world.cfg, s.db, gh, world.git, world.launcher, clock = clock)
        extraServices += s2
        s2.releaseMerger.mergeablePollMillis = 20
        s2.start()
        val done = awaitReleased(r0.id, s2)
        assertTrue(done.releasedAutomatically)
        assertEquals(alice.id, done.releasedById)
        assertEquals(1, merges())
    }

    @Test
    fun `an automatic release is merged exactly once when re-evaluations, a check and an approval race`() {
        gh.setStatus("demo-app", "release/race", "ci", "pending")
        val n = issue("Raced")
        val r0 = release("race", listOf(n), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        awaitChecked(r0.id, ReleaseChecksState.PENDING)
        tick()
        gh.setStatus("demo-app", "release/race", "ci", "success")
        val outcomes = runBlocking {
            val jobs = (1..3).map { async(Dispatchers.Default) { runCatching { s.releaseMerger.tick() } } } +
                async(Dispatchers.Default) { runCatching { s.releaseMerger.evaluate(r0.id) } } +
                async(Dispatchers.Default) { runCatching { s.releases.check(alice, r0.id) } } +
                async(Dispatchers.Default) { runCatching { s.releases.approve(alice, r0.id) } }
            jobs.awaitAll()
        }
        for (o in outcomes) {
            o.exceptionOrNull()?.let { assertEquals("release_not_ready", (it as ApiException).code, it.toString()) }
        }
        awaitReleased(r0.id)
        assertEquals(1, merges(), gh.actions.toString())
        assertEquals(1, gh.actions.count { it == "close demo-app#$n" })
        assertEquals(1, comments(n).count { it.startsWith("**Agern: released**") })
    }

    // ------------------------------------------------------------ the setting

    @Test
    fun `the mode is chosen at creation and changed over HTTP by the people the rules allow`() = testApplication {
        application { agernModule(s) }
        world.user("bob")
        world.user("root", admin = true)
        val a = login("alice", "pw-a")
        val bob = login("bob", "pw-b")
        val root = login("root", "pw-r")

        val created = a.postJson("/api/projects/demo-app/releases", """{"name":"h1","mode":"automatic"}""")
        assertEquals(201, created.status.value, created.bodyAsText())
        assertEquals("automatic", json(created.bodyAsText()).jsonObject.str("mode"))
        assertEquals("manual", json(a.postJson("/api/projects/demo-app/releases", """{"name":"h2"}""").bodyAsText()).jsonObject.str("mode"))
        assertEquals(400, a.postJson("/api/projects/demo-app/releases", """{"name":"h3","mode":"sometimes"}""").status.value)
        val id = json(created.bodyAsText()).jsonObject.str("id")
        // Planned: anyone who can see the project, in both directions.
        assertEquals("manual", json(bob.putJson("/api/releases/$id/mode", """{"mode":"manual"}""").bodyAsText()).jsonObject.str("mode"))
        assertEquals("automatic", json(bob.putJson("/api/releases/$id/mode", """{"mode":"automatic"}""").bodyAsText()).jsonObject.str("mode"))
        assertEquals(400, bob.putJson("/api/releases/$id/mode", """{"mode":"later"}""").status.value)
        assertEquals(400, bob.putJson("/api/releases/$id/mode", """{}""").status.value)

        // Started (building, then ready with pending checks): automatic is the owner's alone; manual also an admin's.
        gh.setStatus("demo-app", "release/h1", "ci", "pending")
        assertEquals(200, a.postJson("/api/projects/demo-app/releases/assign", """{"issueNumbers":[${issue("Over HTTP")}],"releaseId":"$id"}""").status.value)
        assertEquals(200, a.postJson("/api/releases/$id/start").status.value)
        awaitChecked(UUID.fromString(id), ReleaseChecksState.PENDING)
        assertEquals(403, bob.putJson("/api/releases/$id/mode", """{"mode":"manual"}""").status.value)
        assertEquals("manual", json(root.putJson("/api/releases/$id/mode", """{"mode":"manual"}""").bodyAsText()).jsonObject.str("mode"))
        val adminAuto = root.putJson("/api/releases/$id/mode", """{"mode":"automatic"}""")
        assertEquals(403, adminAuto.status.value)
        assertTrue(adminAuto.bodyAsText().contains("Only alice, who started this release, can do this"), adminAuto.bodyAsText())
        assertEquals(403, bob.putJson("/api/releases/$id/mode", """{"mode":"automatic"}""").status.value)
        val pr = s.releaseStore.get(UUID.fromString(id))!!.prNumber!!
        awaitRelease(UUID.fromString(id), "body says manual") { gh.pullBodies[pr]!!.contains("Release mode: **manual**") }

        // Manual and green: waits. The owner switches to automatic: released.
        gh.setStatus("demo-app", "release/h1", "ci", "success")
        tick()
        assertEquals(ReleaseStatus.READY, s.releaseStore.get(UUID.fromString(id))!!.status)
        assertEquals(ReleaseChecksState.PASSED, s.releaseStore.get(UUID.fromString(id))!!.checksState, "pending manual checks are polled")
        assertEquals(200, a.putJson("/api/releases/$id/mode", """{"mode":"automatic"}""").status.value)
        val done = awaitReleased(UUID.fromString(id))
        assertTrue(done.releasedAutomatically)
        // Finished: no changes.
        assertEquals("release_not_editable", errorCode(a.putJson("/api/releases/$id/mode", """{"mode":"manual"}""")))
        val other = json(a.postJson("/api/projects/demo-app/releases", """{"name":"h4"}""").bodyAsText()).jsonObject.str("id")
        assertEquals(200, a.postJson("/api/projects/demo-app/releases/assign", """{"issueNumbers":[${issue("Cancelled one", "gate")}],"releaseId":"$other"}""").status.value)
        assertEquals(200, a.postJson("/api/releases/$other/start").status.value)
        assertEquals(200, a.postJson("/api/releases/$other/cancel").status.value)
        assertEquals("release_closed", errorCode(a.putJson("/api/releases/$other/mode", """{"mode":"automatic"}""")))
    }

    @Test
    fun `switching an automatic release to manual stops the automatic merge`() {
        gh.setStatus("demo-app", "release/sw", "ci", "pending")
        val r0 = release("sw", listOf(issue("Switched")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        val r = awaitChecked(r0.id, ReleaseChecksState.PENDING)
        assertEquals(ReleaseMode.MANUAL, runBlocking { s.releases.setMode(alice, r.id, "manual") }.mode)
        gh.setStatus("demo-app", "release/sw", "ci", "success")
        repeat(2) { tick() }
        val after = s.releaseStore.get(r.id)!!
        assertEquals(ReleaseStatus.READY, after.status)
        assertEquals(ReleaseChecksState.PASSED, after.checksState)
        assertEquals(0, merges())
        eventually("body says manual") { gh.pullBodies[r.prNumber!!]!!.contains("Release mode: **manual**") }
    }

    @Test
    fun `factory release mode, and no agent tool can make a release automatic`() = runBlocking {
        val bob = world.user("bob")
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        suspend fun cmd(t: String, who: UserRecord = alice) = try { s.factory.handleCommand(chat, who, t) } catch (e: ApiException) { e.message }

        assertTrue(cmd("/factory help").contains("/factory release mode <name> manual|automatic"))
        release("cm", emptyList())
        assertEquals("Usage: /factory release mode <name> manual|automatic", cmd("/factory release mode cm"))
        assertEquals("Usage: /factory release mode <name> manual|automatic", cmd("/factory release mode cm soon"))
        assertTrue(cmd("/factory release mode CM automatic").startsWith("Release \"cm\" is released automatically"))
        assertEquals(ReleaseMode.AUTOMATIC, s.releaseStore.byName("demo-app", "cm")!!.mode)
        assertTrue(cmd("/factory releases").contains("• cm — in preparation, 0 issues, releases automatically when ready"))
        assertEquals("Release \"cm\" waits for its owner's approval once it is ready (manual).", cmd("/factory release mode cm manual", bob))

        // MCP: no tool sets the mode, and creating a release through the chat agent always makes a manual one.
        val token = s.mcpRegistry.issue(McpGrant(chat.id, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS))
        suspend fun rpc(body: String) = AppJson.parseToJsonElement(s.mcp.handle(token, body).second!!).jsonObject
        val tools = rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
        assertTrue("factory_approve_release" in tools.map { it.str("name") })
        assertTrue(tools.none { it.str("name").contains("mode") || it.toString().contains("automatic") }, tools.toString())
        rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"factory_create_release","arguments":{"name":"by-agent","mode":"automatic"}}}""")
        assertEquals(ReleaseMode.MANUAL, s.releaseStore.byName("demo-app", "by-agent")!!.mode)
    }

    @Test
    fun `a project that requires a human approval refuses automatic releases (the seam for #24)`() {
        val strict = Services(world.cfg, s.db, gh, world.git, world.launcher, clock = clock, releaseModePolicy = ReleaseModePolicy { false })
        extraServices += strict
        strict.releaseMerger.mergeablePollMillis = 20
        strict.releaseMerger.checksSettleSeconds = 0
        assertEquals("release_mode_not_allowed", code { runBlocking { strict.releases.create(alice, "demo-app", "no", "", "automatic") } })
        val planned = runBlocking { strict.releases.create(alice, "demo-app", "no", "") }
        assertEquals("release_mode_not_allowed", code { runBlocking { strict.releases.setMode(alice, planned.id, "automatic") } })

        // An automatic release made before the project became strict is not merged automatically by it.
        gh.setStatus("demo-app", "release/before", "ci", "pending")
        val r0 = release("before", listOf(issue("Made before")), mode = ReleaseMode.AUTOMATIC)
        start(r0.id)
        awaitChecked(r0.id, ReleaseChecksState.PENDING)
        tick()
        gh.setStatus("demo-app", "release/before", "ci", "success")
        runBlocking { strict.releaseMerger.evaluate(r0.id) }
        val r = s.releaseStore.get(r0.id)!!
        assertEquals(ReleaseStatus.READY, r.status)
        assertTrue(r.notice!!.contains("requires a human approval"), r.notice)
        assertEquals(0, merges())
    }

    @Test
    fun `checks add up as GitHub reports them`() {
        fun of(statuses: List<Pair<String, String>>, runs: List<GhCheckRun>, total: Int = statuses.size, state: String = "pending") =
            ChecksSummary.of(GhCombinedStatus(state, total, statuses.map { GhCommitStatus(it.first, it.second) }), runs)
                .let { ChecksSummary(it.state, it.detail) } // state and detail; the structured lists are tested below
        assertEquals(ChecksSummary("none", "No checks"), of(emptyList(), emptyList()))
        assertEquals("passed", of(listOf("ci" to "success"), listOf(GhCheckRun("b", "completed", "neutral"), GhCheckRun("c", "completed", "skipped"))).state)
        assertEquals(ChecksSummary("pending", "Pending: ci, b"), of(listOf("ci" to "pending"), listOf(GhCheckRun("b", "queued"))))
        assertEquals(ChecksSummary("failed", "Failed: ci, x"), of(listOf("ci" to "error"), listOf(GhCheckRun("x", "completed", "timed_out"), GhCheckRun("y", "in_progress"))))
        for (c in listOf("failure", "cancelled", "action_required", "stale")) {
            assertEquals("failed", of(emptyList(), listOf(GhCheckRun("r", "completed", c))).state, c)
        }
        // More statuses than listed: the combined state decides for the rest.
        assertEquals(ChecksSummary("failed", "Failed: commit status"), of(listOf("a" to "success"), emptyList(), total = 150, state = "failure"))
    }

    @Test
    fun `workflow runs count as checks, latest per workflow and event, with structured lists`() {
        val none = GhCombinedStatus("pending", 0, emptyList())
        fun wr(id: Long, name: String, status: String, conclusion: String? = null, workflow: Long = name.hashCode().toLong(), event: String = "push") =
            GhWorkflowRun(id, name, workflow, event, status, conclusion, "https://github.com/o/r/actions/runs/$id")
        // Queued but not started: no check runs at all, only the workflow run shows it.
        val queued = ChecksSummary.of(none, emptyList(), listOf(wr(1, "CI", "queued")))
        assertEquals("pending", queued.state)
        assertEquals(listOf(CheckItem("CI", "https://github.com/o/r/actions/runs/1")), queued.pending)
        // Startup failure: failed, with its conclusion and link.
        val startup = ChecksSummary.of(none, emptyList(), listOf(wr(2, "CI", "completed", "startup_failure")))
        assertEquals(ChecksSummary("failed", "Failed: CI", listOf(CheckItem("CI", "https://github.com/o/r/actions/runs/2", "startup_failure")), total = 1), startup)
        assertEquals("failed", ChecksSummary.of(none, emptyList(), listOf(wr(3, "CI", "completed", "cancelled"))).state)
        // A passing workflow run is one passed check; an older failed run of the same workflow and event does not count.
        assertEquals(
            ChecksSummary("passed", "1 check passed", passed = 1, total = 1),
            ChecksSummary.of(none, emptyList(), listOf(wr(4, "CI", "completed", "failure"), wr(5, "CI", "completed", "success"))),
        )
        // Another event of the same workflow is its own run.
        assertEquals("failed", ChecksSummary.of(none, emptyList(), listOf(wr(5, "CI", "completed", "success"), wr(4, "CI", "completed", "failure", event = "pull_request"))).state)
        // Failed beats pending; statuses and check runs carry their URLs into the lists.
        val mixed = ChecksSummary.of(
            GhCombinedStatus("failure", 1, listOf(GhCommitStatus("ci/lint", "failure", "https://ci.example/lint"))),
            listOf(GhCheckRun("build", "in_progress", null, "https://github.com/o/r/runs/9")),
        )
        assertEquals("failed", mixed.state)
        assertEquals(listOf(CheckItem("ci/lint", "https://ci.example/lint", "failure")), mixed.failing)
        assertEquals(listOf(CheckItem("build", "https://github.com/o/r/runs/9")), mixed.pending)
    }

    @Test
    fun `a refused workflow runs read falls back to statuses and check runs`() {
        val c = gh.client("fake-alice")
        gh.setCheckRun("demo-app", "release/z", "build", "completed", "success")
        gh.setWorkflowRun("demo-app", "release/z", "CI", "completed", "failure")
        assertEquals("failed", ChecksSummary.read(c, "test-org", "demo-app", "sha-release/z-1").state)
        gh.workflowRunsFailure = 403
        val errors = mutableListOf<Exception>()
        assertEquals("passed", ChecksSummary.read(c, "test-org", "demo-app", "sha-release/z-1") { errors += it }.state)
        assertEquals(1, errors.size)
        // A refused status read is not ignored.
        gh.checksFailure = 403
        kotlin.test.assertFailsWith<dk.egernet.factory.github.GitHubException> { ChecksSummary.read(c, "test-org", "demo-app", "sha-release/z-1") }
    }

    @Test
    fun `the fake GitHub reads checks from its development directory`() {
        val dir = java.nio.file.Files.createTempDirectory("agern-checks")
        try {
            gh.checksDir = dir
            java.nio.file.Files.createDirectories(dir.resolve("demo-app/release"))
            java.nio.file.Files.writeString(
                dir.resolve("demo-app/release/x.json"),
                """{"statuses":{"ci/e2e":"pending"},"checkRuns":[{"name":"build","status":"completed","conclusion":"failure"}]}""",
            )
            val c = gh.client("fake-alice")
            val sha = "sha-release/x-3"
            assertEquals("failed" to "Failed: build", ChecksSummary.of(c.combinedStatus("test-org", "demo-app", sha), c.checkRuns("test-org", "demo-app", sha)).let { it.state to it.detail })
            assertEquals("none", ChecksSummary.of(c.combinedStatus("test-org", "demo-app", "sha-release/y-1"), c.checkRuns("test-org", "demo-app", "sha-release/y-1")).state)
            // Set in memory, the test's own checks win.
            gh.setStatus("demo-app", "release/x", "ci/e2e", "success")
            assertEquals(listOf(GhCommitStatus("ci/e2e", "success")), c.combinedStatus("test-org", "demo-app", sha).statuses)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------ HTTP helpers

    private fun json(r: String) = AppJson.parseToJsonElement(r)
    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun errorCode(r: HttpResponse) = runBlocking { json(r.bodyAsText()).jsonObject["error"]!!.jsonObject.str("code") }

    private suspend fun ApplicationTestBuilder.login(user: String, pw: String): HttpClient {
        val c = createClient { install(HttpCookies) }
        assertEquals(200, c.post("/api/auth/login") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"username":"$user","password":"$pw"}""")
        }.status.value)
        return c
    }

    private suspend fun HttpClient.postJson(path: String, body: String = "{}"): HttpResponse =
        post(path) { header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun HttpClient.putJson(path: String, body: String): HttpResponse =
        put(path) { header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body) }
}
