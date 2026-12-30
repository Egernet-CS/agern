package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.HttpGitHub
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [HttpGitHub] for review runs (docs/ARCHITECTURE.md §6 "Review runs") against a local HTTP server: a pull request's
 * draft flag, author and head repository are read, and a squash merge sends its commit message.
 */
class HttpGitHubPullFieldsTest {
    private data class Seen(val method: String, val path: String, val body: String)
    private val seen = java.util.concurrent.CopyOnWriteArrayList<Seen>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val path = ex.requestURI.rawPath
            seen += Seen(ex.requestMethod, path + (ex.requestURI.rawQuery?.let { "?$it" } ?: ""), body)
            val (status, out) = when {
                ex.requestMethod == "GET" && path == "/repos/acme/app/pulls/7" -> 200 to """{"number":7,"html_url":"https://github.com/acme/app/pull/7",
                    "state":"open","draft":true,"user":{"login":"carol"},"title":"Add x","body":"Fixes #3",
                    "head":{"ref":"feature/x","sha":"${"a".repeat(40)}","repo":{"full_name":"carol/app"}},
                    "base":{"ref":"main","sha":"${"b".repeat(40)}","repo":{"full_name":"acme/app"}}}"""
                // An old-style answer: no draft, no user, a head whose repository is gone.
                ex.requestMethod == "GET" && path == "/repos/acme/app/pulls/8" ->
                    200 to """{"number":8,"html_url":"https://github.com/acme/app/pull/8","head":{"ref":"x","sha":"c","repo":null}}"""
                ex.requestMethod == "PUT" && path == "/repos/acme/app/pulls/7/merge" -> 200 to """{"merged":true}"""
                // The listing by base branch (§6 "External pull requests"): `merged_at` instead of `merged`.
                ex.requestMethod == "GET" && path == "/repos/acme/app/pulls" -> 200 to """[
                    {"number":11,"html_url":"https://github.com/acme/app/pull/11","state":"closed","merged_at":"2026-01-02T03:04:05Z",
                     "title":"Merged one","draft":false,"user":{"login":"dana"},
                     "head":{"ref":"feature/a","sha":"${"d".repeat(40)}","repo":{"full_name":"acme/app"}},"base":{"ref":"release/1.0"}},
                    {"number":12,"html_url":"https://github.com/acme/app/pull/12","state":"open","merged_at":null,"title":"From a fork",
                     "draft":true,"user":{"login":"mallory"},"head":{"ref":"main","sha":"e","repo":{"full_name":"mallory/app"}},
                     "base":{"ref":"release/1.0"}},
                    {"number":13,"html_url":"https://github.com/acme/app/pull/13","state":"closed","title":"Gone fork",
                     "head":{"ref":"x","sha":"f","repo":null},"base":{"ref":"release/1.0"}}]"""
                // 150 commits on two pages, the files on the first; then a comparison with as many files as GitHub ever lists.
                path == "/repos/acme/app/compare/release%2F1.0...${"a".repeat(40)}" -> {
                    val second = ex.requestURI.rawQuery.contains("&page=2")
                    val commits = (if (second) 101..150 else 1..100).joinToString(",") { """{"sha":"c$it"}""" }
                    val files = if (second) "[]" else """[{"filename":"b.txt","status":"renamed","previous_filename":".github/workflows/a.yml"}]"""
                    200 to """{"status":"ahead","total_commits":150,"behind_by":2,"commits":[$commits],"files":$files}"""
                }
                path == "/repos/acme/app/compare/main...many" ->
                    200 to """{"total_commits":2,"commits":[${if ("&page=1" in ex.requestURI.rawQuery) """{"sha":"c1"}""" else ""}],"files":[${(1..300).joinToString(",") { """{"filename":"f$it"}""" }}]}"""
                else -> 404 to """{"message":"Not Found"}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val client = HttpGitHub("http://127.0.0.1:${server.address.port}", "https://github.com").client("ghp_SECRETtoken0123456789")

    @AfterTest fun tearDown() = server.stop(0)

    @Test
    fun `draft, author and head repository are decoded`() {
        val p = client.getPull("acme", "app", 7)!!
        assertTrue(p.draft)
        assertEquals("carol", p.user?.login)
        assertEquals("carol/app", p.head.repo?.fullName)
        assertEquals("acme/app", p.base.repo?.fullName)
        val old = client.getPull("acme", "app", 8)!!
        assertFalse(old.draft)
        assertNull(old.user)
        assertNull(old.head.repo)
    }

    @Test
    fun `a comparison reads every page of commits and says when GitHub did not list everything`() {
        val c = client.compare("acme", "app", "release/1.0", "a".repeat(40))
        assertEquals((1..150).map { "c$it" }, c.commits)
        assertTrue(c.commitsComplete && c.filesComplete)
        assertEquals(2, c.behindBy)
        assertEquals("b.txt" to ".github/workflows/a.yml", c.files.single().let { it.filename to it.previousFilename })
        val cut = client.compare("acme", "app", "main", "many")
        assertFalse(cut.commitsComplete)
        assertFalse(cut.filesComplete)
    }

    @Test
    fun `the listing by base branch decodes merged_at, drafts and fork heads`() {
        val list = client.listPulls("acme", "app", "release/1.0")
        assertEquals(listOf(11, 12, 13), list.map { it.number })
        assertTrue(list[0].merged)
        assertEquals("dana", list[0].user?.login)
        assertEquals("release/1.0", list[0].base.ref)
        assertFalse(list[1].merged)
        assertTrue(list[1].draft)
        assertEquals("mallory/app", list[1].head.repo?.fullName)
        assertFalse(list[2].merged)
        assertNull(list[2].head.repo)
        val q = seen.single { it.path.startsWith("/repos/acme/app/pulls?") }.path
        assertTrue(q.contains("base=release%2F1.0") && q.contains("state=all") && q.contains("per_page=100"), q)
    }

    @Test
    fun `a squash merge sends its commit message, and none without one`() {
        client.squashMerge("acme", "app", 7, "Add x (#7)", expectedHeadSha = "a".repeat(40), message = "Co-authored-by: Carol <c@example.com>")
        client.squashMerge("acme", "app", 7, "Add x (#7)")
        val (first, second) = seen.filter { it.method == "PUT" }
        val o = AppJson.parseToJsonElement(first.body).toString()
        assertTrue(o.contains("\"commit_message\":\"Co-authored-by: Carol <c@example.com>\""), o)
        assertTrue(o.contains("\"commit_title\":\"Add x (#7)\"") && o.contains("\"sha\":\"${"a".repeat(40)}\""), o)
        assertFalse(second.body.contains("commit_message"), second.body)
    }
}
