package dk.egernet.factory

import com.unboundid.ldap.listener.InMemoryDirectoryServer
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig
import dk.egernet.factory.api.AddressRange
import dk.egernet.factory.auth.AuthProvider
import dk.egernet.factory.auth.AuthResult
import dk.egernet.factory.auth.AuthService
import dk.egernet.factory.auth.WebSessions
import dk.egernet.factory.mcp.McpAuth
import dk.egernet.factory.mcp.McpAuthenticator
import dk.egernet.factory.security.Base32
import dk.egernet.factory.security.Tokens
import dk.egernet.factory.security.Totp
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private suspend fun HttpClient.send(path: String, body: String = "", vararg headers: Pair<String, String>): HttpResponse = post(path) {
    header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body)
    headers.forEach { (k, v) -> header(k, v) }
}

private suspend fun HttpResponse.obj() = AppJson.parseToJsonElement(bodyAsText()).jsonObject
private suspend fun HttpResponse.code() = obj()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
private fun HttpResponse.cookie(name: String) = headers.getAll("Set-Cookie").orEmpty().firstOrNull { it.startsWith("$name=") }

private const val ALICE = """{"username":"alice","password":"pw-a"}"""

/** Which connections allow a login (docs/ARCHITECTURE.md §4 "HTTPS"), the cookie and the security headers. */
class TransportTest {
    private val worlds = mutableListOf<TestWorld>()
    private fun world(publicUrl: String, tweak: (Config) -> Config = { it }) =
        TestWorld(twoFactor = false, tweak = { tweak(it.copy(publicUrl = publicUrl)) }).also { worlds += it }
    @AfterTest fun tearDown() = worlds.forEach { it.close() }

    @Test
    fun `behind an HTTPS proxy only what came over HTTPS may log in or use its cookie`() = testApplication {
        application { agernModule(world("https://agern.example").services) }
        val c = createClient { }
        assertEquals("https_required", c.send("/api/auth/login", ALICE).code())
        assertEquals("https_required", c.send("/api/auth/login", ALICE, "X-Forwarded-Proto" to "http").code())
        assertTrue("https://agern.example" in c.get("/api/auth/providers").obj()["insecure"]!!.jsonPrimitive.content)

        val ok = c.send("/api/auth/login", ALICE, "X-Forwarded-Proto" to "https")
        assertEquals(200, ok.status.value, ok.bodyAsText())
        val cookie = ok.cookie("__Host-agern_session")!!
        for (attribute in listOf("Secure", "HttpOnly", "SameSite=Strict", "Path=/", "Max-Age=604800")) assertTrue(attribute in cookie, cookie)
        assertFalse("Domain" in cookie, cookie)
        assertEquals("max-age=31536000", ok.headers["Strict-Transport-Security"])

        val value = cookie.substringBefore(';')
        assertEquals(200, c.get("/api/me") { header("Cookie", value); header("X-Forwarded-Proto", "https") }.status.value)
        assertEquals(401, c.get("/api/me") { header("Cookie", value) }.status.value, "a copied cookie is worth nothing over plain HTTP")
        // The same for a personal MCP token: only the right one over HTTPS gets as far as being checked.
        suspend fun mcp(proto: String) = c.post("/mcp") {
            header("X-Forwarded-Proto", proto); header("Authorization", "Bearer ${McpAuthenticator.newToken()}"); setBody("{}")
        }.status.value
        assertEquals(403, mcp("http"))
        assertEquals(401, mcp("https"))
    }

    @Test
    fun `a plain HTTP address of another machine allows no login at all`() = testApplication {
        val w = world("http://agern.example:8080")
        application { agernModule(w.services) }
        val c = createClient { }
        for (proto in listOf("http", "https")) assertEquals("https_required", c.send("/api/auth/login", ALICE, "X-Forwarded-Proto" to proto).code())
        // A personal MCP token is a credential as well; an agent's own token, over loopback, is not affected.
        val r = c.post("/mcp") { header("Authorization", "Bearer ${McpAuthenticator.newToken()}"); setBody("{}") }
        assertEquals(403, r.status.value)
    }

