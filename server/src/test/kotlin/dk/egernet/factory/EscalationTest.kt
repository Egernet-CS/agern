package dk.egernet.factory

import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.pipeline.Verdicts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Structured approver escalations and reviewer verdicts (docs/ARCHITECTURE.md §6 "Verdicts", "Escalation blockers"),
 * with the fake launcher and fake GitHub.
 */
class EscalationTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")
    private val bob = world.user("bob")
    private val root = world.user("root", admin = true)

    @AfterTest fun tearDown() = world.close()

    init {
        world.git.deleteWorktrees = true
    }

    private val structured = buildJsonObject {
        put("verdict", "ESCALATE"); put("summary", "Two reasons to look.")
        put("headline", "Tests did not run; a decision is needed.")
        putJsonArray("blockers") {
            addJsonObject {
                put("title", "Tests did not run"); put("why", "initdb fails"); put("resolve", "Run them")
                putJsonArray("commands") { add(kotlinx.serialization.json.JsonPrimitive("./gradlew build")) }
            }
            addJsonObject { put("title", "New capability"); put("why", "writes to GitHub"); put("resolve", "Confirm it"); put("decision", true) }
        }
        putJsonArray("evidence") { add(kotlinx.serialization.json.JsonPrimitive("HttpTest: 4 of 4 passed")) }
        putJsonArray("notes") { add(kotlinx.serialization.json.JsonPrimitive("Focus after an error")) }
    }

    /** Reviewer prompts by round (0: build). */
    private val reviewPrompts = CopyOnWriteArrayList<String>()

    /** [approver]: the approver's answer; [reviewChanges]: reviewers answer CHANGES (structured) in the build round. */
    private fun script(approver: JsonObject = structured, reviewChanges: Boolean = false) {
        world.launcher.stage = { p ->
            p.init()
            val prompt = p.spec.prompt.orEmpty()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo the thing.")
                "builder" -> p.result("Built it.")
                "approver" -> p.result(null, approver)
                else -> {
                    reviewPrompts += prompt
                    val fixRound = "after fix round" in prompt
                    p.result(null, buildJsonObject {
                        put("verdict", if (reviewChanges && !fixRound) "CHANGES" else "PASS"); put("summary", "s")
                        put("headline", "Plain words."); putJsonArray("checked") { add(kotlinx.serialization.json.JsonPrimitive("routes")) }
                        put("findings", buildJsonArray {
                            if (reviewChanges) addJsonObject {
                                put("severity", if (fixRound) "minor" else "major"); put("file", "a.kt"); put("line", 3)
                                put("problem", "The problem."); put("impact", "It matters."); put("fix", "Fix it.")
                                if (fixRound) put("previous", 1)
                            }
                        })
                    })
                }
            }
            p.exit(0)
        }
    }

    private fun policy(p: String) = s.projectSettings.put("demo-app", ProjectSettingsDto(p, emptyList(), emptyList()), root.id)
    private fun start(issue: Int = 1, by: UserRecord = alice, repo: String = "demo-app") = runBlocking { s.orchestrator.start(by, repo, issue, null) }
    private fun finished(run: RunRecord) = world.awaitRun(run.id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN)
    private fun code(block: suspend () -> Unit): Pair<Int, String> = assertFailsWith<ApiException> { runBlocking { block() } }.let { it.status.value to it.code }
    private fun comments(n: Int, repo: String = "demo-app") = gh.repos.getValue(repo).comments[n].orEmpty().mapNotNull { it.body }
    private fun set(user: UserRecord, run: RunRecord, n: Int, state: String, note: String? = null) =
        runBlocking { s.factory.setRunBlocker(user, run.id, n, state, note) }

    private val block = "**Blockers**\n" +
        "1. **Tests did not run** — initdb fails\n   To resolve: Run them\n   ```sh\n   ./gradlew build\n   ```\n" +
        "2. **New capability** (decision) — writes to GitHub\n   To resolve: Confirm it\n\n" +
        "**Evidence**\n- HttpTest: 4 of 4 passed\n\n**Minor notes**\n- Focus after an error"

    @Test
    fun `a structured escalation is stored, sets the headline error and posts the blockers on the issue and the pull request`() {
        script()
        val run = finished(start())
        assertEquals(RunStatus.NEEDS_HUMAN, run.status, run.error)
        assertEquals("The approver escalated: Tests did not run; a decision is needed.", run.error)
        val dto = s.runs.toDto(run)
        val e = assertNotNull(dto.escalation)
        assertEquals("Tests did not run; a decision is needed.", e.headline)
        assertEquals(listOf("Tests did not run", "New capability"), e.blockers.map { it.title })
        assertTrue(e.blockers.all { it.state == BlockerState.OPEN })
        val approver = dto.stages.single { it.role == "approver" }
        assertEquals("Tests did not run; a decision is needed.", approver.headline)
        assertEquals(listOf("HttpTest: 4 of 4 passed"), approver.evidence)
        assertEquals(listOf("Focus after an error"), approver.notes)
        val first = "**Agern: needs a human.** The approver escalated: Tests did not run; a decision is needed."
        val issueComment = comments(1).last()
        assertTrue(issueComment.startsWith("$first\n\n$block\n\nPull request: ${run.prUrl}\n\n"), issueComment)
        assertEquals("$first\n\n$block", comments(run.prNumber!!).single { it.startsWith("**Agern: needs a human.**") })
        // The advisor's context lists the blockers.
        val ctx = runBlocking { s.orchestrator.advisorLaunch(s.sessions.create("demo-app", ADVISOR_KIND, "m", SessionStatus.IDLE, alice.id, "a", run.id, null, 1), alice) }.context
        assertTrue(ctx.contains("Headline: Tests did not run; a decision is needed.\n"), ctx)
        assertTrue(ctx.contains("1. [open] Tests did not run — initdb fails; to resolve: Run them; commands: `./gradlew build`\n"), ctx)
        assertTrue(ctx.contains("2. [open] New capability — writes to GitHub; to resolve: Confirm it\n"), ctx)
    }

    @Test
    fun `an unstructured escalation comments exactly as before and nothing on the pull request`() {
        script(buildJsonObject { put("verdict", "ESCALATE"); put("summary", "Unsure about it.") })
        val run = finished(start())
        assertEquals("The approver escalated: Unsure about it.", run.error)
        assertNull(s.runs.toDto(run).escalation)
        assertEquals(
            "**Agern: needs a human.** The approver escalated: Unsure about it.\n\nPull request: ${run.prUrl}\n\n" +
                "The run owner (@alice) can merge it with `/factory approve ${run.id}` in the Agern chat or the Approve button on the run page.",
            comments(1).last(),
        )
        assertTrue(comments(run.prNumber!!).none { it.startsWith("**Agern: needs a human.**") })
    }

    @Test
    fun `policy github posts the structured ready comment on the issue and the pull request`() {
        policy(MergePolicy.GITHUB)
        script()
        val run = finished(start())
        assertEquals(RunStatus.READY, run.status)
        val text = comments(1).single { it.startsWith("**Agern: ready for review.**") }
        assertTrue(text.contains("Approver's assessment (ESCALATE): Tests did not run; a decision is needed.\n\n"), text)
        assertTrue(text.endsWith("\n\n$block"), text)
        assertEquals(text, comments(run.prNumber!!).single { it.startsWith("**Agern: ready for review.**") })
        assertNotNull(s.runs.get(run.id)!!.escalation)
    }

    @Test
    fun `an approval under owner_approves stores no escalation`() {
        policy(MergePolicy.OWNER_APPROVES)
        script(buildJsonObject { put("verdict", "APPROVE"); put("summary", "Fine."); put("headline", "Merge it.") })
        val run = finished(start())
        assertEquals(RunStatus.NEEDS_HUMAN, run.status)
        assertNull(run.escalation)
        assertEquals("The approver recommends merging: Fine. This project requires the run owner's approval before every merge.", run.error)
        assertEquals("Merge it.", s.runs.toDto(run).stages.single { it.role == "approver" }.headline)
    }

    @Test
    fun `the owner resolves, confirms and reopens blockers`() {
        script()
        val run = finished(start())
        val r1 = set(alice, run, 1, "resolved", "  ran it  ")
        val b1 = r1.escalation!!.blockers[0]
        assertEquals(BlockerState.RESOLVED, b1.state)
        assertEquals("ran it", b1.note)
        assertEquals("alice", b1.by)
        assertNotNull(b1.at)
        assertEquals(422 to "decision_required", code { s.factory.setRunBlocker(alice, run.id, 2, "resolved", "   ") })
        assertEquals(422 to "decision_required", code { s.factory.setRunBlocker(alice, run.id, 2, "resolved", null) })
        val r2 = set(alice, run, 2, "resolved", "Intended.")
        assertEquals(BlockerState.CONFIRMED, r2.escalation!!.blockers[1].state)
        assertEquals("Intended.", r2.escalation!!.blockers[1].note)
        val r3 = set(alice, run, 1, "open")
        assertEquals(BlockerState.OPEN, r3.escalation!!.blockers[0].state)
        assertNull(r3.escalation!!.blockers[0].note)
        assertEquals("alice", r3.escalation!!.blockers[0].by)
        assertEquals(400 to "bad_request", code { s.factory.setRunBlocker(alice, run.id, 1, "done", null) })
        assertEquals(400 to "bad_request", code { s.factory.setRunBlocker(alice, run.id, 1, "resolved", "x".repeat(2001)) })
        set(alice, run, 1, "resolved", "x".repeat(2000))
    }

    @Test
    fun `blocker routes refuse in order - 404, 403 including admins, run_not_waiting, blocker_not_found`() {
        script()
        val run = finished(start())
        val lab = finished(start(issue = gh.addIssue("private-lab", "Lab", "x").number, repo = "private-lab"))
        assertEquals(404 to "not_found", code { s.factory.setRunBlocker(bob, lab.id, 9, "resolved", null) })
        assertEquals(403 to "forbidden", code { s.factory.setRunBlocker(bob, run.id, 9, "resolved", null) })
        assertEquals(403 to "forbidden", code { s.factory.setRunBlocker(root, run.id, 1, "resolved", null) })
        assertEquals(403 to "forbidden", code { s.factory.startRunBlockerCheck(root, run.id, 1) })
        assertEquals(403 to "forbidden", code { s.factory.stopRunBlockerCheck(root, run.id, 1) })
        assertEquals(404 to "blocker_not_found", code { s.factory.setRunBlocker(alice, run.id, 3, "resolved", null) })
        assertEquals(404 to "blocker_not_found", code { s.factory.setRunBlocker(alice, run.id, 0, "resolved", null) })
        // No sandbox on this server.
        assertEquals(409 to "sandbox_unavailable", code { s.factory.startRunBlockerCheck(alice, run.id, 1) })
        assertEquals(409 to "blocker_has_no_commands", code { s.factory.startRunBlockerCheck(alice, run.id, 2) })
        assertEquals(409 to "check_not_running", code { s.factory.stopRunBlockerCheck(alice, run.id, 1) })
        runBlocking { s.orchestrator.cancel(alice, run.id) }
        assertEquals(409 to "run_not_waiting", code { s.factory.setRunBlocker(alice, run.id, 9, "resolved", null) })
    }

    @Test
    fun `an approval with open and resolved blockers merges and lists them on the pull request once`() {
        script()
        val run = finished(start())
        set(alice, run, 2, "resolved", "Intended.")
        val merged = runBlocking { s.orchestrator.approve(alice, run.id) }
        assertEquals(RunStatus.MERGED, merged.status)
        val text = comments(run.prNumber!!).filter { it.startsWith("**Agern:** merged with the approval") }
        assertEquals(
            listOf(
                "**Agern:** merged with the approval of @alice after the approver escalated. Blockers:\n" +
                    "1. ⚠️ **Tests did not run** — open when merged\n" +
                    "2. ✅ **New capability** — decision confirmed by @alice: Intended.",
            ),
            text,
        )
        // The record stays on the merged run.
        assertEquals(BlockerState.CONFIRMED, s.runs.toDto(s.runs.get(run.id)!!).escalation!!.blockers[1].state)
    }

    @Test
    fun `a fix-round review prompt lists the role's previous findings and the reference is stored`() {
        script(buildJsonObject { put("verdict", "APPROVE"); put("summary", "ok") }, reviewChanges = true)
        val run = finished(start())
        assertEquals(RunStatus.MERGED, run.status, run.error)
        val build = reviewPrompts.filter { "after fix round" !in it }
        assertTrue(build.none { "<your_previous_findings>" in it })
        val fix = reviewPrompts.first { "after fix round 1" in it }
        assertTrue(fix.contains("<your_previous_findings>\n1. [major] a.kt:3 — The problem.\n</your_previous_findings>\n"), fix)
        assertTrue(fix.contains("set `previous` to its number"), fix)
        val stages = s.runs.toDto(run).stages.filter { it.role == "code" }
        assertEquals(listOf(null, 1), stages.map { it.findings.single().previous })
        assertEquals("Plain words.", stages[0].headline)
        assertEquals(listOf("routes"), stages[0].checked)
        assertEquals(Verdicts.diffAnchor("a.kt"), stages[0].findings.single().diffAnchor)
        // The builder's fix prompt gets the finding line with its line number and the headline.
        val builderFix = world.launcher.byRole("builder").last().spec.prompt!!
        assertTrue(builderFix.contains("### Reviewer: code — CHANGES\nPlain words.\ns\n- [major] a.kt:3: The problem."), builderFix)
    }
}


