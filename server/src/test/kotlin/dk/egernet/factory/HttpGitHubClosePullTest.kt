package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.HttpGitHub
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [HttpGitHub]'s `closePull` (docs/ARCHITECTURE.md §6 "Retrying a run", "Releasing") against a local HTTP server. */
class HttpGitHubClosePullTest {
    private data class Seen(val method: String, val path: String, val body: String)
    private val seen = java.util.concurrent.CopyOnWriteArrayList<Seen>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val path = ex.requestURI.rawPath
            seen += Seen(ex.requestMethod, path, body)
            val (status, out) = when {
                ex.requestMethod == "PATCH" && path == "/repos/acme/app/pulls/7" ->
                    200 to """{"number":7,"html_url":"https://github.com/acme/app/pull/7","state":"closed"}"""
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
    fun `closePull patches the pull request's state to closed`() {
        client.closePull("acme", "app", 7)
        val s = seen.single()
        assertEquals("PATCH" to "/repos/acme/app/pulls/7", s.method to s.path)
        assertEquals("""{"state":"closed"}""", s.body)
    }

    @Test
    fun `closePull of an unknown pull request is an error naming the call`() {
        val e = assertFailsWith<GitHubException> { client.closePull("acme", "app", 8) }
        assertEquals(404, e.status)
        assertTrue(e.message.orEmpty().contains("close pull request"), e.message)
    }
}