    @Test
    fun `development on localhost works, and only directly on this machine`() = testApplication {
        application { agernModule(world("http://localhost:8080").services) }
        val c = createClient { }
        assertNotNull(c.send("/api/auth/login", ALICE).cookie("agern_session"))
        assertEquals("https_required", c.send("/api/auth/login", ALICE, "X-Forwarded-For" to "192.0.2.7").code())
        assertEquals("https_required", c.send("/api/auth/login", ALICE, "Host" to "rebound.example").code())
    }

    @Test
    fun `the client address is the last one no trusted proxy added`() = testApplication {
        val w = world("https://agern.example") { it.copy(trustedProxies = listOf(AddressRange.parse("10.0.0.0/24"))) }
        application { agernModule(w.services) }
        val c = createClient { }
        suspend fun from(forwarded: String): String? {
            c.send("/api/auth/login", """{"username":"alice","password":"wrong"}""", "X-Forwarded-Proto" to "https", "X-Forwarded-For" to forwarded)
            return w.services.auditLog.list(null, 1, null, "login_failed").single().remote
        }
        assertEquals("192.0.2.7", from("192.0.2.7"))
        assertEquals("192.0.2.7", from("198.51.100.1, 192.0.2.7, 10.0.0.5"), "what the client claims before it is ignored")
        assertEquals("localhost", from("not-an-address"))
    }

    @Test
    fun `one client behind a proxy cannot lock out another`() = testApplication {
        application { agernModule(world("https://agern.example").services) }
        val c = createClient { }
        suspend fun login(user: String, pw: String, from: String) =
            c.send("/api/auth/login", """{"username":"$user","password":"$pw"}""", "X-Forwarded-Proto" to "https", "X-Forwarded-For" to from).status.value
        repeat(5) { login("alice", "wrong", "192.0.2.66") }
        repeat(25) { login("nobody$it", "wrong", "192.0.2.66") }
        assertEquals(429, login("bob", "pw-b", "192.0.2.66"))
        assertEquals(200, login("bob", "pw-b", "192.0.2.7"))
        assertEquals(200, login("alice", "pw-a", "192.0.2.7"))
    }

    @Test
    fun `address ranges`() {
        assertTrue(AddressRange.parse("10.1.2.0/23").contains("10.1.3.255"))
        assertFalse(AddressRange.parse("10.1.2.0/23").contains("10.1.4.0"))
        assertTrue(AddressRange.parse("10.1.2.3").contains("::ffff:10.1.2.3"))
        assertTrue(AddressRange.parse("fd00::/8").contains("fd12::1"))
        for (bad in listOf("proxy.example", "10.0.0.0/33", "10.0.0.0/0", "", "10.0.0")) assertFailsWith<IllegalArgumentException>(bad) { AddressRange.parse(bad) }
    }

    @Test
    fun `every answer carries the security headers`() = testApplication {
        application { agernModule(world("http://localhost:8080").services) }
        for (path in listOf("/api/health", "/api/me", "/api/nope", "/some/page")) {
            val h = createClient { }.get(path).headers
            val csp = h["Content-Security-Policy"]!!
            assertTrue("script-src 'self';" in csp && "frame-ancestors 'none'" in csp && "unsafe" !in csp, csp)
            assertEquals("nosniff", h["X-Content-Type-Options"])
            assertEquals("same-origin", h["Referrer-Policy"])
            assertNull(h["Strict-Transport-Security"], "not on plain HTTP")
        }
    }
}

/** Web sessions (docs/ARCHITECTURE.md §4 "Sessions"), the step-up and the audit log. */
class WebSessionTest {
    private val clock = MutableClock(Instant.now())
    private val world = TestWorld(twoFactor = true, clock = clock)
    private val s = world.services
    @AfterTest fun tearDown() = world.close()

    private fun ApplicationTestBuilder.browser() = createClient { install(HttpCookies); install(WebSockets) }.known(s)

