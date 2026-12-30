package dk.egernet.factory

import dk.egernet.factory.api.UNPROVED_ROUTES
import dk.egernet.factory.auth.KnownDevices
import dk.egernet.factory.auth.WebSessions
import dk.egernet.factory.db.WebSession
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.security.Base32
import dk.egernet.factory.security.Tokens
import dk.egernet.factory.security.Totp
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.server.application.pluginOrNull
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Only a known computer may change anything (docs/ARCHITECTURE.md §4 "Known computers"). */
class KnownDevicesTest {
    private val clock = MutableClock(Instant.now())
    private val world = TestWorld(twoFactor = true, clock = clock)
    private val s = world.services
    private val alice = world.user("alice", admin = true)
    private val bob = world.user("bob")
    private val secret = Base32.decode(s.twoFactor.startEnrolment(alice).secret!!)
    /** Alice's browser: a session and a key Agern knows. */
    private val key = ComputerKey()
    private val session: Pair<String, WebSession>

    init {
        s.twoFactor.confirmEnrolment(s.users.byId(alice.id)!!, code(-30), dk.egernet.factory.auth.AuditFrom("192.0.2.1"))
        s.db.update("UPDATE users SET totp_enabled = true WHERE id = ?", bob.id)
        session = s.webSessions.create(alice.id, WebSessions.FULL, null, null, secondFactor = true)
        s.knownDevices.add(alice.id, KnownDevices.Key.of(key.spki), "192.0.2.1", "Browser")
    }

    @AfterTest fun tearDown() = world.close()

    private fun code(offset: Long = 0) = Totp.at(secret, Instant.now().epochSecond + offset)
    private fun wrongCode() = generateSequence(0) { it + 1 }.map { "%06d".format(it) }.first { c -> (-3L..3L).none { code(it * 30) == c } }

