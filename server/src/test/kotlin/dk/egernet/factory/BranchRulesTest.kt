package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.CheckItem
import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.github.GhBranchRules
import dk.egernet.factory.github.GhCheckRun
import dk.egernet.factory.github.GhCombinedStatus
import dk.egernet.factory.github.GhCommitStatus
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.HttpGitHub
import dk.egernet.factory.github.MergeRefusal
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * GitHub's rules on a target branch and its refusals of a merge (issue #145; docs/ARCHITECTURE.md §6 "Checks", "GitHub
 * refuses the merge"): the refusal classifier, [ChecksSummary.of] with rules, and the HTTP client's rules and errors.
 */
class BranchRulesTest {
    // ------------------------------------------------------------ the refusal classifier

    private val issueMessage = "GitHub merge pull request failed: 405 Repository rule violations found\n\n9 of 11 required status checks " +
        "have not succeeded: 4 expected.\n\n"

    @Test
    fun `the issue's 405 is explained on one line with its counts`() {
        val c = MergeRefusal.classify(issueMessage, "main", "#144")
        assertEquals(MergeRefusal.Kind.REQUIRED_CHECKS, c.kind)
        assertEquals("GitHub's rules on `main` require 11 status checks; 9 have not succeeded yet (4 have not reported).", c.text)
        assertEquals("Repository rule violations found 9 of 11 required status checks have not succeeded: 4 expected.", c.cleaned)
    }

    @Test
    fun `literal backslash-n sequences are collapsed like real newlines`() {
        val literal = issueMessage.replace("\n", "\\n")
        val c = MergeRefusal.classify(literal, "main", "#144")
        assertEquals(MergeRefusal.Kind.REQUIRED_CHECKS, c.kind)
        assertFalse(c.text.contains("\\n") || c.cleaned.contains("\\n"), c.cleaned)
        assertEquals(MergeRefusal.classify(issueMessage, "main", "#144").text, c.text)
    }

    @Test
    fun `required checks without counts, reviews, other rules and plain messages`() {
        assertEquals(
            "GitHub's rules on `main` require status checks that have not succeeded yet.",
            MergeRefusal.classify("GitHub merge pull request failed: 405 Required status check \"build\" is expected.", "main", "#1").text,
        )
        val review = MergeRefusal.classify(
            "GitHub merge pull request failed: 405 At least 1 approving review is required by reviewers with write access.", "main", "#2",
        )
        assertEquals(MergeRefusal.Kind.REVIEW, review.kind)
        assertEquals(
            "GitHub's rules on `main` require an approving review of pull request #2. Ask a reviewer to approve it on GitHub, then approve again.",
            review.text,
        )
        val rule = MergeRefusal.classify("GitHub merge pull request failed: 405 Repository rule violations found\n\nCommits must have verified signatures.", "dev", "#3")
        assertEquals(MergeRefusal.Kind.RULE, rule.kind)
        assertEquals(
            "GitHub's rules on `dev` refused the merge of pull request #3: Repository rule violations found Commits must have verified " +
                "signatures. Ask a repository admin.",
            rule.text,
        )
        val plain = MergeRefusal.classify("GitHub merge pull request failed: 405 Base branch was modified. Review and try the merge again.", "main", "#4")
        assertEquals(MergeRefusal.Kind.OTHER, plain.kind, "not a missing review")
        assertEquals("Merging pull request #4 failed: Base branch was modified. Review and try the merge again.", plain.text)
    }

    // ------------------------------------------------------------ ChecksSummary.of with rules

    private val noStatus = GhCombinedStatus("pending", 0, emptyList())

    @Test
    fun `a required check that has not reported is pending and expected, and counted`() {
        val rules = GhBranchRules(setOf("Server", "Frontend"))
        val s = ChecksSummary.of(
            GhCombinedStatus("success", 1, listOf(GhCommitStatus("Frontend", "success"))), listOf(GhCheckRun("lint", "completed", "success")),
            rules = rules,
        )
        assertEquals("pending", s.state)
        assertEquals(listOf(CheckItem("Server", required = true, expected = true)), s.pending)
        assertEquals(2, s.passed)
        assertEquals(3, s.total)
        assertTrue(s.byRules)
        assertEquals("Pending: Server (not reported yet)", s.detail)
        // Without rules the same commit is green.
        assertEquals("passed", ChecksSummary.of(GhCombinedStatus("success", 1, listOf(GhCommitStatus("Frontend", "success"))), emptyList()).state)
        // A commit with nothing but a missing required check is pending, never none.
        assertEquals("pending", ChecksSummary.of(noStatus, emptyList(), rules = GhBranchRules(setOf("x"))).state)
    }

    @Test
    fun `failing and pending checks the rules require are marked, others are not`() {
        val rules = GhBranchRules(setOf("build", "ci/lint"))
        val s = ChecksSummary.of(
            GhCombinedStatus("failure", 2, listOf(GhCommitStatus("ci/lint", "failure"), GhCommitStatus("ci/docs", "failure"))),
            listOf(GhCheckRun("build", "in_progress")),
            rules = rules,
        )
        assertEquals("failed", s.state)
        assertEquals(listOf(true, false), s.failing.map { it.required })
        assertEquals(listOf(CheckItem("build", required = true)), s.pending)
        assertEquals(3, s.total)
        assertTrue(s.byRules)
        val notRequired = ChecksSummary.of(GhCombinedStatus("failure", 1, listOf(GhCommitStatus("ci/docs", "failure"))), emptyList(), rules = rules.copy(requiredChecks = setOf("ci/docs2")))
        assertFalse(notRequired.failing.single().required)
    }

