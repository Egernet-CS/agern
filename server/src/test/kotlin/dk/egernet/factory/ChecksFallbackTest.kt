package dk.egernet.factory

import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.github.FakeGitHub
import dk.egernet.factory.github.GhBranchRules
import dk.egernet.factory.github.GhCheckRun
import dk.egernet.factory.github.GhWorkflowRun
import dk.egernet.factory.github.GitHubException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [ChecksSummary.read] when GitHub refuses the check runs: the Actions API (docs/ARCHITECTURE.md §6 "Releasing" › Checks). */
class ChecksFallbackTest {
    private val gh = FakeGitHub("test-org").apply { addRepo("demo-app") }
    private val c = gh.client("fake-alice")
    private val sha = "sha-feature-1"

    private fun read(base: String? = null) = ChecksSummary.read(c, "test-org", "demo-app", sha, base = base)

    private fun greenCi() {
        gh.setWorkflowRun("demo-app", "feature", "CI", "completed", "success")
        gh.setWorkflowJob("demo-app", "feature", "CI", "build", "completed", "success")
        gh.setWorkflowJob("demo-app", "feature", "CI", "test (17)", "completed", "success")
    }

    @Test
    fun `a refused check runs read is answered through the Actions API`() {
        greenCi()
        gh.setStatus("demo-app", "feature", "ci/lint", "success")
        gh.checkRunsFailure = 403
        val s = read()
        assertTrue(s.viaActions)
        assertEquals("passed", s.state)
        assertEquals(4, s.passed) // two jobs, the workflow run and the status
        assertEquals("4 checks passed" + ChecksSummary.VIA_ACTIONS_NOTE, s.detail)

        gh.setWorkflowJob("demo-app", "feature", "CI", "test (17)", "completed", "failure", url = "https://example.com/job")
        val failed = read()
        assertEquals("failed", failed.state)
        assertEquals(listOf(dk.egernet.factory.github.CheckItem("test (17)", "https://example.com/job", "failure")), failed.failing)
        assertTrue(failed.detail.startsWith("Failed: test (17)"), failed.detail)
        assertTrue(failed.detail.endsWith(ChecksSummary.VIA_ACTIONS_NOTE), failed.detail)

        // Without checks at all the note is still there.
        gh.workflowRunsByBranch.clear()
        gh.statuses.clear()
        assertEquals("No checks" + ChecksSummary.VIA_ACTIONS_NOTE, read().detail)
    }

    @Test
    fun `a summary read normally has neither the flag nor the note`() {
        greenCi()
        gh.setCheckRun("demo-app", "feature", "build", "completed", "success")
        val s = read()
        assertFalse(s.viaActions)
        assertFalse(s.detail.contains("Actions API"), s.detail)
        assertTrue(gh.workflowJobReads.isEmpty())
    }

    @Test
    fun `a required check is matched by job name`() {
        greenCi()
        gh.setRules("demo-app", "main", GhBranchRules(requiredChecks = setOf("build")))
        gh.checkRunsFailure = 403
        val s = read(base = "main")
        assertEquals("passed", s.state, s.detail)
        assertFalse(s.byRules)

        gh.setRules("demo-app", "main", GhBranchRules(requiredChecks = setOf("deploy")))
        val missing = read(base = "main")
        assertEquals("pending", missing.state)
        assertTrue(missing.pending.single().expected)
    }

    @Test
    fun `only the latest run per workflow and event has its jobs read`() {
        gh.workflowRunsByBranch.getOrPut("demo-app:feature") { java.util.concurrent.ConcurrentHashMap() }["CI (old)"] =
            GhWorkflowRun(1, "CI", "CI".hashCode().toLong(), "pull_request", "completed", "failure")
        gh.workflowJobsByRun[1L] = java.util.concurrent.ConcurrentHashMap(mapOf("build" to GhCheckRun("build", "completed", "failure")))
        greenCi()
        gh.checkRunsFailure = 403
        assertEquals("passed", read().state)
        val latest = gh.workflowRunsByBranch["demo-app:feature"]!!["CI"]!!.id
        assertEquals(listOf(latest), gh.workflowJobReads.toList())
    }

    @Test
    fun `a refused workflow runs or jobs read throws in fallback mode`() {
        greenCi()
        gh.checkRunsFailure = 403
        gh.workflowJobsFailure = 403
        assertFailsWith<GitHubException> { read() }
        gh.workflowJobsFailure = null
        gh.workflowRunsFailure = 403
        val errors = mutableListOf<Exception>()
        assertFailsWith<GitHubException> { ChecksSummary.read(c, "test-org", "demo-app", sha) { errors += it } }
        assertTrue(errors.isEmpty(), "not passed to onWorkflowRunsError")
    }

    @Test
    fun `a remembered refusal skips the check runs`() {
        greenCi()
        gh.checkRunsFailure = 403
        repeat(3) { assertTrue(read().viaActions) }
        assertEquals(1, gh.checkRunReads.get())
        // Another token is asked again.
        assertTrue(ChecksSummary.read(gh.client("fake-bob"), "test-org", "demo-app", sha).viaActions)
        assertEquals(2, gh.checkRunReads.get())
        // Once forgotten (expired), the check runs are tried again and read normally.
        gh.checkRunsRefusals.clear()
        gh.checkRunsFailure = null
        assertFalse(read().viaActions)
        assertEquals(3, gh.checkRunReads.get())
    }

    @Test
    fun `other check runs failures throw and are not remembered`() {
        greenCi()
        for ((status, message) in listOf(404 to null, 401 to null, 403 to "API rate limit exceeded for user ID 1.", 502 to null)) {
            gh.checkRunsFailure = status
            gh.checkRunsFailureMessage = message
            val e = assertFailsWith<GitHubException> { read() }
            assertEquals(status, e.status)
            assertFalse(c.checkRunsRefused("test-org", "demo-app"), "remembered after $status")
        }
        assertTrue(gh.workflowJobReads.isEmpty())
    }
}
