package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.HttpGitHub
import kotlinx.serialization.json.jsonObject
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** [HttpGitHub]'s tag and release calls (docs/ARCHITECTURE.md §6 "Tag and GitHub release") against a local HTTP server. */
class HttpGitHubTagTest {
    private data class Seen(val method: String, val path: String, val body: String)
    private val seen = java.util.concurrent.CopyOnWriteArrayList<Seen>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            // The raw path: encoded segments stay encoded.
            val path = ex.requestURI.rawPath
            seen += Seen(ex.requestMethod, path, body)
            val (status, out) = when {
                ex.requestMethod == "GET" && path == "/repos/acme/app/git/ref/tags/v1.0" ->
                    200 to """{"ref":"refs/tags/v1.0","object":{"type":"commit","sha":"c0ffee"}}"""
                ex.requestMethod == "GET" && path == "/repos/acme/app/git/ref/tags/release/v%2B2" ->
                    200 to """{"ref":"refs/tags/release/v+2","object":{"type":"tag","sha":"t1"}}"""
                path == "/repos/acme/app/git/tags/t1" -> 200 to """{"sha":"t1","object":{"type":"tag","sha":"t2"}}"""
                path == "/repos/acme/app/git/tags/t2" -> 200 to """{"sha":"t2","object":{"type":"commit","sha":"beef"}}"""
                ex.requestMethod == "POST" && path == "/repos/acme/app/git/refs" && body.contains("refs/tags/v1.0") ->
                    422 to """{"message":"Reference already exists"}"""
                ex.requestMethod == "POST" && path == "/repos/acme/app/git/refs" -> 201 to """{"ref":"refs/tags/v2.0","object":{"sha":"abc"}}"""
                ex.requestMethod == "GET" && path == "/repos/acme/app/releases/tags/v1.0" ->
                    200 to """{"id":1,"html_url":"https://github.com/acme/app/releases/tag/v1.0"}"""
                ex.requestMethod == "POST" && path == "/repos/acme/app/releases" ->
                    201 to """{"id":2,"html_url":"https://github.com/acme/app/releases/tag/v2.0","draft":false}"""
                else -> 404 to """{"message":"Not Found"}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val gh = HttpGitHub("http://127.0.0.1:${server.address.port}", "https://github.com")
    private val client = gh.client("ghp_SECRETtoken0123456789")

    @AfterTest fun tearDown() = server.stop(0)

    @Test
    fun `tagCommit answers null for a missing tag, the commit of a lightweight tag and peels annotated tags`() {
        assertNull(client.tagCommit("acme", "app", "v9"))
        assertEquals("/repos/acme/app/git/ref/tags/v9", seen.single().path)
        assertEquals("c0ffee", client.tagCommit("acme", "app", "v1.0"))
        seen.clear()
        assertEquals("beef", client.tagCommit("acme", "app", "release/v+2"))
        assertEquals(
            listOf("/repos/acme/app/git/ref/tags/release/v%2B2", "/repos/acme/app/git/tags/t1", "/repos/acme/app/git/tags/t2"),
            seen.map { it.path },
        )
    }

    @Test
    fun `createTag posts a tag ref and an existing tag is a 422`() {
        client.createTag("acme", "app", "v2.0", "abc")
        val s = seen.single()
        assertEquals("POST" to "/repos/acme/app/git/refs", s.method to s.path)
        assertEquals("""{"ref":"refs/tags/v2.0","sha":"abc"}""", s.body)
        val e = assertFailsWith<GitHubException> { client.createTag("acme", "app", "v1.0", "abc") }
        assertEquals(422, e.status)
    }

    @Test
    fun `releaseByTag and createRelease`() {
        assertNull(client.releaseByTag("acme", "app", "v2.0"))
        assertEquals("https://github.com/acme/app/releases/tag/v1.0", client.releaseByTag("acme", "app", "v1.0")!!.htmlUrl)
        seen.clear()
        val r = client.createRelease("acme", "app", "v2.0", "v2.0", "- \"Quoted\" <b> (#1)\n- Two (#2)")
        assertEquals("https://github.com/acme/app/releases/tag/v2.0", r.htmlUrl)
        val s = seen.single()
        assertEquals("POST" to "/repos/acme/app/releases", s.method to s.path)
        val o = AppJson.parseToJsonElement(s.body).jsonObject
        assertEquals(
            """{"tag_name":"v2.0","name":"v2.0","body":"- \"Quoted\" <b> (#1)\n- Two (#2)","draft":false,"prerelease":false}""",
            o.toString(),
        )
    }

    @Test
    fun `tagUrl encodes each segment`() {
        assertEquals("https://github.com/acme/app/releases/tag/release/v%2B2", gh.tagUrl("acme", "app", "release/v+2"))
    }
}
