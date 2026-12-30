package dk.egernet.factory

import dk.egernet.factory.agent.FeedItem
import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.pipeline.ReleaseBuilder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** External pull requests in a release (docs/ARCHITECTURE.md §6 "External pull requests"). */
class ReleasePullsTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")
    private val bob = world.user("bob")

    /** Issue titles whose builder waits until their gate opens. */
    private val gates = ConcurrentHashMap<String, Boolean>()

    @AfterTest fun tearDown() {
        gates.keys.forEach { gates[it] = true }
        world.close()
    }

    init {
        world.git.deleteWorktrees = true
        world.launcher.stage = { p ->
            val prompt = p.spec.prompt ?: ""
            val gate = gates.keys.firstOrNull { prompt.contains(it) }
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo it.")
                "builder" -> {
                    if (gate != null) while (!p.killed && gates[gate] != true) Thread.sleep(10)
                    p.result("Built it.")
                }
                "approver" -> {
                    val v = if (prompt.contains("zzescalate")) "ESCALATE" else "APPROVE"
                    p.result(null, buildJsonObject { put("verdict", v); put("summary", "approver says $v") })
                }
                else -> {
                    val v = if (prompt.contains("zzchanges")) "CHANGES" else "PASS"
                    p.result(null, buildJsonObject {
                        put("verdict", v); put("summary", "$v summary")
                        put("findings", buildJsonArray {
                            if (v == "CHANGES") add(buildJsonObject { put("severity", "major"); put("file", "a.kt"); put("line", 1); put("detail", "fix") })
                        })
                    })
                }
            }
            p.exit(0)
        }
    }

    // ------------------------------------------------------------ helpers

    private fun issue(title: String, gate: Boolean = false): Int {
        if (gate) gates[title] = false
        return gh.addIssue("demo-app", title, "body").number
    }

    private fun started(name: String, issues: List<Int>): ReleaseRecord = runBlocking {
        val r = s.releases.create(alice, "demo-app", name, "")
        if (issues.isNotEmpty()) s.releases.assign(alice, "demo-app", issues, r.id)
        s.releases.start(alice, r.id)
        s.releaseStore.get(r.id)!!
    }

    private fun pull(
        release: String, title: String, head: String = "feature/${UUID.randomUUID().toString().take(6)}", draft: Boolean = false,
        headRepo: String? = null, author: String = "carol", repo: String = "demo-app",
    ) = gh.openPull(repo, head, "release/$release", title, "body", author, draft = draft, headRepo = headRepo)

    private fun get(id: UUID) = s.releaseStore.get(id)!!
    private fun ReleaseRecord.item(n: Int) = issues.single { it.number == n }
    private fun refresh(id: UUID) = runBlocking { s.releasePulls.refresh(id) }
    private fun addPulls(id: UUID, vararg n: Int, by: dk.egernet.factory.db.UserRecord = alice) =
        runBlocking { s.releases.assign(by, "demo-app", emptyList(), id, n.toList()) }
    private fun code(block: () -> Unit): ApiException = assertFailsWith<ApiException> { block() }

    private fun await(id: UUID, what: String, timeoutMs: Long = 20_000, cond: (ReleaseRecord) -> Boolean): ReleaseRecord = runBlocking {
        withTimeout(timeoutMs) {
            while (true) {
                val r = get(id)
                if (cond(r)) return@withTimeout r
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE") error(what)
        }
    }

    private fun comments(n: Int) = gh.repos.getValue("demo-app").comments[n].orEmpty().toList().mapNotNull { it.body }

    // ------------------------------------------------------------ listing and refresh

    @Test
    fun `the listing leaves out Agern's own pull requests and keeps forks`() {
        val a = issue("Gated one", gate = true)
        val r = started("l1", listOf(a))
        await(r.id, "running") { it.item(a).state == ReleaseIssueState.RUNNING }
        val same = pull("l1", "Same repository change")
        val fork = pull("l1", "Fork change", headRepo = "mallory/demo-app", author = "mallory")
        val draft = pull("l1", "Draft change", draft = true)
        pull("l1", "Agern's own", head = "factory/issue-9-x-12345678")
        gh.openPull("demo-app", "feature/elsewhere", "main", "Against main", "", "carol")
        assertTrue(refresh(r.id))
        val dto = get(r.id).toDto()
        assertEquals(listOf(same, fork, draft), dto.pulls.map { it.number })
        val f = dto.pulls.single { it.number == fork }
        assertTrue(f.fork)
        assertEquals("mallory/demo-app", f.headRepo)
        assertEquals("mallory", f.author)
        assertEquals("Review runs for pull requests from forks are not supported yet.", f.reviewBlocked)
        val sm = dto.pulls.single { it.number == same }
        assertFalse(sm.fork)
        assertNull(sm.headRepo)
        assertEquals("carol", sm.author)
        assertNull(sm.reviewBlocked)
        assertNotNull(sm.checks)
        assertEquals("https://github.com/test-org/demo-app/pull/$same", sm.url)
        assertEquals("This pull request is a draft. Mark it ready for review on GitHub first.", dto.pulls.single { it.number == draft }.reviewBlocked)
        // Unchanged: nothing to publish.
        assertFalse(refresh(r.id))
        gates.keys.forEach { gates[it] = true }
    }

    @Test
    fun `a new pull request emits one frame, an unchanged refresh none, and closed ones stay listed`() = runBlocking {
        val a = issue("Gated two", gate = true)
        val r = started("l2", listOf(a))
        await(r.id, "running") { it.item(a).state == ReleaseIssueState.RUNNING }
        refresh(r.id)
        val frames = CopyOnWriteArrayList<ReleaseDto>()
        val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            s.bus.feed.collect { if (it is FeedItem.Release && it.release.id == r.id.toString()) frames += it.release }
        }
        val n = pull("l2", "Brand new")
        assertTrue(refresh(r.id))
        withTimeout(5_000) { while (frames.isEmpty()) delay(10) }
        delay(200)
        assertEquals(1, frames.size)
        assertEquals(listOf(n), frames.single().pulls.map { it.number })
        assertFalse(refresh(r.id))
        delay(200)
        assertEquals(1, frames.size)
        collector.cancelAndJoin()

        val m = pull("l2", "To be merged")
        refresh(r.id)
        gh.mergeOnGitHub(m)
        gh.closePull(n)
        refresh(r.id)
        val pulls = get(r.id).toDto().pulls
        assertEquals("merged", pulls.single { it.number == m }.state)
        assertEquals("closed", pulls.single { it.number == n }.state)
        assertEquals(listOf(m, n), pulls.map { it.number })

        // A failed listing changes nothing.
        val o = pull("l2", "Not seen yet")
        gh.listPullsFailure = 502
        assertFalse(refresh(r.id))
        assertTrue(get(r.id).pulls.none { it.number == o })
        gh.listPullsFailure = null
        gates.keys.forEach { gates[it] = true }
    }

    @Test
    fun `a member repository's pull request is listed and hidden from a viewer who cannot read it`() {
        val a = issue("Gated three", gate = true)
        val r = started("l3", listOf(a))
        s.releaseStore.insertRepo(r.id, "private-lab", "lab", false, "main")
        val n = pull("l3", "Lab change", repo = "private-lab")
        refresh(r.id)
        val dto = get(r.id).toDto()
        val p = dto.pulls.single { it.repo == "private-lab" }
        assertEquals(n, p.number)
        assertEquals("Review runs for pull requests of member repositories are not supported yet.", p.reviewBlocked)
        assertTrue(dto.forViewer { it != "private-lab" }.pulls.none { it.repo == "private-lab" })
        assertTrue(dto.forViewer { true }.pulls.any { it.repo == "private-lab" })
        gates.keys.forEach { gates[it] = true }
    }

    // ------------------------------------------------------------ adding

    @Test
    fun `adding a pull request checks the release and the pull request`() {
        val planned = runBlocking { s.releases.create(alice, "demo-app", "planned", "") }
        val early = pull("planned", "Too early")
        assertEquals("release_not_started", code { runBlocking { s.releases.assign(alice, "demo-app", emptyList(), planned.id, listOf(early)) } }.code)

        val a = issue("Gated four", gate = true)
        val r = started("a1", listOf(a))
        assertEquals(404, code { addPulls(r.id, 4242) }.status.value)
        val closed = pull("a1", "Closed").also { gh.closePull(it) }
        val e = code { addPulls(r.id, closed) }
        assertEquals("pull_request_not_open", e.code)
        assertEquals("Pull request #$closed is closed; only open pull requests can be put into the release order.", e.message)
        val main = gh.openPull("demo-app", "feature/m", "main", "Against main", "", "carol")
        val wb = code { addPulls(r.id, main) }
        assertEquals("pull_request_wrong_base", wb.code)
        assertEquals("Pull request #$main targets `main`, not `release/a1`.", wb.message)
        assertEquals("pull_request_own", code { addPulls(r.id, pull("a1", "Own", head = "factory/issue-1-x-abcdef12")) }.code)
        assertEquals("fork_not_supported", code { addPulls(r.id, pull("a1", "Fork", headRepo = "mallory/demo-app")) }.code)
        assertEquals("fork_not_supported", code { addPulls(r.id, pull("a1", "Gone", headRepo = "")) }.code)
        val ok = pull("a1", "Fine")
        assertEquals(403, code { addPulls(r.id, ok, by = bob) }.status.value)
        // All or nothing with an invalid issue in the same request.
        assertEquals(404, code { runBlocking { s.releases.assign(alice, "demo-app", listOf(4243), r.id, listOf(ok)) } }.status.value)
        assertTrue(get(r.id).issues.none { it.pull })

        val draft = pull("a1", "Drafty", draft = true)
        val out = addPulls(r.id, draft)
        assertEquals(setOf(draft), out.pulls)
        val item = get(r.id).item(draft)
        assertTrue(item.pull)
        assertEquals("Drafty", item.title)
        assertTrue(get(r.id).toDto().pulls.single { it.number == draft }.ordered)
        assertTrue(get(r.id).toDto().issues.single { it.number == draft }.pull)
        assertTrue(FactoryService.assignReply("a1", out).contains("added PR #$draft (now 2 items)"), FactoryService.assignReply("a1", out))
        // Already in it: nothing changes.
        assertTrue(addPulls(r.id, draft).added.isEmpty())
        gates.keys.forEach { gates[it] = true }
    }

    // ------------------------------------------------------------ building

    @Test
    fun `a pull item is reviewed at its turn after the issue and both end merged`() {
        val a = issue("Gated five", gate = true)
        val r = started("b1", listOf(a))
        val n = pull("b1", "Add a widget")
        addPulls(r.id, n)
        Thread.sleep(200)
        assertTrue(s.runs.list("demo-app", activeOnly = false).none { it.isReview }, "no review run before the issue merged")
        gates.keys.forEach { gates[it] = true }
        val done = await(r.id, "ready") { it.status == ReleaseStatus.READY }
        assertEquals(ReleaseIssueState.MERGED, done.item(a).state)
        assertEquals(ReleaseIssueState.MERGED, done.item(n).state)
        val run = s.runs.get(done.item(n).runId!!)!!
        assertEquals(RunKind.REVIEW, run.kind)
        assertEquals(r.id, run.releaseId)
        assertEquals(MergePolicy.AUTOMATIC, run.mergePolicy)
        assertEquals("release/b1", run.baseBranch)
        assertEquals(alice.id, run.ownerId)
        assertTrue(done.complete)
        // The review run's end refreshes the release: the stored pull request is merged.
        await(r.id, "row merged") { rr -> rr.pulls.single { it.number == n }.state == "merged" }
        await(r.id, "release pull request") { gh.pullBodies.values.any { it.contains("Release **b1**") } }
        val body = gh.pullBodies.values.first { it.contains("Release **b1**") }
        assertTrue(body.contains("- #$n Add a widget (external pull request by @carol)"), body)
    }

    @Test
    fun `changes requested holds the item, the release is incomplete, and retry starts again`() {
        val n0 = issue("Plain six")
        val r = started("c1", listOf(n0))
        await(r.id, "ready") { it.status == ReleaseStatus.READY }
        val n = pull("c1", "Rework zzchanges")
        addPulls(r.id, n)
        val held = await(r.id, "held") { it.item(n).state == ReleaseIssueState.HELD && it.status == ReleaseStatus.READY }
        assertTrue(held.item(n).note!!.contains("Reviewers request changes"), held.item(n).note)
        assertFalse(held.complete)
        val e = code { runBlocking { s.releases.approve(alice, r.id) } }
        assertEquals("release_incomplete", e.code)
        assertTrue(e.message!!.startsWith("1 item(s) are held: PR #$n."), e.message)
        // Only start over.
        assertEquals("retry_mode_unavailable", code { runBlocking { s.releases.retry(alice, r.id, n, RetryMode.CONTINUE) } }.code)
        val opts = runBlocking { s.releases.retryOptions(alice, r.id, n) }
        assertEquals(listOf(RetryMode.START_OVER), opts.options.filter { it.available }.map { it.mode })
        val firstRun = held.item(n).runId
        runBlocking { s.releases.retry(alice, r.id, n) }
        val again = await(r.id, "held again") { it.item(n).state == ReleaseIssueState.HELD && it.item(n).runId != firstRun }
        assertEquals(RunStatus.CHANGES_REQUESTED, s.runs.get(again.item(n).runId!!)!!.status)
        // The release clean-up never closes it: the review run's pull request is not an issue run's.
        assertTrue(s.runs.unmergedReleasePulls(r.id).none { it.prNumber == n })
    }

    @Test
    fun `needs human holds the item and approving the run merges it`() {
        val r = started("h1", listOf(issue("Plain seven")))
        await(r.id, "ready") { it.status == ReleaseStatus.READY }
        val n = pull("h1", "Risky zzescalate")
        addPulls(r.id, n)
        val held = await(r.id, "held") { it.item(n).state == ReleaseIssueState.HELD }
        val run = s.runs.get(held.item(n).runId!!)!!
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertEquals(0, run.updateRounds)
        await(r.id, "held comment") { comments(n).any { c -> c.contains("this pull request is held") } }
        runBlocking { s.orchestrator.approve(alice, run.id) }
        val merged = await(r.id, "merged") { it.item(n).state == ReleaseIssueState.MERGED && it.status == ReleaseStatus.READY }
        assertTrue(merged.complete)
    }

    @Test
    fun `a draft waits at its turn and is reviewed once it is ready`() {
        val a = issue("Gated eight", gate = true)
        val r = started("d1", listOf(a))
        val n = pull("d1", "Draft work", draft = true)
        val later = issue("Later nine")
        addPulls(r.id, n)
        runBlocking { s.releases.assign(alice, "demo-app", listOf(later), r.id) }
        gates.keys.forEach { gates[it] = true }
        val waiting = await(r.id, "draft note") { it.item(n).note == ReleaseBuilder.DRAFT_NOTE }
        assertEquals(ReleaseIssueState.WAITING, waiting.item(n).state)
        Thread.sleep(300)
        val still = get(r.id)
        assertEquals(ReleaseStatus.BUILDING, still.status)
        assertEquals(ReleaseIssueState.WAITING, still.item(later).state)
        assertTrue(s.runs.list("demo-app", activeOnly = false).none { it.isReview })
        refresh(r.id)
        assertEquals(ReleaseIssueState.WAITING, get(r.id).item(later).state)

        gh.pullMeta.getValue(n).draft = false
        refresh(r.id)
        val done = await(r.id, "ready") { it.status == ReleaseStatus.READY }
        assertEquals(ReleaseIssueState.MERGED, done.item(n).state)
        assertEquals(ReleaseIssueState.MERGED, done.item(later).state)
        assertNull(done.item(n).note)
    }

    @Test
    fun `closed before its turn is skipped and merged before its turn is done`() {
        val a = issue("Gated ten", gate = true)
        val r = started("s1", listOf(a))
        val closed = pull("s1", "Will close")
        val merged = pull("s1", "Will merge")
        val reconciled = pull("s1", "Closed meanwhile")
        addPulls(r.id, closed, merged, reconciled)
        gh.closePull(closed)
        gh.mergeOnGitHub(merged, by = "dave")
        gh.closePull(reconciled)
        // Reconciliation at a refresh: the third one is skipped while the issue still runs.
        refresh(r.id)
        assertEquals(ReleaseIssueState.SKIPPED, get(r.id).item(reconciled).state)
        assertEquals("Closed on GitHub without being merged", get(r.id).item(reconciled).note)
        assertEquals(ReleaseIssueState.MERGED, get(r.id).item(merged).state)
        gates.keys.forEach { gates[it] = true }
        val done = await(r.id, "ready") { it.status == ReleaseStatus.READY }
        assertEquals(ReleaseIssueState.SKIPPED, done.item(closed).state)
        assertTrue(done.item(merged).note!!.startsWith("Merged on GitHub"))
        assertTrue(done.complete)
    }

    @Test
    fun `an unordered open pull request does not block ready or approval and is described`() {
        val r = started("u1", listOf(issue("Plain eleven")))
        val n = pull("u1", "Loose change")
        val done = await(r.id, "ready") { it.status == ReleaseStatus.READY }
        refresh(r.id)
        assertTrue(done.complete)
        val text = runBlocking { s.releases.describe(alice, "demo-app", withIds = false) }
        assertTrue(text.contains("Open pull requests not in the release order: PR #$n \"Loose change\" by @carol"), text)
        runBlocking { s.releases.approve(alice, r.id) }
        val released = await(r.id, "released") { it.status == ReleaseStatus.RELEASED && !it.cleanupPending }
        assertEquals(ReleaseStatus.RELEASED, released.status)
        assertTrue(gh.actions.none { it.contains("close-pr demo-app #$n") || it == "close demo-app #$n" }, gh.actions.toString())
    }

    @Test
    fun `after the release a merged pull item gets no comment and is not closed`() {
        val r = started("x1", listOf(issue("Plain twelve")))
        await(r.id, "ready") { it.status == ReleaseStatus.READY }
        val n = pull("x1", "External fix")
        addPulls(r.id, n)
        await(r.id, "merged") { it.item(n).state == ReleaseIssueState.MERGED && it.status == ReleaseStatus.READY }
        val before = comments(n).size
        runBlocking { s.releases.approve(alice, r.id) }
        await(r.id, "released") { it.status == ReleaseStatus.RELEASED && !it.cleanupPending }
        assertEquals(before, comments(n).size, comments(n).toString())
        assertTrue(comments(n).none { it.contains("released") && it.contains("x1") })
        val text = runBlocking { s.releases.describe(alice, "demo-app", withIds = false) }
        assertTrue(text.contains("PR #$n External fix (by @carol) — merged"), text)
    }

    @Test
    fun `after a restart a running pull item whose run requested changes is held`() {
        val r = started("rs", listOf(issue("Plain thirteen")))
        await(r.id, "ready") { it.status == ReleaseStatus.READY }
        val n = pull("rs", "Restart zzchanges")
        addPulls(r.id, n)
        val held = await(r.id, "held") { it.item(n).state == ReleaseIssueState.HELD }
        // As if the server stopped before the outcome was recorded.
        s.releaseStore.setIssue(r.id, n, ReleaseIssueState.RUNNING, null, held.item(n).runId)
        s.releaseBuilder.recoverAfterRestart()
        assertEquals(ReleaseIssueState.HELD, get(r.id).item(n).state)
    }

    // ------------------------------------------------------------ commands

    @Test
    fun `the release command takes pr tokens and names pull requests`() {
        assertEquals(listOf(5) to listOf(12, 13), FactoryService.parseItemTokens(listOf("#5", "pr#12,", "PR#13")))
        assertNull(FactoryService.parseItemTokens(listOf("pr12")))
        val a = issue("Gated fourteen", gate = true)
        val r = started("cmd", listOf(a))
        val n = pull("cmd", "Via command")
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val reply = runBlocking { s.factory.handleCommand(chat, alice, "/factory release add cmd pr#$n") }
        assertTrue(reply.contains("added PR #$n"), reply)
        assertTrue(get(r.id).item(n).pull)
        val removed = runBlocking { s.factory.handleCommand(chat, alice, "/factory release remove pr#$n") }
        assertEquals("Removed PR #$n from its release.", removed)
        gates.keys.forEach { gates[it] = true }
    }
}
