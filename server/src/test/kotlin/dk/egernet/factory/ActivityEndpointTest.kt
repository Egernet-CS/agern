package dk.egernet.factory

import dk.egernet.factory.api.isLoopbackAddress
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `GET /api/internal/activity`: the host-local idle signal the upgrade timer waits for; and the upgrade protocol
 * (`POST`/`GET /api/internal/upgrade`, `GET /api/admin/upgrade`, docs/ARCHITECTURE.md §9 "Automatic upgrades").
 */
class ActivityEndpointTest {
    private val world = TestWorld(twoFactor = false)
    @AfterTest fun tearDown() = world.close()

    private fun activity(body: String) = AppJson.parseToJsonElement(body).jsonObject

    @Test
    fun `idle unless runs are in progress or agents are working, needs_human and idle chats do not count`() = testApplication {
        application { agernModule(world.services) }
        val c = createClient {}

        var a = activity(c.get("/api/internal/activity").bodyAsText())
        assertTrue(a["idle"]!!.jsonPrimitive.boolean)
        assertEquals(0, a["activeRuns"]!!.jsonPrimitive.int)
        assertEquals(0, a["busyAgents"]!!.jsonPrimitive.int)
        assertEquals(BuildInfo.version, a["version"]!!.jsonPrimitive.content)

        val alice = world.user("alice")
        val run = world.services.runs.createIfNoActive("demo-app", 1, "Do it", "task", 2, alice.id, null)!!
        a = activity(c.get("/api/internal/activity").bodyAsText())
        assertFalse(a["idle"]!!.jsonPrimitive.boolean)
        assertEquals(1, a["activeRuns"]!!.jsonPrimitive.int)

        // Waiting for a human survives a restart, so it does not block an upgrade.
        world.services.runs.setStatus(run.id, RunStatus.NEEDS_HUMAN, "waiting")
        assertTrue(activity(c.get("/api/internal/activity").bodyAsText())["idle"]!!.jsonPrimitive.boolean)

        val chat = world.services.sessions.create("demo-app", "chat", "sonnet", SessionStatus.RUNNING, alice.id, "chat")
        a = activity(c.get("/api/internal/activity").bodyAsText())
        assertFalse(a["idle"]!!.jsonPrimitive.boolean)
        assertEquals(1, a["busyAgents"]!!.jsonPrimitive.int)

        // A chat between turns is resumable after a restart.
        world.services.sessions.setStatus(chat.id, SessionStatus.IDLE)
        assertTrue(activity(c.get("/api/internal/activity").bodyAsText())["idle"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `requests relayed by a reverse proxy are refused like an unknown endpoint`() = testApplication {
        application { agernModule(world.services) }
        val c = createClient {}
        for (h in listOf("X-Forwarded-For", "Forwarded", "X-Forwarded-Host", "X-Real-IP")) {
            for (r in listOf(
                c.get("/api/internal/activity") { header(h, "192.168.1.20") },
                c.get("/api/internal/upgrade") { header(h, "192.168.1.20") },
                c.upgrade("""{"event":"available","version":"9.9.9"}""") { header(h, "192.168.1.20") },
            )) {
                assertEquals(404, r.status.value, h)
                assertEquals("not_found", activity(r.bodyAsText())["error"]!!.jsonObject["code"]!!.jsonPrimitive.content, h)
            }
        }
        // Nothing was recorded.
        assertEquals("unknown", world.services.upgradeGate.status().state)
    }

    @Test
    fun `only loopback literals count as local`() {
        for (a in listOf("127.0.0.1", "127.1.2.3", "::1", "[::1]", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", "localhost")) {
            assertTrue(isLoopbackAddress(a), a)
        }
        for (a in listOf("192.168.1.5", "10.0.0.1", "::ffff:192.168.1.5", "fe80::1", "0.0.0.0", "", "example.com", "127.0.0.1.nip.io")) {
            assertFalse(isLoopbackAddress(a), a)
        }
    }

    // ------------------------------------------------------------ upgrade protocol

    private suspend fun HttpClient.upgrade(body: String, extra: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {}): HttpResponse =
        post("/api/internal/upgrade") { header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body); extra() }

    private suspend fun HttpClient.status() = activity(get("/api/internal/upgrade").bodyAsText())

    private suspend fun ApplicationTestBuilder.login(user: String, pw: String): HttpClient {
        val c = createClient { install(HttpCookies) }
        assertEquals(200, c.post("/api/auth/login") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"username":"$user","password":"$pw"}""")
        }.status.value)
        return c
    }

    @Test
    fun `invalid upgrade reports are refused`() = testApplication {
        application { agernModule(world.services) }
        val c = createClient {}
        for (body in listOf(
            """{"event":"available","version":"9.9.9; rm -rf /"}""",
            """{"event":"available"}""",
            """{"event":"installing","version":""}""",
            """{"event":"upgrade","version":"9.9.9"}""",
            """{"version":"9.9.9"}""",
            """{"event":"available","version":"9.9.9","channel":"nightly"}""",
            """{"event":"available","version":"${"9".repeat(101)}"}""",
            "not json",
        )) {
            val r = c.upgrade(body)
            assertEquals(400, r.status.value, body)
        }
        assertEquals("unknown", c.status()["state"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the upgrade status says what the available version waits for`() = testApplication {
        application { agernModule(world.services) }
        val c = createClient {}
        var st = c.status()
        assertEquals("unknown", st["state"]!!.jsonPrimitive.content)
        assertEquals(world.services.upgradeGate.runningVersion, st["runningVersion"]!!.jsonPrimitive.content)

        assertEquals("""{"accepted":true}""", c.upgrade("""{"event":"none","channel":"stable"}""").bodyAsText())
        assertEquals("none", c.status()["state"]!!.jsonPrimitive.content)

        assertEquals("""{"accepted":true}""", c.upgrade("""{"event":"available","version":"9.9.9","channel":"main"}""").bodyAsText())
        st = c.status()
        assertEquals("available", st["state"]!!.jsonPrimitive.content)
        assertEquals("9.9.9", st["availableVersion"]!!.jsonPrimitive.content)
        assertEquals("main", st["channel"]!!.jsonPrimitive.content)
        assertEquals("the next check of the upgrade service (every 15 minutes)", st["waitingFor"]!!.jsonPrimitive.content)

        val alice = world.user("alice")
        world.services.runs.createIfNoActive("demo-app", 1, "Do it", "task", 2, alice.id, null)!!
        world.services.runs.createIfNoActive("demo-app", 2, "Do more", "task", 2, alice.id, null)!!
        val chat = world.services.sessions.create("demo-app", "chat", "sonnet", SessionStatus.RUNNING, alice.id, "chat")
        assertEquals("2 runs in progress and 1 agent working", c.status()["waitingFor"]!!.jsonPrimitive.content)

        val refused = activity(c.upgrade("""{"event":"installing","version":"9.9.9"}""").bodyAsText())
        assertFalse(refused["accepted"]!!.jsonPrimitive.boolean)
        assertEquals(2, refused["activeRuns"]!!.jsonPrimitive.int)
        assertEquals(1, refused["busyAgents"]!!.jsonPrimitive.int)

        for (r in world.services.runs.list("demo-app", activeOnly = true)) world.services.runs.setStatus(r.id, RunStatus.FAILED, "x")
        world.services.sessions.setStatus(chat.id, SessionStatus.IDLE)
        assertEquals("""{"accepted":true}""", c.upgrade("""{"event":"installing","version":"9.9.9"}""").bodyAsText())
        st = c.status()
        assertEquals("installing", st["state"]!!.jsonPrimitive.content)
        assertEquals("9.9.9", st["installingVersion"]!!.jsonPrimitive.content)

        assertEquals("""{"accepted":true}""", c.upgrade("""{"event":"failed","version":"9.9.9","message":"it broke"}""").bodyAsText())
        st = c.status()
        assertEquals("available", st["state"]!!.jsonPrimitive.content)
        assertEquals("it broke.", st["failure"]!!.jsonObject["message"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the admin upgrade status is for admins only`() = testApplication {
        application { agernModule(world.services) }
        world.user("alice")
        world.user("root", admin = true)
        assertEquals(401, createClient {}.get("/api/admin/upgrade").status.value)
        assertEquals(403, login("alice", "pw-a").get("/api/admin/upgrade").status.value)
        val r = login("root", "pw-r").get("/api/admin/upgrade")
        assertEquals(200, r.status.value)
        assertEquals("unknown", activity(r.bodyAsText())["state"]!!.jsonPrimitive.content)
    }
}