    private suspend fun HttpClient.enrol(body: String = ALICE): Pair<ByteArray, List<String>> {
        val key = Base32.decode(send("/api/auth/login", body).obj()["secret"]!!.jsonPrimitive.content)
        val r = send("/api/auth/totp/enroll", """{"code":"${Totp.at(key, Instant.now().epochSecond - 30)}"}""")
        assertEquals(200, r.status.value, r.bodyAsText())
        return key to r.obj()["recoveryCodes"]!!.jsonArray.map { it.jsonPrimitive.content }
    }

    private suspend fun HttpClient.login(recovery: String) {
        assertEquals("totp", send("/api/auth/login", ALICE).obj()["next"]!!.jsonPrimitive.content)
        assertEquals(200, send("/api/auth/totp", """{"code":"$recovery"}""").status.value)
    }

    private suspend fun HttpClient.remove(path: String) = delete(path) { header("X-Factory-Request", "1") }
    private suspend fun HttpClient.me() = get("/api/me").status.value

    @Test
    fun `sessions are listed and ended one by one or all, with their sockets`() = testApplication {
        application { agernModule(s) }
        val (_, codes) = browser().enrol()
        val a = browser().also { it.login(codes[0]) }
        val b = browser().also { it.login(codes[1]) }
        val listed = AppJson.parseToJsonElement(a.get("/api/me/sessions").bodyAsText()).jsonArray.map { it.jsonObject }
        assertEquals(3, listed.size)
        val own = listed.single { it["current"]!!.jsonPrimitive.content == "true" }
        assertTrue(own.keys.containsAll(listOf("createdAt", "lastUsedAt", "remote", "userAgent")))

        val socket = b.webSocketSession("/api/ws/feed")
        val bId = AppJson.parseToJsonElement(b.get("/api/me/sessions").bodyAsText()).jsonArray.map { it.jsonObject }
            .single { it["current"]!!.jsonPrimitive.content == "true" }["id"]!!.jsonPrimitive.content
        assertEquals(204, a.remove("/api/me/sessions/$bId").status.value)
        withTimeout(5_000) { while (true) { val f = socket.incoming.receiveCatching(); if (f.isClosed || f.getOrNull() is Frame.Close) break } }
        assertEquals(401, b.me())
        assertEquals(200, a.me())
        assertEquals(404, a.remove("/api/me/sessions/$bId").status.value)

        assertEquals(204, a.remove("/api/me/sessions").status.value)
        assertEquals(401, a.me())
        assertTrue(s.webSessions.list(s.users.byUsername("alice")!!.id).isEmpty())
    }

    @Test
    fun `the cookie value is stored only as a hash and a logout ends its sockets`() = testApplication {
        application { agernModule(s) }
        val c = createClient { install(WebSockets) }.known(s)
        val key = Base32.decode(c.send("/api/auth/login", ALICE).let { r ->
            pending = r.cookie("agern_session")!!.substringBefore(';'); r.obj()["secret"]!!.jsonPrimitive.content
        })
        val full = c.send("/api/auth/totp/enroll", """{"code":"${Totp.at(key, Instant.now().epochSecond)}"}""", "Cookie" to pending)
            .cookie("agern_session")!!.substringBefore(';')
        assertNotEquals(pending, full)
        val value = full.substringAfter('=')
        val stored = s.db.query("SELECT to_jsonb(w)::text AS j FROM web_sessions w") { it.getString("j") }.single()
        assertFalse(value in stored, stored)
        assertTrue(Tokens.sha256Hex(value) in stored)

        val socket = c.webSocketSession("/api/ws/feed") { header("Cookie", full) }
        assertEquals(204, c.send("/api/auth/logout", "", "Cookie" to full).status.value)
        withTimeout(5_000) { while (true) { val f = socket.incoming.receiveCatching(); if (f.isClosed || f.getOrNull() is Frame.Close) break } }
    }
    private var pending = ""

