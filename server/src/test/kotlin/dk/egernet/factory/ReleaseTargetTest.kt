package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.github.GhChangedFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a release approval covers, and what an automatic release may merge (docs/ARCHITECTURE.md §6 "What an approval covers"). */
class ReleaseTargetTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")

    @AfterTest fun tearDown() = world.close()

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

    private fun code(block: suspend () -> Unit): String = assertFailsWith<ApiException> { runBlocking { block() } }.code
    private fun merges() = gh.actions.filter { it.startsWith("merge-rebase") || it.startsWith("merge-merge") }
    private fun get(id: UUID) = runBlocking { s.releaseLocks.of(id).withLock { s.releaseStore.get(id)!! } }

    /** A release whose check is pending ([pending]), ready with its pull request open and evaluated. */
    private fun ready(
        name: String, mode: String = ReleaseMode.MANUAL, pending: Boolean = false, repo: String = "demo-app", issues: List<Int>? = null,
    ): ReleaseRecord {
        if (pending) gh.setStatus(repo, "release/$name", "ci", "pending")
        val r = runBlocking {
            val r = s.releases.create(alice, repo, name, "", mode)
            s.releases.assign(alice, repo, issues ?: listOf(gh.addIssue(repo, "Issue of $name", "body").number), r.id)
            s.releases.start(alice, r.id)
        }
        return await(r.id, "ready") { it.status == ReleaseStatus.READY && it.approvalKey != null && it.mergeMethod != null }
    }

    private fun await(id: UUID, what: String, cond: (ReleaseRecord) -> Boolean): ReleaseRecord = runBlocking {
        withTimeoutOrNull(15_000) {
            while (true) {
                val r = get(id)
                if (cond(r)) return@withTimeoutOrNull r
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE") null
        } ?: error("not reached: $what: ${get(id)}")
    }

    private fun approve(id: UUID, key: String? = null) = runBlocking { s.releases.approve(alice, id, approvalKey = key) }

    @Test
    fun `an approval covers the commits the owner saw, not newer ones`() {
        val r = ready("seen")
        gh.addCommit("demo-app", "release/seen", "pushed later")
        assertEquals("release_head_changed", code { s.releases.approve(alice, r.id, approvalKey = r.approvalKey) })
        assertTrue(merges().isEmpty())
        // The refusal read the release again: what the page shows now can be approved.
        val now = get(r.id)
        assertTrue(now.approvalKey != r.approvalKey)
        assertEquals(ReleaseStatus.RELEASED, approve(r.id, now.approvalKey).status)
    }

    @Test
    fun `an approval without a key covers what Agern last recorded, never newer commits`() {
        val r = ready("nokey")
        gh.addCommit("demo-app", "release/nokey", "pushed later")
        assertEquals("release_head_changed", code { s.releases.approve(alice, r.id) })
        assertTrue(merges().isEmpty())
    }

    @Test
    fun `a release pull request with another base branch is never merged`() {
        val r = ready("based")
        gh.setPullBase(r.prNumber!!, "develop")
        assertEquals("release_target_changed", code { s.releases.approve(alice, r.id) })
        assertTrue(merges().isEmpty())
        assertTrue("merges into `develop`, not into `main`" in get(r.id).notice!!)

        // While an approval waits for the checks: nothing merges, and the approval ends.
        val w = ready("basedwait", pending = true)
        assertNotNull(approve(w.id).approvedAt)
        gh.setPullBase(w.prNumber!!, "develop")
        gh.setStatus("demo-app", "release/basedwait", "ci", "success")
        runBlocking { s.releaseMerger.tick() }
        val after = get(w.id)
        assertNull(after.approvedAt)
        assertEquals(ReleaseStatus.READY, after.status)
        assertTrue(merges().isEmpty())

        val a = ready("basedauto", mode = ReleaseMode.AUTOMATIC, pending = true)
        gh.setPullBase(a.prNumber!!, "develop")
        gh.setStatus("demo-app", "release/basedauto", "ci", "success")
        runBlocking { s.releaseMerger.tick() }
        assertEquals(ReleaseStatus.READY, get(a.id).status)
        assertTrue(merges().isEmpty())
    }

    @Test
    fun `a base branch or head that changes right before the merge is not merged`() {
        val r = ready("race")
        gh.beforeMerge = { repo, _ -> gh.beforeMerge = null; gh.addCommit(repo, "release/race", "in the last moment") }
        assertEquals("release_merge_failed", code { s.releases.approve(alice, r.id) })
        assertTrue(merges().isEmpty())
        assertEquals(ReleaseStatus.READY, get(r.id).status)
    }

    @Test
    fun `an approval recorded for another target branch does not merge`() {
        val r = ready("target", pending = true)
        approve(r.id)
        s.db.update("UPDATE releases SET approved_base = NULL WHERE id = ?", r.id)
        gh.setStatus("demo-app", "release/target", "ci", "success")
        runBlocking { s.releaseMerger.tick() }
        assertNull(get(r.id).approvedAt)
        assertTrue(merges().isEmpty())
    }

    @Test
    fun `an automatic release with a commit no run put there waits for its owner`() {
        val r = ready("foreign", mode = ReleaseMode.AUTOMATIC, pending = true)
        gh.addCommit("demo-app", "release/foreign", "pushed by hand")
        gh.setStatus("demo-app", "release/foreign", "ci", "success")
        runBlocking { repeat(2) { s.releaseMerger.tick() } }
        val waiting = get(r.id)
        assertEquals(ReleaseStatus.READY, waiting.status)
        assertTrue(merges().isEmpty())
        assertEquals(1, waiting.toDto().headReview!!.foreignCommits)
        assertTrue("1 commit on `release/foreign` was not put there by Agern's runs." in waiting.notice!!, waiting.notice)
        assertEquals(ReleaseStatus.RELEASED, approve(r.id, waiting.approvalKey).status)
    }

    @Test
    fun `an automatic release whose commits cannot be read waits for its owner`() {
        val r = ready("unread", mode = ReleaseMode.AUTOMATIC, pending = true)
        gh.compareFailure = 502
        gh.addCommit("demo-app", "release/unread", "another head")
        gh.setStatus("demo-app", "release/unread", "ci", "success")
        runBlocking { s.releaseMerger.tick() }
        assertEquals(ReleaseStatus.READY, get(r.id).status)
        assertTrue("could not all be read" in get(r.id).notice!!)
        gh.compareFailure = null
        runBlocking { s.releaseMerger.tick() }
        assertTrue("was not put there by Agern's runs" in get(r.id).notice!!)
        assertTrue(merges().isEmpty())
    }

    @Test
    fun `a commit pushed to the workspace's release branch after the member merges stops the release`() {
        val r = ready("multi", repo = "demo-shop", issues = listOf(1, 3))
        gh.beforeMerge = { repo, _ -> if (repo == "demo-shop-api") gh.addCommit("demo-shop", "release/multi", "slipped in") }
        assertEquals("release_partially_merged", code { s.releases.approve(alice, r.id) })
        assertTrue(merges().none { " demo-shop #" in it }, merges().toString())
        assertTrue("has new commits since the approval" in get(r.id).notice!!, get(r.id).notice)
    }

    @Test
    fun `an automatic release that changes protected files waits for its owner`() {
        gh.changedFiles["demo-app:release/prot"] = listOf(GhChangedFile("x.md", "renamed", "CLAUDE.md"))
        val r = ready("prot", mode = ReleaseMode.AUTOMATIC)
        runBlocking { s.releaseMerger.tick() }
        val waiting = get(r.id)
        assertEquals(ReleaseStatus.READY, waiting.status)
        assertTrue("changes protected files: `CLAUDE.md`" in waiting.notice!!, waiting.notice)
        assertTrue(merges().isEmpty())
        assertEquals(ReleaseStatus.RELEASED, approve(r.id, waiting.approvalKey).status)
    }

    @Test
    fun `protected files of a repository the viewer cannot read are not named`() {
        gh.changedFiles["demo-shop-api:release/hid"] = listOf(GhChangedFile(".mcp.json"))
        val r = ready("hid", repo = "demo-shop", issues = listOf(1, 3))
        val dto = await(r.id, "looked at") { it.toDto().headReview != null }.toDto()
        assertEquals(listOf("demo-shop-api/.mcp.json"), dto.headReview!!.protectedPaths)
        assertEquals(emptyList(), dto.forViewer { it != "demo-shop-api" }.headReview!!.protectedPaths)
    }
}
