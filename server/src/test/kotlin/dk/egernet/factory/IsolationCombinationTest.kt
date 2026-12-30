package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.deploy.DeployDefinitions
import dk.egernet.factory.deploy.DeployManager
import dk.egernet.factory.git.GitOps
import dk.egernet.factory.github.FakeGitHub
import dk.egernet.factory.mcp.McpAuth
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.runner.AgentStart
import dk.egernet.factory.runner.GitRun
import dk.egernet.factory.runner.secretsIn
import dk.egernet.factory.security.Redactor
import dk.egernet.factory.security.Tokens
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What only exists with agents at the runner and the login, redaction and confirmation rules together. */
class IsolationCombinationTest {
    private val runner = FakeRunner()
    private val fakeGit = FakeGitOps()
    /** Work trees are the runner's: nothing may be created at their paths on this host. */
    private val git = object : GitOps by fakeGit {
        override fun ensureClone(id: AgentIdentity, cloneUrl: String, dir: Path, home: Path, branch: String?) {
            runner.works += dk.egernet.factory.runner.WorkPaths.work(dir)
        }
        override fun createWorktree(id: AgentIdentity, mainDir: Path, worktree: Path, branch: String, baseBranch: String, home: Path, startFrom: String?): String {
            runner.works += dk.egernet.factory.runner.WorkPaths.work(worktree)
            return "origin/$baseBranch"
        }
    }
    private var tweak: (Config) -> Config = { it }
    private val world by lazy {
        TestWorld(twoFactor = false, tweak = tweak, gitOps = git, runner = runner.client)
    }
    private val s get() = world.services
    private val alice by lazy { world.user("alice") }
    private val secret = "sk-ant-oat-alice-secret"

    @AfterTest fun tearDown() { world.close(); runner.close() }