    private suspend fun HttpClient.call(
        method: String, path: String, body: String = "", proof: String? = null, cookie: String = session.first,
    ): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        header("Cookie", "agern_session=$cookie")
        header("X-Factory-Request", "1")
        proof?.let { header(KnownDevices.HEADER, it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }
    /** As the web does it. */
    private suspend fun HttpClient.signed(method: String, path: String, body: String = "", by: ComputerKey = key, of: Pair<String, WebSession> = session) =
        call(method, path, body, by.proof(method, path, body, of.second.id, clock.millis()), of.first)

    private suspend fun HttpResponse.code() =
        if (status.value < 400) null else AppJson.parseToJsonElement(bodyAsText()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
    private fun events(user: String = "alice") = s.auditLog.list(null, 200, user, null).map { it.event }

    private val prefs = "/api/me/preferences"
    private val change = """{"maxFixRounds":1}"""

    // ---- every route

    private fun nodes(n: RoutingNode): List<RoutingNode> = listOf(n) + n.children.flatMap(::nodes)

    @Test
    fun `every route that may change something asks for a known computer`() = testApplication {
        val routes = mutableListOf<RoutingNode>()
        application { agernModule(s); routes += nodes(pluginOrNull(RoutingRoot)!!) }
        val c = createClient { }
        startApplication()
        val reads = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)
        val changing = routes.mapNotNull { n -> (n.selector as? HttpMethodRouteSelector)?.method?.takeIf { it !in reads }?.let { it.value to n.parent.toString() } }.toSet()
        assertTrue(changing.size > 80, "${changing.size} routes found")

        // Pinned: whoever adds a route here, or a socket below, has to say why it needs no known computer.
        assertEquals(
            setOf("/api/auth/login", "/api/auth/totp", "/api/auth/totp/enroll", "/api/auth/logout", "/api/auth/device", "/api/internal/upgrade"),
            UNPROVED_ROUTES,
        )
        assertEquals(UNPROVED_ROUTES.map { "POST" to it }.toSet(), changing.filter { it.second in UNPROVED_ROUTES }.toSet())
        // Takes a bearer, never a cookie.
        assertEquals(setOf("POST" to "/mcp", "DELETE" to "/mcp"), changing.filter { !it.second.startsWith("/api/") }.toSet())

        for ((method, route) in changing.filter { it.second.startsWith("/api/") && it.second !in UNPROVED_ROUTES } + ("PATCH" to "/api/{...}")) {
            val path = route.replace(Regex("\\{(number|n)}"), "1").replace("{repo}", "demo-app").replace("{...}", "no/such/route")
                .replace(Regex("\\{[^}]*}"), UUID.randomUUID().toString())
            assertEquals("unknown_device", c.call(method, path, "{}").code(), "$method $path without a proof")
            assertNotEquals("unknown_device", c.signed(method, path, "{}").also { if (route == "/api/me/sessions" || "/me/devices" in route) restore() }.code(), "$method $path with one")
        }
        assertEquals(setOf("/api/ws/sessions/{id}", "/api/ws/feed"), routes.map { it.toString() }.filter { "/ws/" in it && "(" !in it && it.count { c -> c == '/' } >= 3 && it != "/api/ws/sessions" }.toSet())
    }

    /** After a call that signed alice out everywhere. */
    private fun restore() {
        s.knownDevices.add(alice.id, KnownDevices.Key.of(key.spki), null, null)
        if (s.webSessions.find(session.first) == null) s.db.update(
            "INSERT INTO web_sessions(id, public_id, user_id, stage, created_at, last_used_at, expires_at, second_factor_at) VALUES (?, ?, ?, 'full', ?, ?, ?, ?)",
            Tokens.sha256Hex(session.first), session.second.id, alice.id, clock.instant(), clock.instant(), clock.instant().plusSeconds(3600), clock.instant(),
        )
    }

    // ---- the proof

    @Test
    fun `a copied session cookie can read and nothing else`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        assertEquals(200, c.call("GET", "/api/me").status.value)
        for ((path, body) in listOf("/api/sessions/${chat.id}/input" to """{"text":"hi"}""", "/api/projects/demo-app/runs" to """{"issueNumber":1}""", "/api/projects/demo-app/sessions" to "{}")) {
            val r = c.call("POST", path, body)
            assertEquals(403, r.status.value)
            assertEquals("unknown_device", r.code(), path)
        }
        assertTrue(s.runs.list("demo-app", activeOnly = false).isEmpty())
        assertTrue(s.events.list(chat.id, 0, 10).isEmpty())
        assertEquals(1, events().count { it == "device_refused" }, "once a minute, however many")
    }

    @Test
    fun `only the signed request itself is accepted, once and soon`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        fun proof(
            by: ComputerKey = key, method: String = "PUT", path: String = prefs, body: String = change, of: UUID = session.second.id, at: Duration = Duration.ZERO,
        ) = by.proof(method, path, body, of, clock.instant().plus(at).toEpochMilli())
        suspend fun refused(why: String, proof: String?) = assertEquals("unknown_device", c.call("PUT", prefs, change, proof).code(), why)

