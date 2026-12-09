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
            seen += Seen(ex.requestMethod, path, body)
            val (status, out) = when {
                ex.requestMethod == "GET" && path == "/repos/acme/app/pulls/7" -> 200 to """{"number":7,"html_url":"https://github.com/acme/app/pull/7",
                    "state":"open","draft":true,"user":{"login":"carol"},"title":"Add x","body":"Fixes #3",
                    "head":{"ref":"feature/x","sha":"${"a".repeat(40)}","repo":{"full_name":"carol/app"}},
                    "base":{"ref":"main","sha":"${"b".repeat(40)}","repo":{"full_name":"acme/app"}}}"""
                // An old-style answer: no draft, no user, a head whose repository is gone.
                ex.requestMethod == "GET" && path == "/repos/acme/app/pulls/8" ->
                    200 to """{"number":8,"html_url":"https://github.com/acme/app/pull/8","head":{"ref":"x","sha":"c","repo":null}}"""
                ex.requestMethod == "PUT" && path == "/repos/acme/app/pulls/7/merge" -> 200 to """{"merged":true}"""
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