    @Test
    fun `a session ends after twelve hours without use and after seven days in any case`() = testApplication {
        application { agernModule(s) }
        val idle = browser(); val (_, codes) = idle.enrol()
        val used = browser().also { it.login(codes[0]) }
        // A page nobody looks at goes on asking, and says so.
        val forgotten = browser().also { it.login(codes[1]) }
        repeat(7 * 24 / 8 - 1) {
            clock.advance(Duration.ofHours(8))
            assertEquals(200, used.me(), "hour ${8 * (it + 1)}")
            if (it == 0) assertEquals(200, forgotten.get("/api/me") { header("X-Agern-Background", "1") }.status.value)
            if (it == 1) { assertEquals(401, idle.me()); assertEquals(401, forgotten.me()) }
        }
        clock.advance(Duration.ofHours(8))
        assertEquals(401, used.me(), "seven days")
    }

    @Test
    fun `an idle session loses its socket too`() = testApplication {
        application { agernModule(s) }
        val c = browser(); c.enrol()
        val socket = c.webSocketSession("/api/ws/feed")
        clock.advance(Duration.ofHours(13))
        s.accounts.endExpiredSessions()
        withTimeout(5_000) { while (true) { val f = socket.incoming.receiveCatching(); if (f.isClosed || f.getOrNull() is Frame.Close) break } }
        assertEquals("session_expired", s.auditLog.list(null, 1, null, null).single().event)
    }

    @Test
    fun `sensitive changes ask for a fresh second factor of this session`() = testApplication {
        application { agernModule(s) }
        val c = browser(); val (key, codes) = c.enrol()
        val other = browser().also { it.login(codes[0]) }
        suspend fun HttpClient.token(name: String) = send("/api/me/mcp-tokens", """{"name":"$name","repo":"demo-app","expiresInDays":1}""")
        // The second factor of the login itself counts, for ten minutes.
        assertNotEquals("step_up_required", c.token("a").code())
        clock.advance(Duration.ofMinutes(11))
        for (path in listOf("/api/me/mcp-tokens", "/api/me/two-factor", "/api/me/two-factor/confirm")) assertEquals("step_up_required", c.send(path, "{}").code(), path)
        for (path in listOf("/api/me/github-token", "/api/me/claude-credential")) assertEquals("step_up_required", c.remove(path).code(), path)

        assertEquals("invalid_code", c.send("/api/auth/step-up", """{"code":"000000"}""").code())
        val good = Totp.at(key, Instant.now().epochSecond)
        assertEquals(204, c.send("/api/auth/step-up", """{"code":"$good"}""").status.value)
        assertNotEquals("step_up_required", c.token("a").code())
        assertEquals("step_up_required", other.token("b").code(), "another session is not covered")
        assertEquals("invalid_code", other.send("/api/auth/step-up", """{"code":"$good"}""").code(), "a code works once")
        clock.advance(Duration.ofMinutes(11))
        assertEquals("step_up_required", c.token("a").code())
        val events = s.auditLog.list(null, 100, "alice", null).map { it.event }
        assertTrue(events.containsAll(listOf("login", "step_up", "totp_failed")), events.toString())
    }

    @Test
    fun `wrong step-up codes lock only that session`() = testApplication {
        application { agernModule(s) }
        val c = browser(); val (_, codes) = c.enrol()
        val statuses = (1..6).map { c.send("/api/auth/step-up", """{"code":"000000"}""").status.value }
        assertEquals(listOf(422, 422, 422, 422, 423, 423), statuses)
        val until = Instant.parse(c.send("/api/auth/step-up", """{"code":"000000"}""").obj()["error"]!!.jsonObject["lockedUntil"]!!.jsonPrimitive.content)
        assertTrue(until > Instant.now().plus(Duration.ofMinutes(14)), "for fifteen minutes")
        assertNull(s.users.byUsername("alice")!!.totpLockedUntil)
        browser().login(codes[0])
    }

