package dk.egernet.factory

import dk.egernet.factory.auth.LoginThrottle
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoginThrottleTest {
    private var now = Instant.parse("2026-01-01T10:00:00Z")
    private val t = LoginThrottle(clock = { now })

    private fun fail(user: String, client: String, device: String? = null): List<LoginThrottle.Lock> =
        t.begin(user, client, device).use { assertNull(it.refusedUntil); it.failed() }
    private fun until(user: String, client: String, device: String? = null) = t.begin(user, client, device).use { it.refusedUntil }

    @Test
    fun `five failures lock the account for that client only, temporary and escalating but capped`() {
        repeat(4) { assertTrue(fail("alice", "10.0.0.1").isEmpty()) }
        assertNull(until("alice", "10.0.0.1"))
        assertEquals(listOf("user:alice@10.0.0.1"), fail("Alice ", "10.0.0.1").map { it.key }, "case and whitespace do not dodge the limit")
        assertEquals(now.plus(Duration.ofMinutes(1)), until("alice", "10.0.0.1"))
        assertNull(until("alice", "10.9.9.9"), "another client is not locked out")
        assertNull(until("bob", "10.0.0.1"), "other users are not affected")

        // After the lock expires, five more failures lock for twice as long, ... capped at 15 minutes.
        for (m in listOf(2L, 4L, 8L, 15L, 15L)) {
            now = until("alice", "10.0.0.1")!!
            assertNull(until("alice", "10.0.0.1"))
            repeat(5) { fail("alice", "10.0.0.1") }
            assertEquals(now.plus(Duration.ofMinutes(m)), until("alice", "10.0.0.1"))
        }

        // A quiet period forgets everything.
        now = now.plus(Duration.ofHours(1))
        repeat(4) { fail("alice", "10.0.0.1") }
        assertNull(until("alice", "10.0.0.1"))
    }

    @Test
    fun `twenty failures lock a client across usernames, and a right password only clears its own account there`() {
        for (i in 1..19) fail("user$i", "10.0.0.66")
        t.begin("user19", "10.0.0.66").use { it.succeeded() }
        assertEquals(listOf("addr:10.0.0.66"), fail("user20", "10.0.0.66").map { it.key })
        assertNotNull(until("anyone", "10.0.0.66"))
        assertNull(until("anyone", "10.0.0.67"))

        repeat(4) { fail("carol", "10.1.1.1") }
        t.begin("carol", "10.1.1.1").use { it.succeeded() }
        repeat(4) { fail("carol", "10.1.1.1") }
        assertNull(until("carol", "10.1.1.1"), "a right password resets the counter")
    }

    @Test
    fun `an IPv6 client is its network, however many addresses it uses`() {
        repeat(5) { fail("alice", "2001:db8:1:2::$it") }
        assertNotNull(until("alice", "2001:db8:1:2:ffff::1"))
        assertNull(until("alice", "2001:db8:1:3::1"))
    }

    @Test
    fun `guesses from everywhere lock the account for unknown browsers but not for one its owner used before`() {
        for (i in 1..50) fail("alice", "10.0.$i.1")
        assertNotNull(until("alice", "10.0.99.1"))
        assertNull(until("alice", "10.0.99.1", device = "d1"), "the owner's browser still gets in")
        repeat(5) { fail("alice", "10.0.99.1", device = "d1") }
        assertNotNull(until("alice", "10.0.99.1", device = "d1"), "which has its own limit")
        assertNull(until("alice", "10.0.99.1", device = "d2"))
    }

    @Test
    fun `tries at the same time are counted before their password is checked`() {
        val running = List(20) { t.begin("alice", "10.0.0.1") }
        assertEquals(5, running.count { it.refusedUntil == null })
        running.forEach { if (it.refusedUntil == null) it.failed() }
        assertNotNull(until("alice", "10.0.0.1"))
        // One that ends in an error counts as nothing.
        repeat(10) { t.begin("bob", "10.0.0.2").close() }
        assertNull(until("bob", "10.0.0.2"))
    }

    @Test
    fun `failures outside the window are forgotten and the delay grows`() {
        repeat(3) { fail("dave", "1.2.3.4") }
        assertEquals(Duration.ofMillis(750), t.begin("dave", "1.2.3.4").use { it.delay() })
        now = now.plus(Duration.ofMinutes(16))
        repeat(4) { fail("dave", "1.2.3.4") }
        t.begin("dave", "1.2.3.4").use { assertNull(it.refusedUntil); assertEquals(Duration.ofSeconds(1), it.delay()) }
    }
}

class LoginThrottleApiTest {
    private var now = Instant.now()
    private val world = TestWorld(
        twoFactor = false,
        loginThrottle = LoginThrottle(stepDelay = Duration.ZERO, clock = { now }),
    )

    @AfterTest fun tearDown() = world.close()

    @Test
    fun `password step is rate limited with 429, lockedUntil and audit rows`() = testApplication {
        application { agernModule(world.services) }
        val c = createClient { install(HttpCookies) }
        suspend fun login(user: String, pw: String) = c.post("/api/auth/login") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json)
            setBody("""{"username":"$user","password":"$pw"}""")
        }
        assertEquals(200, login("alice", "pw-a").status.value)
        repeat(5) { assertEquals(401, login("alice", "wrong").status.value) }
        val refused = login("alice", "pw-a")
        assertEquals(429, refused.status.value, "even the right password is refused while locked")
        val err = AppJson.parseToJsonElement(refused.bodyAsText()).jsonObject["error"]!!.jsonObject
        assertEquals("too_many_attempts", err["code"]!!.jsonPrimitive.content)
        val until = Instant.parse(err["lockedUntil"]!!.jsonPrimitive.content)
        assertTrue(until.isAfter(now))
        assertEquals(200, login("bob", "pw-b").status.value, "other users can still sign in")

        val alice = world.services.users.byUsername("alice")!!
        val audit = world.services.twoFactorStore.auditEvents(alice.id)
        assertEquals(5, audit.count { it == "login_failed" })
        assertTrue("login_locked" in audit, audit.toString())

        now = until.plusSeconds(1)
        assertEquals(200, login("alice", "pw-a").status.value, "the lock is temporary")
        assertEquals(200, c.get("/api/me").status.value)
    }
}