        val good = proof()
        assertEquals(200, c.call("PUT", prefs, change, good).status.value)
        refused("used before", good)
        refused("no proof", null)
        refused("garbage", "a.b.c")
        refused("no signature", good.substringBeforeLast('.') + ".")
        refused("a key nobody registered", proof(by = ComputerKey()))
        val bobs = ComputerKey().also { s.knownDevices.add(bob.id, KnownDevices.Key.of(it.spki), null, null) }
        refused("another user's key", proof(by = bobs))
        refused("alice's key id over bob's signature", key.id + "." + proof(by = bobs).substringAfter('.'))
        refused("another method", proof(method = "POST"))
        refused("another path", proof(path = "/api/me/claude-credential"))
        refused("another query", proof(path = "$prefs?x=1"))
        refused("another body", proof(body = """{"maxFixRounds":2}"""))
        refused("another session", proof(of = UUID.randomUUID()))
        clock.advance(Duration.ofMinutes(10))
        refused("too old", proof(at = Duration.ofMinutes(-6)))
        refused("from the future", proof(at = Duration.ofSeconds(30)))
        val (time, nonce) = proof().split('.').let { it[1] to it[2] }
        refused("a later time than was signed", proof(at = Duration.ofMinutes(-6)).split('.').let { listOf(it[0], time, it[2], it[3], it[4]).joinToString(".") })
        refused("another nonce than was signed", proof().split('.').let { listOf(it[0], it[1], nonce, it[3], it[4]).joinToString(".") })
        assertEquals(200, c.call("PUT", prefs, change, proof(at = Duration.ofMinutes(-4))).status.value, "a slow upload")
        assertEquals(1, s.preferences.dto(alice.id).overrides.maxFixRounds)
    }

    @Test
    fun `a proof does not outlive a restart that forgot it`() {
        val d = KnownDevices(dk.egernet.factory.db.KnownDeviceStore(s.db), clock)
        val p = key.proof("PUT", prefs, "", session.second.id, clock.millis())
        assertTrue(d.check(p, "PUT", prefs, session.second, null) is KnownDevices.Proved)
        clock.advance(Duration.ofSeconds(5))
        val restarted = KnownDevices(dk.egernet.factory.db.KnownDeviceStore(s.db), clock)
        assertEquals(KnownDevices.Refused("proof out of date"), restarted.check(p, "PUT", prefs, session.second, null))
    }

    @Test
    fun `an upload with another body than was signed leaves nothing behind`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        s.users.setGithub(alice.id, "alice", s.box.encrypt("fake-alice", "alice"))
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val attach = "/api/sessions/${chat.id}/attachments?name=a.txt"
        assertEquals("unknown_device", c.call("POST", attach, "evil", key.proof("POST", attach, "good", session.second.id, clock.millis())).code())
        assertTrue(s.attachments.store.forSession(chat.id, sentOnly = false).isEmpty())
        assertEquals(201, c.signed("POST", attach, "good").status.value)

        val created = c.signed("POST", "/api/projects/demo-app/file-uploads", """{"name":"sdk.bin","size":8,"sha256":"${Tokens.sha256Hex("goodgood")}"}""")
        assertEquals(201, created.status.value, created.bodyAsText())
        val id = AppJson.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        fun chunk(offset: Int) = "/api/projects/demo-app/file-uploads/$id?offset=$offset"
        assertEquals(200, c.signed("PUT", chunk(0), "good").status.value)
        assertEquals("unknown_device", c.call("PUT", chunk(4), "evil", key.proof("PUT", chunk(4), "good", session.second.id, clock.millis())).code())
        val part = Files.walk(s.projectFiles.root).use { w -> w.filter { id in it.toString() && Files.isRegularFile(it) }.toList() }.single()
        assertEquals("good", Files.readString(part), "the refused chunk is gone, the one before stays")
        assertEquals(200, c.signed("PUT", chunk(4), "good").status.value)
        assertEquals(200, c.signed("POST", "/api/projects/demo-app/file-uploads/$id/complete").status.value)
    }

    // ---- becoming known

    private suspend fun HttpClient.register(code: String, k: ComputerKey, of: Pair<String, WebSession> = session) =
        call("POST", "/api/auth/device", """{"code":"$code","deviceKey":"${k.spki}"}""", cookie = of.first)

    @Test
    fun `a code makes another computer known, and works once`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        val other = ComputerKey()
        clock.advance(Duration.ofMinutes(11))
        assertEquals("unknown_device", c.signed("POST", "/api/me/two-factor", by = other).code())
        assertEquals("invalid_code", c.register(wrongCode(), other).code())
        assertEquals("bad_request", c.call("POST", "/api/auth/device", """{"code":"${code()}"}""").code())
        assertEquals("bad_request", c.call("POST", "/api/auth/device", """{"code":"${code()}","deviceKey":"AAAA"}""").code())
        assertEquals("unknown_device", c.signed("PUT", prefs, change, by = other).code())
        val good = code()
        assertEquals(null, c.register(good, other).code())
        assertEquals(null, c.signed("PUT", prefs, change, by = other).code())
        assertEquals(null, c.signed("POST", "/api/me/two-factor", by = other).code(), "one code is also the step-up")
        assertEquals("invalid_code", c.register(good, ComputerKey()).code())
        val state = AppJson.parseToJsonElement(c.call("GET", "/api/auth/device?key=${other.id}").bodyAsText()).jsonObject
        assertEquals(listOf("true", session.second.id.toString()), listOf("known", "session").map { state[it]!!.jsonPrimitive.content })
        assertTrue("false" in c.call("GET", "/api/auth/device?key=${ComputerKey().id}").bodyAsText())
        assertTrue(events().containsAll(listOf("device_added", "device_refused", "totp_failed")), events().toString())
    }

    @Test
    fun `guessing codes ends in the lock of the second factor`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        val other = ComputerKey()
        val wrong = wrongCode()
        assertEquals(listOf(422, 422, 422, 422, 423), (1..5).map { c.register(wrong, other).status.value })
        assertEquals("locked", c.register(code(), other).code(), "the right code too")
        assertEquals("locked", c.signed("POST", "/api/auth/step-up", """{"code":"${code()}"}""").code(), "the same counter")
        assertEquals("unknown_device", c.signed("PUT", prefs, change, by = other).code())
        assertNull(s.users.byId(alice.id)!!.totpLockedUntil, "the owner elsewhere is not locked out")
    }

    private suspend fun ApplicationTestBuilder.signIn(deviceKey: ComputerKey?): Pair<String, WebSession> {
        val c = createClient { }
        fun HttpResponse.cookie() = headers.getAll("Set-Cookie")!!.first { it.startsWith("agern_session=") }.substringAfter('=').substringBefore(';')
        val pending = c.call("POST", "/api/auth/login", """{"username":"alice","password":"pw-a"}""", cookie = "").cookie()
        val done = c.call("POST", "/api/auth/totp", """{"code":"${code()}"${deviceKey?.let { ""","deviceKey":"${it.spki}"""" } ?: ""}}""", cookie = pending)
        assertEquals(200, done.status.value, done.bodyAsText())
        return done.cookie().let { it to s.webSessions.find(it)!! }
    }

    @Test
    fun `the code of a login makes the computer known`() = testApplication {
        application { agernModule(s) }
        val laptop = ComputerKey()
        val ws = signIn(laptop)
        assertEquals(null, createClient { }.signed("PUT", prefs, change, laptop, ws).code())
    }

    @Test
    fun `a login that sends no key can only read`() = testApplication {
        application { agernModule(s) }
        val ws = signIn(null)
        val c = createClient { }
        assertEquals(200, c.call("GET", "/api/me", cookie = ws.first).status.value)
        assertEquals("unknown_device", c.signed("PUT", prefs, change, ComputerKey(), ws).code())
    }

    // ---- being forgotten

    @Test
    fun `a computer is forgotten after thirty days without use and ninety in any case`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        suspend fun use(): String? {
            // Sessions are shorter than this: a new one each time.
            val ws = s.webSessions.create(alice.id, WebSessions.FULL, null, null, secondFactor = true)
            return c.signed("PUT", prefs, change, of = ws).code()
        }
        repeat(3) { clock.advance(Duration.ofDays(29)); assertEquals(null, use(), "day ${29 * (it + 1)}") }
        clock.advance(Duration.ofDays(3))
        assertEquals("unknown_device", use(), "ninety days after the code")

        s.knownDevices.add(alice.id, KnownDevices.Key.of(key.spki), null, null)
        assertEquals(null, use())
        clock.advance(Duration.ofDays(30))
        assertEquals("unknown_device", use(), "thirty days without use")
        assertTrue(s.knownDevices.list(alice.id).isEmpty())
        s.accounts.endExpiredSessions()
        assertTrue("device_removed" in events())
    }

    @Test
    fun `the list shows them and one can be removed, only by its user`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        val other = ComputerKey().also { s.knownDevices.add(alice.id, KnownDevices.Key.of(it.spki), "192.0.2.9", "Phone") }
        val bobs = ComputerKey().also { s.knownDevices.add(bob.id, KnownDevices.Key.of(it.spki), null, null) }
        val listed = AppJson.parseToJsonElement(c.call("GET", "/api/me/devices?key=${key.id}").bodyAsText()).jsonArray.map { it.jsonObject }
        assertEquals(mapOf("Browser" to "true", "Phone" to "false"), listed.associate { it["userAgent"]!!.jsonPrimitive.content to it["current"]!!.jsonPrimitive.content })
        assertEquals(null, c.signed("PUT", prefs, change, by = other).code())
        assertEquals("not_found", c.signed("DELETE", "/api/me/devices/${s.knownDevices.find(bob.id, bobs.id)!!.id}").code())
        assertEquals(204, c.signed("DELETE", "/api/me/devices/${s.knownDevices.find(alice.id, other.id)!!.id}").status.value)
        assertEquals("unknown_device", c.signed("PUT", prefs, change, by = other).code())
        assertEquals(null, c.signed("PUT", prefs, change).code())
        assertTrue("device_removed" in events())
    }

    @Test
    fun `signing out everywhere forgets every computer`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        assertEquals(204, c.signed("DELETE", "/api/me/sessions").status.value)
        val ws = s.webSessions.create(alice.id, WebSessions.FULL, null, null, secondFactor = true)
        assertEquals("unknown_device", c.signed("PUT", prefs, change, of = ws).code())
    }

    @Test
    fun `an admin's reset and a closed account forget them, a new authenticator app the others`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }
        fun bobsComputer() = ComputerKey().also { s.knownDevices.add(bob.id, KnownDevices.Key.of(it.spki), null, null) }
        bobsComputer()
        assertEquals(200, c.signed("POST", "/api/admin/users/${bob.id}/reset-2fa").status.value)
        assertTrue(s.knownDevices.list(bob.id).isEmpty())
        bobsComputer()
        assertEquals(200, c.signed("POST", "/api/admin/users/${bob.id}/disable").status.value)
        assertTrue(s.knownDevices.list(bob.id).isEmpty())
        assertEquals(2, events("bob").count { it == "device_removed" })

        s.knownDevices.add(alice.id, KnownDevices.Key.of(ComputerKey().spki), null, null)
        val fresh = Base32.decode(AppJson.parseToJsonElement(c.signed("POST", "/api/me/two-factor").bodyAsText()).jsonObject["secret"]!!.jsonPrimitive.content)
        assertEquals(200, c.signed("POST", "/api/me/two-factor/confirm", """{"code":"${Totp.at(fresh, Instant.now().epochSecond)}"}""").status.value)
        assertEquals(listOf(key.id), s.knownDevices.list(alice.id).map { it.keyId })
    }

    // ---- what is not a browser's change

    @Test
    fun `a socket only reads - what is sent into it changes nothing`() = testApplication {
        application { agernModule(s) }
        s.users.setGithub(alice.id, "alice", s.box.encrypt("fake-alice", "alice"))
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val socket = createClient { install(WebSockets) }.webSocketSession("/api/ws/sessions/${chat.id}") { header("Cookie", "agern_session=${session.first}") }
        repeat(3) { socket.send(Frame.Text("""{"text":"start something"}""")) }
        s.agents.publish(chat.id, "system", kotlinx.serialization.json.buildJsonObject { })
        val frame = withTimeout(5_000) { socket.incoming.receive() }
        assertTrue("system" in (frame as Frame.Text).readText())
        assertEquals(1, s.events.list(chat.id, 0, 10).size)
        // No socket reads frames. One that ever does must check a proof in them.
        assertFalse(Regex("\\bincoming\\b") in Files.readString(java.nio.file.Path.of("src/main/kotlin/dk/egernet/factory/api/Api.kt")))
    }

    @Test
    fun `an agent's own token needs no known computer`() = testApplication {
        application { agernModule(s) }
        s.users.setGithub(alice.id, "alice", s.box.encrypt("fake-alice", "alice"))
        s.knownDevices.removeAll(alice.id)
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val token = s.mcpRegistry.issue(McpGrant(chat.id, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS))
        val r = createClient { }.request("/mcp") {
            method = HttpMethod.Post
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"factory_create_issue","arguments":{"title":"From an agent","body":"b","kind":"task"}}}""")
        }
        assertEquals(200, r.status.value)
        assertTrue("Created issue" in r.bodyAsText(), r.bodyAsText())
    }
}