    @Test
    fun `an admin's reset also ends the lock of a browser that signed in before`() = testApplication {
        application { agernModule(s) }
        val c = browser(); c.enrol()
        c.send("/api/auth/logout")
        c.send("/api/auth/login", ALICE)
        repeat(5) { c.send("/api/auth/totp", """{"code":"000000"}""") }
        assertEquals("locked", c.send("/api/auth/totp", """{"code":"000000"}""").code())
        assertNull(s.users.byUsername("alice")!!.totpLockedUntil, "elsewhere the account can be used")
        s.twoFactor.reset(world.user("root", admin = true), s.users.byUsername("alice")!!, dk.egernet.factory.auth.AuditFrom("192.0.2.1"))
        val (_, codes) = c.enrol()
        c.send("/api/auth/logout")
        c.login(codes[0])
    }

    @Test
    fun `a new authenticator app replaces the old one and ends the other sessions`() = testApplication {
        application { agernModule(s) }
        val c = browser(); val (oldKey, codes) = c.enrol()
        val other = browser().also { it.login(codes[0]) }
        val started = c.send("/api/me/two-factor").obj()
        assertEquals(200, other.me(), "nothing changes before the new code is confirmed")
        val key = Base32.decode(started["secret"]!!.jsonPrimitive.content)
        val r = c.send("/api/me/two-factor/confirm", """{"code":"${Totp.at(key, Instant.now().epochSecond)}"}""")
        assertEquals(200, r.status.value, r.bodyAsText())
        assertEquals(200, c.me())
        assertEquals(401, other.me())
        val again = browser()
        again.send("/api/auth/login", ALICE)
        assertEquals("invalid_code", again.send("/api/auth/totp", """{"code":"${Totp.at(oldKey, Instant.now().epochSecond + 30)}"}""").code())
        assertEquals("invalid_code", again.send("/api/auth/totp", """{"code":"${codes[1]}"}""").code(), "old recovery codes are gone")
    }

    @Test
    fun `a session of an account without a second factor is worth nothing`() = testApplication {
        application { agernModule(s) }
        val u = world.user("alice")
        val (value, _) = s.webSessions.create(u.id, WebSessions.FULL, null, null)
        assertEquals(401, createClient { }.get("/api/me") { header("Cookie", "agern_session=$value") }.status.value)
    }

    @Test
    fun `concurrent wrong codes cannot outnumber the limit`() {
        val u = world.user("alice")
        s.twoFactor.startEnrolment(u)
        val before = s.users.byId(u.id)!!
        val results = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            (1..40).map { async { runCatching { s.twoFactor.confirmEnrolment(before, "000000", dk.egernet.factory.auth.AuditFrom("192.0.2.1")) }.exceptionOrNull() } }.awaitAll()
        }
        assertTrue(results.all { it is ApiException })
        assertTrue(s.twoFactorStore.auditEvents(u.id).count { it == "totp_failed" } <= 5, "at most five codes were checked")
        assertNotNull(s.users.byId(u.id)!!.totpLockedUntil)
    }

    @Test
    fun `the audit log takes rows only`() {
        s.auditLog.record(null, "eve\nevent=login", "login_failed", "x")
        for (sql in listOf("UPDATE auth_audit SET event = 'x'", "DELETE FROM auth_audit", "TRUNCATE auth_audit")) {
            assertTrue("append-only" in assertFailsWith<java.sql.SQLException>(sql) { s.db.update(sql) }.message!!)
        }
        assertEquals("login_failed", s.auditLog.list(null, 10, null, null).single().event)
    }
}

/** Bodies are bounded before anything reads them. */
class BodyLimitTest {
    private val world = TestWorld(twoFactor = false)
    @AfterTest fun tearDown() = world.close()

    /** A body of [size] bytes that does not say how long it is. */
    private fun chunked(size: Int) = object : OutgoingContent.WriteChannelContent() {
        override val contentType = ContentType.Application.Json
        override suspend fun writeTo(channel: ByteWriteChannel) {
            val part = ByteArray(8192) { 'x'.code.toByte() }
            var left = size
            while (left > 0) { channel.writeFully(part, 0, minOf(left, part.size)); left -= part.size }
        }
    }