    private fun <T : Any> waitFor(what: String, get: () -> T?): T {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) { get()?.let { return it }; Thread.sleep(20) }
        error("timed out: $what")
    }

    private fun chat(): Pair<UUID, FakeRunner.Agent> {
        val id = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null).id
        s.agents.sendInput(alice, s.sessions.get(id)!!, "hello")
        return id to waitFor("the agent's first message") { runner.agents.lastOrNull { it.start.session == id.toString() && it.input.isNotEmpty() } }
    }

    private fun events(id: UUID) = s.db.query("SELECT payload::text AS p FROM events WHERE session_id = ? ORDER BY seq", id) { it.getString("p") }

    @Test
    fun `everything that comes back through the runner is redacted`() {
        val (id, a) = chat()
        assertTrue(a.start.env.values.any { secret in it }, "the agent has the credential")
        val line = """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"mine is $secret!"}]}}""" + "\n"
        // Cut in the middle of the secret: frames are no lines.
        val cut = line.indexOf(secret) + 9
        a.out(line.substring(0, cut)); a.out(line.substring(cut))
        a.out("no json $secret\n")
        a.err("warning: $secret on stderr\n")
        a.exit(3, "the tree of $secret is too large")
        val all = waitFor("the end") { events(id).takeIf { e -> e.any { "exited with code 3" in it } } }
        assertTrue(all.none { secret in it }, all.toString())
        assertTrue(all.any { "mine is [redacted]!" in it }, all.toString())
        assertTrue(all.any { "no json [redacted]" in it })
        assertTrue(all.any { "warning: [redacted] on stderr" in it && "the tree of [redacted] is too large" in it }, all.toString())
    }

    @Test
    fun `a refusal by the runner is redacted in the chat and in the run's error`() {
        runner.refuse = "podman failed: $secret"
        val id = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null).id
        s.agents.sendInput(alice, s.sessions.get(id)!!, "hello")
        val e = waitFor("the error") { events(id).firstOrNull { "Could not deliver" in it } }
        assertContains(e, "podman failed: [redacted]")
        val run = runBlocking { s.factory.startRun(alice, "demo-app", 1, null) }
        val done = world.awaitRun(UUID.fromString(run.id), setOf(RunStatus.FAILED, RunStatus.NEEDS_HUMAN))
        assertContains(done.error!!, "[redacted]")
        assertFalse(secret in done.error!!)
    }

    @Test
    fun `the runner's log knows the credentials of a request`() {
        val basic = java.util.Base64.getEncoder().encodeToString("x-access-token:abcdefgh12345678".toByteArray())
        val r = Redactor()
        val agent = AgentStart(session = "s", role = "codex", work = "w", home = "h", tool = "codex", args = emptyList(),
            env = mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "claude-value-1234", "LANG" to "en_US.UTF-8"),
            homeFiles = mapOf("auth.json" to """{"tokens":{"refresh":"refresh-value-1234567890"}}"""))
        val clone = GitRun(work = "w", args = listOf("fetch"), env = mapOf("GIT_CONFIG_VALUE_0" to "AUTHORIZATION: basic $basic", "GIT_AUTHOR_NAME" to "Alice Example"))
        (secretsIn(agent) + secretsIn(clone)).forEach(r::register)
        assertEquals("[redacted] [redacted] [redacted] en_US.UTF-8 Alice Example", r.redact("claude-value-1234 refresh-value-1234567890 $basic en_US.UTF-8 Alice Example"))
    }

    @Test
    fun `closing an account removes its containers and ends their access to the tools`() {
        val (id, a) = chat()
        val (other, b) = world.user("bob").let { bob ->
            val sid = s.sessions.create("demo-app", "chat", "opus", "idle", bob.id, null).id
            s.agents.sendInput(bob, s.sessions.get(sid)!!, "hello")
            sid to waitFor("bob's agent") { runner.agents.firstOrNull { it.start.session == sid.toString() && it.input.isNotEmpty() } }
        }
        val token = Regex("agern_mcp_[A-Za-z0-9_-]+").find(a.start.homeFiles.values.joinToString())!!.value
        fun granted() = runBlocking { s.mcpAuth.authenticate(token, "agent-container") } is McpAuth.Granted
        assertTrue(granted())
        s.users.setDisabled(alice.id, Instant.now())
        assertFalse(granted(), "refused before the container is gone")
        s.accountEnded(alice.id)
        waitFor("the container's end") { a.killed.takeIf { it } }
        waitFor("the status") { s.sessions.get(id)!!.takeIf { it.status == SessionStatus.STOPPED } }
        assertFalse(b.killed)
        assertTrue(s.agents.isLive(other))
        // Nothing starts for a closed account.
        val n = runner.agents.size
        val e = runCatching { s.agents.sendInput(s.users.byId(alice.id)!!, s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null), "again") }
        Thread.sleep(300)
        assertEquals(n, runner.agents.size, "$e")
    }

    @Test
    fun `an agent that was starting while its owner's account closed is removed`() {
        val u = alice
        // Closed by the database in the moment the chat begins to start.
        val id = s.sessions.create("demo-app", "chat", "opus", "idle", u.id, null).id
        s.db.update("CREATE FUNCTION close_it() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN UPDATE users SET disabled_at = now() WHERE id = NEW.owner_id; RETURN NEW; END'")
        s.db.update("CREATE TRIGGER close_it AFTER UPDATE ON agent_sessions FOR EACH ROW WHEN (NEW.status = 'starting') EXECUTE FUNCTION close_it()")
        s.agents.sendInput(u, s.sessions.get(id)!!, "hello")
        waitFor("the container's end") { runner.agents.firstOrNull()?.killed?.takeIf { it } }
    }

    private val def = "targets:\n  kiosk:\n    host: kiosk.example.net\n    user: deploy\n    hostKey: ${HostKeys.ed25519()}\n"

    @Test
    fun `a deploy copy sends the confirmed bytes of the runner's file or nothing`() {
        world.deployFile(def)
        val root = world.user("root", admin = true)
        runBlocking { s.deploys.approve(root, "demo-app", DeployDefinitions.sha256(def)); s.deploys.generateKey(root, "demo-app") }
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        val token = s.mcpRegistry.issue(McpGrant(chat.id, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS + DeployManager.TOOLS))
        runner.works += "alice/demo-app/main"
        val file = "alice/demo-app/main/app.bin"
        fun list() = runBlocking { s.confirmations.list(alice) }
        fun ask() = Mcp.call(world, token, "factory_deploy_copy", buildJsonObject { put("target", "kiosk"); put("path", "app.bin"); put("dest", "/opt/") })
            .also { assertFalse(it.isError, it.text) }.let { list().single { c -> c.status == ConfirmationStatus.PENDING } }
        fun confirm(id: String) = runBlocking { s.confirmations.confirm(alice, UUID.fromString(id)) }

        runner.files[file] = "version 1".toByteArray()
        val first = ask()
        // The same size, so that only the content tells.
        runner.files[file] = "version 2".toByteArray()
        confirm(first.id)
        val ended = waitFor("an outcome") { list().firstOrNull { it.id == first.id && it.status !in setOf(ConfirmationStatus.PENDING, ConfirmationStatus.RUNNING) } }
        assertEquals(ConfirmationStatus.LAPSED, ended.status, "$ended")
        assertTrue(world.deployTransport.copies.isEmpty())

        val second = ask()
        runner.reads.clear()
        confirm(second.id)
        waitFor("copied") { world.deployTransport.copies.singleOrNull() }
        assertEquals("version 2", world.deployTransport.copies.single().content.toString(Charsets.UTF_8))
        assertEquals(listOf(file), runner.reads.toList(), "read once: what was hashed is what was sent")
    }

    @Test
    fun `a replaced repository does not inherit the old one's work trees`() {
        val admin = world.user("alice", admin = true)
        s.access.requireVisible(admin, "demo-app")
        s.sessions.create("demo-app", "chat", "opus", "idle", admin.id, null)
        val run = UUID.randomUUID()
        runner.works += listOf("alice/demo-app/main", "bob/demo-app/runs/$run", "alice/web-shop/main")
        world.github.repos["demo-app"] = FakeGitHub.Repo("demo-app", "another one", true, id = 777, createdAt = Instant.now())
        s.access.forgetRepo("demo-app"); s.access.canSee(admin, "demo-app")
        s.decideRepository("demo-app", 777, same = false)
        val names = runner.works.sorted()
        assertEquals(3, names.size)
        assertTrue(names.any { Regex("alice/demo-app\\.replaced-\\d+/main").matches(it) }, "$names")
        assertTrue(names.any { Regex("bob/demo-app\\.replaced-\\d+/runs/$run").matches(it) }, "$names")
        assertContains(names, "alice/web-shop/main")
    }

    // ---------------------------------------------------------------- listeners

    private fun ask(port: Int, line: String, headers: List<String> = emptyList(), body: String = ""): String = Socket("127.0.0.1", port).use { c ->
        c.soTimeout = 10_000
        val all = listOf("$line HTTP/1.1", "Host: agern.example", "Connection: close", "Content-Type: application/json", "Content-Length: ${body.length}") + headers
        c.getOutputStream().apply { write((all.joinToString("\r\n") + "\r\n\r\n" + body).toByteArray()); flush() }
        c.getInputStream().readBytes().decodeToString()
    }
    private fun status(answer: String) = answer.substringAfter(' ').substringBefore(' ').toInt()

    private fun serving(block: (main: Int, containers: Int) -> Unit) {
        val containers = ServerSocket(0).use { it.localPort }
        val main = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(Netty, configure = {
            connector { host = "127.0.0.1"; port = main }
            connector { host = "127.0.0.1"; port = containers }
        }) { onlyMcpOn(containers); agernModule(s) }.start()
        try { block(main, containers) } finally { server.stop(0, 1000) }
    }

    private val https = listOf("X-Forwarded-Proto: https", "X-Forwarded-For: 192.0.2.7")
    private val login = """{"username":"alice","password":"pw-a"}"""
    private val csrf = "X-Factory-Request: 1"

    @Test
    fun `the containers' listener has the tools and nothing else, whatever a container claims`() {
        tweak = { it.copy(publicUrl = "https://agern.example") }
        val personal = "agern_pat_" + Tokens.random(32)
        s.mcpTokens.create(alice.id, "demo-app", "laptop", Tokens.sha256Hex(personal), Instant.now(), Instant.now() + Duration.ofDays(1))
        val process = s.mcpRegistry.issue(McpGrant(null, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS))
        val list = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        serving { main, containers ->
            for (p in listOf("/", "/api/health", "/api/auth/providers", "/api/internal/activity", "/api/ws/feed", "/index.html", "/mcp/", "//mcp", "/%6dcp", "/mcp/../api/health")) {
                assertEquals(404, status(ask(containers, "GET $p", https)), p)
            }
            val denied = ask(containers, "POST /api/auth/login", https + csrf, login)
            assertEquals(404, status(denied)); assertFalse("set-cookie" in denied.lowercase())
            assertEquals(200, status(ask(main, "POST /api/auth/login", https + csrf, login)), "the same through the proxy's listener")

            assertEquals(200, status(ask(containers, "POST /mcp", listOf("Authorization: Bearer $process"), list)))
            // A personal token needs HTTPS, which a container cannot claim.
            assertEquals(403, status(ask(containers, "POST /mcp", https + "Authorization: Bearer $personal", list)))
            assertEquals(200, status(ask(main, "POST /mcp", https + "Authorization: Bearer $personal", list)))
            // Failed guesses count for the containers, not for the address one of them names.
            repeat(30) { ask(containers, "POST /mcp", https + "Authorization: Bearer nonsense$it", list) }
            assertEquals(429, status(ask(containers, "POST /mcp", listOf("X-Forwarded-For: 192.0.2.99", "Authorization: Bearer nonsense"), list)))
            assertEquals(200, status(ask(main, "POST /mcp", https + "Authorization: Bearer $personal", list)))
            assertEquals(200, status(ask(containers, "POST /mcp", listOf("Authorization: Bearer $process"), list)), "a running agent is never throttled")
            s.users.setDisabled(alice.id, Instant.now())
            assertEquals(401, status(ask(containers, "POST /mcp", listOf("Authorization: Bearer $process"), list)), "asked again on every call")
        }
    }

    @Test
    fun `with a proxy secret a local process cannot pass for the proxy`() {
        val key = "k".repeat(40)
        tweak = { it.copy(publicUrl = "https://agern.example", proxySecret = key) }
        alice
        serving { main, _ ->
            assertEquals(403, status(ask(main, "POST /api/auth/login", https + csrf, login)))
            assertEquals(403, status(ask(main, "POST /api/auth/login", https + csrf + "X-Agern-Proxy: ${key.dropLast(1)}x", login)))
            assertEquals(403, status(ask(main, "POST /api/auth/login", https + csrf + listOf("X-Agern-Proxy: x", "X-Agern-Proxy: $key"), login)))
            assertEquals(200, status(ask(main, "POST /api/auth/login", https + csrf + "X-Agern-Proxy: $key", login)))
            assertEquals(200, status(ask(main, "GET /api/internal/activity")), "the upgrade timer is no proxy")
        }
        assertFalse(key in world.cfg.toString())
    }
}