    @Test
    fun `rules parse leniently, approvals count each user's latest review`() {
        val rules = GhBranchRules.parse(
            listOf(
                obj("""{"type":"required_status_checks","parameters":{"required_status_checks":[{"context":"Server"},{"context":"Web (e2e)","integration_id":1}]}}"""),
                obj("""{"type":"required_status_checks","parameters":{"required_status_checks":[{"context":"Server"},{"context":"Manual"}]}}"""),
                obj("""{"type":"pull_request","parameters":{"required_approving_review_count":1,"allowed_merge_methods":["merge","squash","rebase"]}}"""),
                obj("""{"type":"pull_request","parameters":{"required_approving_review_count":2,"allowed_merge_methods":["squash","rebase"]}}"""),
                obj("""{"type":"required_linear_history"}"""),
                obj("""{"type":"deletion"}"""),
                obj("""{"type":"pull_request","parameters":"odd"}"""),
            ),
        )
        assertEquals(setOf("Server", "Web (e2e)", "Manual"), rules.requiredChecks)
        assertEquals(2, rules.requiredApprovals)
        assertEquals(setOf("squash", "rebase"), rules.allowedMergeMethods)
        assertTrue(rules.linearHistory)
        assertFalse(rules.allows("merge"))
        assertTrue(rules.allows("rebase"))
        assertFalse(rules.mergeQueue)
        assertTrue(GhBranchRules.parse(listOf(obj("""{"type":"merge_queue","parameters":{}}"""))).mergeQueue)
        assertEquals(
            1,
            GhBranchRules.approvals(
                listOf("ann" to "APPROVED", "bob" to "APPROVED", "bob" to "CHANGES_REQUESTED", "cid" to "COMMENTED", "dan" to "APPROVED", "dan" to "DISMISSED", "ann" to "COMMENTED"),
            ),
        )
    }

    private fun obj(s: String) = AppJson.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject

    // ------------------------------------------------------------ HTTP

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val path = ex.requestURI.path
            val (status, out) = when {
                path == "/repos/acme/app/rules/branches/main" ->
                    200 to """[{"type":"required_status_checks","ruleset_id":7,"parameters":{"strict_required_status_checks_policy":false,"required_status_checks":[{"context":"Server"},{"context":"Packaging"}]}},{"type":"pull_request","parameters":{"required_approving_review_count":1}}]"""
                path == "/repos/acme/app/rules/branches/release/1.0" -> 404 to """{"message":"Not Found"}"""
                path == "/repos/acme/free/rules/branches/main" ->
                    403 to """{"message":"Upgrade to GitHub Pro or make this repository public to enable this feature.","status":"403"}"""
                path == "/repos/acme/closed/rules/branches/main" ->
                    403 to """{"message":"Resource not accessible by personal access token","status":"403"}"""
                path == "/repos/acme/app/pulls/5/reviews" ->
                    200 to """[{"user":{"login":"ann"},"state":"APPROVED"},{"user":{"login":"bob"},"state":"COMMENTED"}]"""
                path == "/repos/acme/app/pulls/5/merge" ->
                    405 to """{"message":"Repository rule violations found\n\n9 of 11 required status checks have not succeeded: 4 expected.\n\n","documentation_url":"https://docs.github.com"}"""
                else -> 200 to "{}"
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val client = HttpGitHub("http://127.0.0.1:${server.address.port}", "https://github.com").client("t")

    @AfterTest fun tearDown() = server.stop(0)

    @Test
    fun `the client reads a ruleset answer, no rules on 404, and approving reviews`() {
        val rules = client.branchRules("acme", "app", "main")
        assertEquals(setOf("Server", "Packaging"), rules.requiredChecks)
        assertEquals(1, rules.requiredApprovals)
        assertNull(rules.allowedMergeMethods)
        assertEquals(GhBranchRules.NONE, client.branchRules("acme", "app", "release/1.0"))
        assertEquals(1, client.approvingReviews("acme", "app", 5))
    }

    @Test
    fun `a private repository on a plan without rules has none, and any other 403 is a refusal`() {
        assertEquals(GhBranchRules.NONE, client.branchRules("acme", "free", "main"))
        assertEquals(403, assertFailsWith<GitHubException> { client.branchRules("acme", "closed", "main") }.status)
    }

    @Test
    fun `an error body's newlines are decoded, not kept as backslash-n`() {
        val e = assertFailsWith<GitHubException> { client.mergePull("acme", "app", 5, "rebase", null, null) }
        assertEquals(405, e.status)
        assertFalse(e.message!!.contains("\\n"), e.message)
        assertTrue(e.message!!.startsWith("GitHub merge pull request failed: 405 Repository rule violations found\n\n9 of 11"), e.message)
    }
}