    @Test
    fun `a stranger may send little, someone signed in more, nobody without end`() = testApplication {
        application { agernModule(world.services) }
        val c = createClient { install(HttpCookies) }
        suspend fun post(path: String, body: Any) = c.post(path) { header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body) }
        val big = """{"username":"alice","password":"${"x".repeat(20_000)}"}"""
        assertEquals(413, post("/api/auth/login", big).status.value)
        assertEquals(413, post("/api/auth/login", chunked(20_000)).status.value)
        post("/api/internal/upgrade", chunked(20_000)).let { assertEquals(413, it.status.value, it.bodyAsText()) }
        assertEquals(200, post("/api/auth/login", ALICE).status.value)
        assertEquals(401, post("/api/auth/login", big).status.value, "signed in: read, and just a wrong password")
        assertEquals(413, post("/api/auth/login", chunked(3_000_000)).status.value)
    }
}

/** One person is one account, and a removed one is none (docs/ARCHITECTURE.md §4). */
class AccountTest {
    private val worlds = mutableListOf<TestWorld>()
    @AfterTest fun tearDown() = worlds.forEach { it.close() }

    private val ldap = InMemoryDirectoryServer(InMemoryDirectoryServerConfig("dc=example,dc=com").apply {
        addAdditionalBindCredentials("cn=svc,dc=example,dc=com", "svc-pw")
    }).apply {
        add("dn: dc=example,dc=com", "objectClass: top", "objectClass: domain", "dc: example")
        add("dn: ou=people,dc=example,dc=com", "objectClass: organizationalUnit", "ou: people")
        add("dn: uid=alice,ou=people,dc=example,dc=com", "objectClass: inetOrgPerson", "uid: alice", "uid: ally", "cn: Alice A", "sn: A", "userPassword: secret")
        startListening()
    }
    @AfterTest fun stopLdap() = ldap.shutDown(true)

    @Test
    fun `another spelling or alias of an LDAP name is the same account with the same second factor`() = testApplication {
        val w = TestWorld(tweak = {
            it.copy(authProviders = listOf("ldap"), admins = setOf("Alice"), ldap = LdapConfig(
                url = "ldap://127.0.0.1:${ldap.listenPort}", baseDn = "ou=people,dc=example,dc=com", bindDn = "cn=svc,dc=example,dc=com", bindPassword = "svc-pw",
            ))
        }).also { worlds += it }
        application { agernModule(w.services) }
        val c = createClient { install(HttpCookies) }
        suspend fun next(name: String) = c.send("/api/auth/login", """{"username":"$name","password":"secret"}""").obj()
        val key = Base32.decode(next("alice")["secret"]!!.jsonPrimitive.content)
        assertEquals(200, c.send("/api/auth/totp/enroll", """{"code":"${Totp.at(key, Instant.now().epochSecond)}"}""").status.value)
        for (name in listOf("ALICE", "Alice", "ally", "alice")) assertEquals("totp", next(name)["next"]!!.jsonPrimitive.content, name)
        val only = w.services.users.all().single()
        assertEquals("alice", only.username)
        assertTrue(only.isAdmin, "FACTORY_ADMINS names the same person in another spelling")
    }

    @Test
    fun `accounts that already exist in two spellings become the one with the second factor`() {
        val w = TestWorld().also { worlds += it }
        val enrolled = w.user("Alice")
        w.services.users.confirmTotp(enrolled.id, ByteArray(1), 1)
        w.user("alice")
        val signedIn = w.services.users.signIn(AuthResult("alice", "Alice", anyCase = true, directoryDn = "uid=alice")) { false }
        assertEquals(enrolled.id, signedIn!!.id)
        // Where the provider tells the case apart, they are two people.
        assertEquals("alice", w.services.users.signIn(AuthResult("alice", "x")) { false }!!.username)
        assertNull(w.services.users.signIn(AuthResult("aLICE", "x")) { false }, "but a third spelling is not guessed")
    }

    /** Checks slowly, as LDAP does, and counts the passwords it was asked about. */
    private class SlowProvider : AuthProvider {
        val checked = AtomicInteger()
        override val name = "slow"
        override fun authenticate(username: String, password: String): AuthResult? { checked.incrementAndGet(); Thread.sleep(150); return null }
    }

