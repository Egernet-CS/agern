package dk.egernet.factory

import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The cross-site request guard over real HTTP (raw request lines, so no client normalises the path): every spelling of a
 * path the router accepts is guarded like the plain one.
 */
class RequestGuardTest {
    private val world = TestWorld(twoFactor = false)
    private val server = embeddedServer(Netty, configure = { connector { host = "127.0.0.1"; port = 0 } }) { agernModule(world.services) }
    private var port = 0

    @BeforeTest fun start() {
        server.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    @AfterTest fun stop() {
        server.stop(0, 1000)
        world.close()
    }

    /** Sends [request] (a request line) with [headers] and [body]; the status code and the whole answer. */
    private fun raw(request: String, headers: List<String> = emptyList(), body: String = ""): Pair<Int, String> =
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 10_000
            val all = listOf("$request HTTP/1.1", "Host: localhost:8080", "Connection: close", "Content-Type: application/json", "Content-Length: ${body.length}") + headers
            s.getOutputStream().apply { write((all.joinToString("\r\n") + "\r\n\r\n" + body).toByteArray()); flush() }
            val answer = s.getInputStream().readBytes().decodeToString()
            answer.substringAfter(' ').substringBefore(' ').toInt() to answer
        }

    private fun login(): String {
        val (status, answer) = raw("POST /api/auth/login", listOf("X-Factory-Request: 1"), """{"username":"alice","password":"pw-a"}""")
        assertEquals(200, status, answer)
        return "Cookie: " + Regex("(?i)set-cookie: ([^;]*session[^;]*)").find(answer)!!.groupValues[1]
    }

    private val spellings = listOf("/api/", "//api/", "/%61pi/", "/api//", "/ap%69/", "///api///", "/API/", "/./api/", "/x/../api/")

    @Test
    fun `no spelling of a path gets a state-changing request past the guard`() {
        val cookie = login()
        for (p in spellings) for (origin in listOf(emptyList(), listOf("Origin: http://evil.example", "X-Factory-Request: 1"))) {
            val (status, answer) = raw("DELETE ${p}me/github-token", listOf(cookie) + origin)
            assertTrue(status == 403 || status == 404 || status == 405, "$p $origin was answered with $status: $answer")
        }
        val (status, _) = raw("DELETE /api/me/github-token", listOf(cookie, "X-Factory-Request: 1"))
        assertEquals(200, status, "the plain request with the header works")
    }

    @Test
    fun `no spelling of a path opens a WebSocket from another origin`() {
        val cookie = login()
        fun upgrade(path: String, origin: String) = raw(
            "GET $path",
            listOf(cookie, "Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==", "Origin: $origin"),
        ).first
        for (p in listOf("/api/ws/feed", "//api/ws/feed", "/%61pi/ws/feed", "/api/w%73/feed", "/api//ws/feed")) {
            assertEquals(403, upgrade(p, "http://evil.example"), p)
        }
    }

    @Test
    fun `a browser that says the request is cross-site is refused even without an Origin`() {
        val cookie = login()
        assertEquals(403, raw("POST /api/auth/logout", listOf(cookie, "X-Factory-Request: 1", "Sec-Fetch-Site: cross-site")).first)
        assertEquals(204, raw("POST /api/auth/logout", listOf(cookie, "X-Factory-Request: 1", "Sec-Fetch-Site: same-origin")).first)
    }
}
