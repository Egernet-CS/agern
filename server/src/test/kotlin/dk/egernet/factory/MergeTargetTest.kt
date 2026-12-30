package dk.egernet.factory

import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.github.GhChangedFile
import dk.egernet.factory.pipeline.ProtectedPaths
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an approval covers (docs/ARCHITECTURE.md §6 "What an approval covers"): one commit into one base branch. */
class MergeTargetTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")

    @AfterTest fun tearDown() = world.close()

    /** Called on the approver's thread before it answers, with the run's branch. */
    @Volatile private var beforeApproval: () -> Unit = {}

    init {
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo the thing.")
                "builder" -> p.result("Built it.")
                "approver" -> {
                    beforeApproval()
                    p.result(null, buildJsonObject { put("verdict", "APPROVE"); put("summary", "good") })
                }
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "fine"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
    }

    private fun policy(p: String) = s.projectSettings.put("demo-app", ProjectSettingsDto(mergePolicy = p), alice.id)
    private fun start(title: String): RunRecord =
        runBlocking { s.orchestrator.start(alice, "demo-app", gh.addIssue("demo-app", title, "body").number, null) }
    private fun ended(id: UUID) = world.awaitRun(id, setOf(RunStatus.MERGED, RunStatus.NEEDS_HUMAN, RunStatus.FAILED, RunStatus.CANCELLED))
    private fun headOf(run: RunRecord) = "sha-${run.branch}-${gh.commitsOf("demo-app", run.branch!!).size}"
    private fun approve(id: UUID, sha: String? = null, base: String? = null) = runBlocking { s.orchestrator.approve(alice, id, headSha = sha, base = base) }
    private fun code(block: () -> Unit) = assertFailsWith<ApiException> { block() }.let { it.status.value to it.code }

    /** A finished run whose reviewers passed and that waits for its owner (policy `owner_approves`). */
    private fun waiting(title: String): RunRecord {
        policy(MergePolicy.OWNER_APPROVES)
        return ended(start(title).id).also { assertEquals(RunStatus.NEEDS_HUMAN, it.status, it.error) }
    }

    private fun notMerged(run: RunRecord) {
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!) - refusedMerges)
        assertFalse(gh.commitsOf("demo-app", "main").any { it.contains(run.issueTitle) })
    }
    private var refusedMerges = 0

    @Test
    fun `the run page's target is what the reviewers looked at, and approving it merges exactly that commit`() {
        val run = waiting("Plain")
        val t = s.runs.toDto(run).mergeTarget!!
        assertEquals(RunMergeTargetDto(headOf(run), "main", reviewed = true, protectedPaths = emptyList()), t)
        val merged = approve(run.id, t.headSha, t.base)
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        assertEquals(t.headSha, gh.squashMergeShas[run.prNumber!!])
    }

    @Test
    fun `an approval without a named commit never covers a commit Agern has not reviewed`() {
        val run = waiting("Unreviewed")
        val seen = headOf(run)
        gh.addCommit("demo-app", run.branch!!, "pushed later")
        assertEquals(409 to "approval_target_unreviewed", code { approve(run.id) })
        assertEquals(409 to "approval_target_changed", code { approve(run.id, seen, "main") })
        notMerged(run)
        // The owner may approve the new commit once the run page has shown it as not reviewed.
        val t = s.runs.get(run.id)!!.mergeTarget!!
        assertEquals(headOf(run) to false, t.headSha to t.reviewed)
        assertEquals(RunStatus.MERGED, approve(run.id, t.headSha, t.base).status)
        assertEquals(t.headSha, gh.squashMergeShas[run.prNumber!!])
    }

    @Test
    fun `a pull request whose base branch changed is not merged, before or after the approval`() {
        val run = waiting("Retargeted")
        gh.setPullBase(run.prNumber!!, "develop")
        assertEquals(409 to "pull_request_wrong_base", code { approve(run.id) })
        assertEquals(409 to "pull_request_wrong_base", code { approve(run.id, headOf(run), "develop") })
        notMerged(run)

        // Changed between the check and the merge: the last read before the merge sees it.
        gh.setPullBase(run.prNumber, "main")
        val reads = gh.pullReads.get()
        gh.beforePullRead = { n -> if (n == reads + 2) gh.setPullBase(run.prNumber, "develop") }
        val after = approve(run.id)
        gh.beforePullRead = null
        assertEquals(RunStatus.NEEDS_HUMAN, after.status)
        assertTrue("now merges into `develop`, but the approval was for `main`" in after.error!!, after.error)
        assertTrue("now merges into `develop`" in after.mergeTarget!!.lapsed!!)
        notMerged(run)
    }

    @Test
    fun `the approver's own approval covers only the commit and base its reviewers looked at`() {
        policy(MergePolicy.AUTOMATIC)
        for (change in listOf("head", "base")) {
            lateinit var run: RunRecord
            beforeApproval = {
                val r = s.runs.get(run.id)!!
                if (change == "head") gh.addCommit("demo-app", r.branch!!, "slipped in") else gh.setPullBase(r.prNumber!!, "develop")
            }
            run = start("Moved $change")
            val done = ended(run.id)
            assertEquals(RunStatus.NEEDS_HUMAN, done.status)
            assertTrue((if (change == "head") "has a new commit" else "now merges into `develop`") in done.error!!, done.error)
            assertNotNull(done.mergeTarget!!.lapsed)
            assertNull(done.approvedSha)
            notMerged(done)
        }
    }

    @Test
    fun `a head that moves between the check and the merge is not merged and ends the approval`() {
        val run = waiting("Race")
        gh.beforeMerge = { repo, _ ->
            gh.beforeMerge = null
            refusedMerges++
            gh.addCommit(repo, run.branch!!, "pushed in the last moment")
        }
        val after = approve(run.id)
        assertEquals(RunStatus.NEEDS_HUMAN, after.status)
        assertTrue("has a new commit" in after.error!!, after.error)
        assertEquals(headOf(run), after.mergeTarget!!.headSha)
        assertFalse(after.mergeTarget!!.reviewed)
        assertNull(after.approvedSha)
        notMerged(run)
        // No dead end: the new commit can be approved, and then merges.
        assertEquals(RunStatus.MERGED, approve(run.id, headOf(run), "main").status)
    }

    @Test
    fun `an approval from before targets were recorded does not merge`() {
        val run = waiting("Old approval")
        s.db.update("UPDATE runs SET merge_target = NULL, gate_sha = NULL, gate_base = NULL WHERE id = ?", run.id)
        // Read again from GitHub: shown, but not as reviewed.
        assertEquals(409 to "approval_target_unreviewed", code { approve(run.id) })
        assertEquals(RunStatus.MERGED, approve(run.id, headOf(run), "main").status)
    }

    @Test
    fun `merge anyway is refused for a changed base branch`() {
        policy(MergePolicy.AUTOMATIC)
        beforeApproval = { s.runs.list("demo-app", activeOnly = true).forEach { gh.setCheckRun("demo-app", it.branch!!, "build", "completed", "failure") } }
        val run = ended(start("Anyway").id)
        assertEquals(FailureKind.CHECKS, run.failureKind)
        gh.setPullBase(run.prNumber!!, "develop")
        assertEquals(409 to "pull_request_wrong_base", code { runBlocking { s.orchestrator.mergeAnyway(alice, run.id, headOf(run)) } })
        gh.setPullBase(run.prNumber, "main")
        // Changed right after the owner's click.
        val reads = gh.pullReads.get()
        gh.beforePullRead = { n -> if (n == reads + 1) gh.setPullBase(run.prNumber, "develop") }
        val after = runBlocking { s.orchestrator.mergeAnyway(alice, run.id, headOf(run)) }
        gh.beforePullRead = null
        assertEquals(RunStatus.NEEDS_HUMAN, after.status)
        notMerged(run)
    }

    // ------------------------------------------------------------ protected files (§6 "Protected files")

    /** Policy `automatic`: a run whose branch changes [files]. */
    private fun automatic(title: String, vararg files: GhChangedFile): RunRecord {
        policy(MergePolicy.AUTOMATIC)
        beforeApproval = { s.runs.list("demo-app", activeOnly = true).forEach { gh.changedFiles.putIfAbsent("demo-app:${it.branch}", files.toList()) } }
        return ended(start(title).id)
    }

    @Test
    fun `a commit that changes protected files waits for a person whatever the policy`() {
        val files = mapOf(
            "changed" to GhChangedFile(".github/workflows/ci.yml"),
            "deleted" to GhChangedFile("docs/CODEOWNERS", "removed"),
            "renamed away" to GhChangedFile("notes.txt", "renamed", "app/.claude/settings.json"),
            "renamed to" to GhChangedFile(".mcp.json", "renamed", "notes.json"),
        )
        for ((title, f) in files) {
            val run = automatic(title, GhChangedFile("src/App.kt"), f)
            assertEquals(RunStatus.NEEDS_HUMAN, run.status, title)
            val path = listOf(f.filename, f.previousFilename).filterNotNull().single { ProtectedPaths.matches(it) }
            assertTrue("changes protected files: `$path`" in run.error!!, run.error)
            assertEquals(listOf(path), run.mergeTarget!!.protectedPaths)
            notMerged(run)
        }
        // The person's approval names the commit; a later commit needs a new one.
        val run = s.runs.list("demo-app", activeOnly = false).first { it.issueTitle == "changed" }
        gh.addCommit("demo-app", run.branch!!, "one more")
        assertEquals(409 to "approval_target_changed", code { approve(run.id, run.mergeTarget!!.headSha, "main") })
        val t = s.runs.get(run.id)!!.mergeTarget!!
        assertEquals(listOf(".github/workflows/ci.yml"), t.protectedPaths)
        assertEquals(RunStatus.MERGED, approve(run.id, t.headSha, "main").status)
    }

    @Test
    fun `a file list that cannot be read completely counts as protected`() {
        gh.filesIncomplete = true
        val cut = automatic("Too many files", GhChangedFile("src/App.kt"))
        assertEquals(RunStatus.NEEDS_HUMAN, cut.status)
        assertTrue("GitHub did not list every file" in cut.error!!, cut.error)
        notMerged(cut)
        gh.filesIncomplete = false
        gh.compareFailure = 502
        val unread = automatic("Not readable", GhChangedFile("src/App.kt"))
        assertEquals(RunStatus.NEEDS_HUMAN, unread.status)
        assertNotNull(unread.mergeTarget!!.protectedError)
        notMerged(unread)
        gh.compareFailure = null
        assertEquals(RunStatus.MERGED, automatic("Harmless", GhChangedFile("src/App.kt")).status)
    }

    @Test
    fun `protected paths are matched at any depth and in any letter case`() {
        for (p in listOf(
            ".github/workflows/a.yml", ".GitHub/Workflows/a.yml", ".github/actions/x/action.yml", ".agern/sandbox.yml", "a/b/.claude/x", ".claude",
            "sub/CLAUDE.md", "Agents.md", ".mcp.json", ".gitmodules", "CODEOWNERS", ".github/CODEOWNERS", "docs/codeowners", "./.agern/x",
        )) assertTrue(ProtectedPaths.matches(p), p)
        for (p in listOf("src/App.kt", ".github/ISSUE_TEMPLATE/a.md", "workflows/a.yml", "claude.mdx", "x.agern/a", "gitmodules", "")) {
            assertFalse(ProtectedPaths.matches(p), p)
        }
    }
}