    @Test
    fun `login tries at the same time cannot outnumber the limit`() = testApplication {
        val w = TestWorld(twoFactor = false).also { worlds += it }
        val slow = SlowProvider()
        val services = Services(w.cfg, w.services.db, w.github, w.git, w.launcher, auth = AuthService(listOf(slow)))
        application { agernModule(services) }
        val c = createClient { }
        val codes = coroutineScope { (1..30).map { async { c.send("/api/auth/login", """{"username":"alice","password":"guess$it"}""").status.value } }.awaitAll() }
        assertTrue(slow.checked.get() <= 5, "${slow.checked.get()} passwords were checked")
        assertEquals(setOf(401, 429), codes.toSet())
        services.stop()
    }

    @Test
    fun `closing an account ends its sessions, tokens and agents until it is opened again`() = testApplication {
        val w = TestWorld(twoFactor = false).also { worlds += it }
        val s = w.services
        application { agernModule(s) }
        val root = createClient { install(HttpCookies) }.also { it.send("/api/auth/login", """{"username":"root","password":"pw-r"}""") }
        val alice = createClient { install(HttpCookies) }.also { it.send("/api/auth/login", ALICE) }
        val u = w.user("alice")
        val token = McpAuthenticator.newToken()
        s.mcpTokens.create(u.id, "demo-app", "laptop", Tokens.sha256Hex(token), s.clock.instant(), s.clock.instant().plusSeconds(3600))
        val process = s.mcpRegistry.issue(dk.egernet.factory.mcp.McpGrant(null, u.id, "demo-app", null, emptySet()))
        suspend fun granted(t: String) = s.mcpAuth.authenticate(t, "192.0.2.1") is McpAuth.Granted
        assertTrue(granted(token) && granted(process))

        assertEquals(403, alice.send("/api/admin/users/${u.id}/disable").status.value)
        assertEquals(200, root.send("/api/admin/users/${u.id}/disable").status.value)
        assertEquals(401, alice.get("/api/me").status.value)
        assertFalse(granted(token) || granted(process))
        assertNull(s.access.client(u), "its GitHub token is not used any more, not even by what already runs")
        assertEquals(403, alice.send("/api/auth/login", ALICE).status.value)

        assertEquals(200, root.send("/api/admin/users/${u.id}/enable").status.value)
        assertTrue(granted(token))
        assertEquals(200, alice.send("/api/auth/login", ALICE).status.value)
        assertEquals(409, root.send("/api/admin/users/${s.users.byUsername("root")!!.id}/disable").status.value)
    }

    @Test
    fun `someone the login provider no longer knows is signed out, and an admin right ends with the setting`() {
        val gone = java.util.concurrent.atomic.AtomicReference<Boolean?>(true)
        val provider = object : AuthProvider {
            override val name = "directory"
            override fun authenticate(username: String, password: String): AuthResult? = null
            override fun exists(username: String): Boolean? = if (username == "alice") gone.get() else true
        }
        val w = TestWorld(twoFactor = false).also { worlds += it }
        val s = Services(w.cfg, w.services.db, w.github, w.git, w.launcher, auth = AuthService(listOf(provider)))
        val u = w.user("alice"); w.user("bob", admin = true); w.user("root", admin = true)
        s.webSessions.create(u.id, WebSessions.FULL, null, null)
        gone.set(null); repeat(3) { s.accounts.checkRemoved() }
        assertTrue(s.users.byId(u.id)!!.active, "a directory that does not answer removes nobody")
        gone.set(false); s.accounts.checkRemoved()
        assertTrue(s.users.byId(u.id)!!.active, "nor does a single miss")
        s.accounts.checkRemoved()
        assertFalse(s.users.byId(u.id)!!.active)
        assertTrue(s.webSessions.list(u.id).isEmpty())
        s.users.signIn(AuthResult("alice", "Alice")) { false }
        assertTrue(s.users.byId(u.id)!!.active, "back in the directory: the next login opens it")

        s.recoverAfterRestart()
        assertEquals(listOf("root"), s.users.all().filter { it.isAdmin }.map { it.username })
        s.stop()
    }
}
