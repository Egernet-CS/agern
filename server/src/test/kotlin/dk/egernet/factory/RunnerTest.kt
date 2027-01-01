package dk.egernet.factory

import dk.egernet.factory.agent.AgentCommand
import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.agent.LaunchSpec
import dk.egernet.factory.github.ClaudeCredential
import dk.egernet.factory.runner.AgentStart
import dk.egernet.factory.runner.Bind
import dk.egernet.factory.runner.Envelope
import dk.egernet.factory.runner.Frame
import dk.egernet.factory.runner.FrameReader
import dk.egernet.factory.runner.FrameWriter
import dk.egernet.factory.runner.Hello
import dk.egernet.factory.runner.IdRange
import dk.egernet.factory.runner.McpSocket
import dk.egernet.factory.runner.Names
import dk.egernet.factory.runner.PodmanArgs
import dk.egernet.factory.runner.ProtocolException
import dk.egernet.factory.runner.RunnerClient
import dk.egernet.factory.runner.RunnerConfig
import dk.egernet.factory.runner.RunnerFiles
import dk.egernet.factory.runner.RunnerJson
import dk.egernet.factory.runner.RunnerLauncher
import dk.egernet.factory.runner.RunnerStore
import dk.egernet.factory.runner.RunnerUnavailable
import dk.egernet.factory.runner.Seccomp
import dk.egernet.factory.runner.SetEntry
import dk.egernet.factory.runner.UnixRunnerTransport
import dk.egernet.factory.runner.WorkPaths
import io.ktor.server.netty.Netty
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The parts of the runner that need no Podman; packaging/deb/isolation-test.sh tests the rest on a real host. */
class RunnerTest {
    private val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
    private val cfg = RunnerConfig(cgroupParent = "/x/containers")

    @Test
    fun `names are names and never paths`() {
        for (ok in listOf("alice/demo-app/main", "alice/demo-app/runs/$id", "alice/a.b/reviews/$id", "~scratch/$id")) assertEquals(ok, Names.work(ok))
        for (bad in listOf("", "/etc", "alice", "alice/x", "../x/main", "alice/../main", "alice/./main", "alice/x/main/", "alice/x/main\n", "alice/x/runs/1", "~scratch/x", "a/b/runs/$id/x", "alice/x y/main")) {
            assertFailsWith<ProtocolException>(bad) { Names.work(bad) }
        }
        for (bad in listOf("/etc/passwd", "../x", "a/../b", "a//b", "a/./b", "a\u0000b", "a\nb")) assertFailsWith<ProtocolException>(bad) { Names.relative(bad) }
        assertFailsWith<ProtocolException> { Names.relative("", allowEmpty = false) }
        for (bad in listOf("agern-agent-$id", "agern-tool-$id", "x", "agern-run-", "agern-run-x --privileged")) assertFailsWith<ProtocolException>(bad) { Names.sandbox(bad) }
        for (bad in listOf("--privileged", "-v", "a b", "")) assertFailsWith<ProtocolException>(bad) { Names.image(bad) }
        assertFailsWith<ProtocolException> { Names.env(mapOf("A" to "x\nB=y")) }
        assertFailsWith<ProtocolException> { Names.env(mapOf("A B" to "x")) }
        assertFailsWith<ProtocolException> { Names.labels(mapOf("other" to "x")) }
        for (bad in listOf("-x", "a..b", "a b", "a.lock", "a/")) assertFailsWith<ProtocolException>(bad) { Names.branch(bad) }
    }

    @Test
    fun `requests are strict`() {
        val text = RunnerJson.encodeToString(Envelope.serializer(), Envelope(2, Hello))
        assertEquals("""{"v":2,"request":{"op":"hello"}}""", text)
        assertFailsWith<SerializationException> { RunnerJson.decodeFromString(Envelope.serializer(), """{"v":2,"request":{"op":"podman","args":["ps"]}}""") }
        assertFailsWith<SerializationException> { RunnerJson.decodeFromString(Envelope.serializer(), """{"v":2,"request":{"op":"work.create","work":"a/b/main","mount":"/"}}""") }
        assertFailsWith<ProtocolException> { FrameReader(ByteArrayInputStream(byteArrayOf('H'.code.toByte(), 0x7f, 0, 0, 0))).next() }
        assertNull(FrameReader(ByteArrayInputStream(ByteArray(0))).next())
        val out = ByteArrayOutputStream()
        FrameWriter(out).write(Frame.STDIN, "abc".toByteArray(), 1, 2)
        assertEquals("bc", String(FrameReader(ByteArrayInputStream(out.toByteArray())).next()!!.data))
    }

    @Test
    fun `every work tree has ids of its own and none is the runner's user`() {
        fun ids(slot: Int, owner: Int) = PodmanArgs.idMap(slot, owner)
        for (owner in listOf(0, 1000, 999, 1001, 65535)) {
            val m = ids(3, owner)
            assertEquals(65536, m.sumOf { it.size })
            assertTrue(m.all { it.host >= 1 + 3 * 65536 && it.host + it.size <= 1 + 4 * 65536 }, "$m")
            // Container ids and runner ids are each used once.
            for (side in listOf<(IdRange) -> Int>({ it.container }, { it.host })) {
                val sorted = m.sortedBy(side)
                assertTrue(sorted.zipWithNext().all { (a, b) -> side(a) + a.size <= side(b) }, "$m")
            }
            val at = m.single { owner in it.container until it.container + it.size }
            assertEquals(PodmanArgs.owner(3), at.host + owner - at.container, "owner $owner is the tree's owner")
        }
    }

    @Test
    fun `agent containers have no privileges and all limits`() {
        val a = PodmanArgs.run(cfg, "n", 2, Path.of("/img"), emptyMap(), listOf(Bind(Path.of("/a"), "/b", readOnly = true)), "/w", Path.of("/env"), true, 1L shl 30, 2.0, 100, listOf("claude", "--x"))
        fun value(o: String) = a[a.indexOf(o) + 1]
        assertContains(a, "--read-only")
        assertEquals("all", value("--cap-drop"))
        assertContains(a, "no-new-privileges")
        assertContains(a, "seccomp=/run/agern-runner-podman/seccomp.json")
        assertEquals("1000:1000", value("--user"))
        assertEquals("/x/containers", value("--cgroup-parent"))
        assertEquals("${1L shl 30}", value("--memory")); assertEquals("${1L shl 30}", value("--memory-swap"))
        assertEquals("100", value("--pids-limit")); assertEquals("2", value("--cpus"))
        assertContains(value("--network"), "allow_host_loopback=false")
        assertEquals("/a:/b:ro,nosuid,nodev", value("--volume"))
        assertFalse(a.any { it.startsWith("--privileged") || "docker.sock" in it || "podman.sock" in it })
        // Everything after the image is the command: arguments cannot become options.
        assertEquals(listOf("/img", "claude", "--x"), a.takeLast(3))
        assertFailsWith<IllegalArgumentException> { PodmanArgs.run(cfg.copy(cgroupParent = null), "n", 2, Path.of("/img"), emptyMap(), emptyList(), "/w", null, true, 1, 1.0, 1, emptyList()) }
    }

    @Test
    fun `the seccomp profile forbids namespaces`() {
        val p = Seccomp.withoutNamespaces("""{"defaultAction":"SCMP_ACT_ERRNO","syscalls":[{"names":["read","clone","unshare","mount"],"action":"SCMP_ACT_ALLOW"},{"names":["setns"],"action":"SCMP_ACT_ALLOW"}]}""")
        val rules = AppJson.parseToJsonElement(p).jsonObject["syscalls"]!!.jsonArray.map { it.jsonObject }
        fun allowed(n: String) = rules.filter { r -> r["action"]!!.jsonPrimitive.content == "SCMP_ACT_ALLOW" && r["names"]!!.jsonArray.any { it.jsonPrimitive.content == n } }
        assertEquals(1, allowed("read").size)
        for (n in listOf("unshare", "mount", "setns", "clone3")) assertTrue(allowed(n).isEmpty(), n)
        assertTrue("args" in allowed("clone").single(), "clone only without new namespaces")
    }

    private fun spec(work: Path = WorkPaths.ROOT.resolve("alice/demo/main")) = LaunchSpec(
        sessionId = UUID.randomUUID(), kind = "chat", model = "opus", workDir = work, home = Path.of("/none"),
        identity = AgentIdentity("alice", "Alice", "alice", null, ClaudeCredential("oauth_token", "x")), interactive = true, mcpConfigJson = "{}",
    )

    @Test
    fun `without the runner no agent starts`() {
        val dir = Files.createTempDirectory("agern-runner")
        val client = RunnerClient(UnixRunnerTransport(dir.resolve("missing.sock")))
        val e = assertFailsWith<RunnerUnavailable> { RunnerLauncher(client, RunnerFiles(client, dir)).launch(spec()) }
        assertContains(e.message!!, "Nothing was started")
        assertContains(client.problem()!!, "not available")
    }

    @Test
    fun `repository settings are never loaded`() {
        val a = AgentCommand.args("claude", spec(), "/m.json")
        assertEquals("user", a[a.indexOf("--setting-sources") + 1])
        assertContains(a, "--strict-mcp-config")
    }

    @Test
    fun `host agents need the flag and are refused by an installed package`() {
        val dir = Files.createTempDirectory("agern-pkg")
        val jar = Files.createFile(dir.resolve("agern.jar"))
        assertFalse(Config.installed(jar))
        assertFalse(Config.installed(dir))
        Files.createFile(dir.resolve("VERSION"))
        assertTrue(Config.installed(jar), "beside the release files")
        assertTrue(Config.installed(Path.of("/usr/share/agern/agern.jar")))
        assertTrue(Config.installed(Path.of("/opt/agern/current/agern.jar")))
        assertTrue(Config.installed(null))
        val env = mapOf("FACTORY_MASTER_KEY" to java.util.Base64.getEncoder().encodeToString(ByteArray(32)), "FACTORY_GITHUB_ORG" to "x", "FACTORY_DB_URL" to "x")
        assertFalse(Config.fromEnv(env).devHostAgents)
        assertTrue(Config.fromEnv(env + ("FACTORY_DEV_HOST_AGENTS" to "true")).devHostAgents)
        assertFailsWith<IllegalArgumentException> { Config.fromEnv(env + ("FACTORY_DEV_HOST_AGENTS" to "yes")) }
    }

    @Test
    fun `slots are reused only when nothing is left, and homes belong to one role`() {
        val root = Files.createTempDirectory("agern-store")
        // Stands in for podman unshare: the ids do not matter here.
        fun store() = RunnerStore(cfg.copy(root = root, slots = 3)) { a ->
            when (a[0]) { "install" -> Files.createDirectories(Path.of(a.last())); "rm" -> Path.of(a.last()).toFile().deleteRecursively() }
            ""
        }
        val s = store()
        for (d in listOf("works", "state", "files", "drops", "trash")) assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve(d))), d)
        assertEquals(0, s.create("alice/x/runs/$id"))
        assertEquals(2, s.create("alice/x/main"))
        assertEquals(0, s.create("alice/x/runs/$id"), "the same again")
        assertEquals("alice/x/runs/$id", s.ofRun(id))
        val home = s.homeFor(0, id, "builder")
        assertEquals(home, s.homeFor(0, id, "builder"))
        assertFailsWith<dk.egernet.factory.runner.RunnerException> { s.homeFor(0, id, "code") }
        Files.writeString(s.tree(0).resolve("secret"), "x")
        assertEquals(0, store().find("alice/x/runs/$id"), "known after a restart")
        s.rename("alice/x/runs/$id", "alice/old/runs/$id")
        assertNull(s.find("alice/x/runs/$id"))
        assertEquals(0, store().find("alice/old/runs/$id"), "the new name is known after a restart")
        assertTrue(Files.exists(s.tree(0).resolve("secret")))
        assertFailsWith<dk.egernet.factory.runner.RunnerException> { s.rename("alice/old/runs/$id", "alice/x/main") }
        s.rename("alice/old/runs/$id", "alice/x/runs/$id")
        s.remove("alice/x/runs/$id")
        assertNull(s.find("alice/x/runs/$id"))
        assertEquals(0, s.create("bob/y/runs/$id"))
        assertTrue(Files.list(s.tree(0)).use { it.count() } == 0L)
        assertEquals(1, s.create("bob/z/runs/$id"))
        assertFailsWith<dk.egernet.factory.runner.RunnerException> { s.create("bob/w/main") }
    }

    @Test
    fun `a file set changes in place`() {
        val root = Files.createTempDirectory("agern-sets")
        val s = RunnerStore(cfg.copy(root = root)) { a -> Path.of(a.last()).toFile().deleteRecursively(); "" }
        fun blob(text: String): String {
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
            s.putBlob("r", sha) { p -> Files.writeString(p, text); sha }
            return sha
        }
        val a = blob("a"); val b = blob("b")
        s.createSet("r", "current", listOf(SetEntry("x.txt", a), SetEntry("d/y.txt", b)))
        val dir = s.setDir("r", "current")
        val key = Files.getAttribute(dir, "unix:ino")
        s.createSet("r", "current", listOf(SetEntry("x.txt", b)))
        assertEquals(key, Files.getAttribute(dir, "unix:ino"), "the directory is mounted in containers and stays")
        assertEquals("b", Files.readString(dir.resolve("x.txt")))
        assertFalse(Files.exists(dir.resolve("d")))
        assertFailsWith<ProtocolException> { s.createSet("r", "current", listOf(SetEntry("../x", a))) }
        assertFailsWith<dk.egernet.factory.runner.RunnerException> { s.putBlob("r", a) { p -> Files.writeString(p, "other"); b } }
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    fun `the socket for agents leads to the tools and to nothing else`() {
        val port = ServerSocket(0).use { it.localPort }
        val other = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(Netty, configure = {
            connector { host = "127.0.0.1"; this.port = port }
            connector { host = "127.0.0.1"; this.port = other }
        }) {
            onlyMcpOn(port)
            routing { get("/api/health") { call.respondText("health") }; post("/mcp") { call.respondText("tools") } }
        }.start()
        // A socket path must be short.
        val sock = Files.createTempDirectory(Path.of("/tmp"), "agern").resolve("m.sock")
        try {
            McpSocket(sock, port).use {
                fun ask(line: String): String = SocketChannel.open(StandardProtocolFamily.UNIX).use { c ->
                    c.connect(UnixDomainSocketAddress.of(sock))
                    c.write(ByteBuffer.wrap("$line HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()))
                    val out = ByteArrayOutputStream(); val b = ByteBuffer.allocate(4096)
                    while (c.read(b) >= 0) { out.write(b.array(), 0, b.position()); b.clear() }
                    out.toString()
                }
                assertContains(ask("POST /mcp"), "tools")
                for (p in listOf("/api/health", "/", "/mcp/../api/health", "/mcp/x", "//mcp", "/%6dcp/../api/health", "http://x/api/health")) assertContains(ask("GET $p"), "404", message = p)
            }
            assertEquals("health", java.net.URL("http://127.0.0.1:$other/api/health").readText())
        } finally {
            server.stop(0, 0)
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(20)
    fun `a connection is written while the other side reads it`() {
        val sock = Files.createTempDirectory(Path.of("/tmp"), "agern").resolve("m.sock")
        java.nio.channels.ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(sock)).use { l ->
            Thread {
                l.accept().use { c ->
                    val b = ByteBuffer.allocate(16)
                    while (c.read(b) >= 0) { b.flip(); c.write(b); b.clear() }
                }
            }.apply { isDaemon = true; start() }
            UnixRunnerTransport(sock).open().use { con ->
                val got = java.util.concurrent.CompletableFuture<ByteArray>()
                Thread { runCatching { got.complete(con.input.readNBytes(5)) }.onFailure { got.completeExceptionally(it) } }.apply { isDaemon = true; start() }
                Thread.sleep(300)
                con.output.write("hello".toByteArray()); con.output.flush()
                assertEquals("hello", String(got.get(10, java.util.concurrent.TimeUnit.SECONDS)))
            }
        }
    }

    @Test
    fun `an agent start request holds no host path`() {
        val r = AgentStart(session = id, role = "chat", work = "alice/x/main", home = id, tool = "claude", args = listOf("-p"))
        val fields = RunnerJson.encodeToJsonElement(AgentStart.serializer(), r).jsonObject
        assertTrue(fields.values.none { "/var/" in it.toString() })
    }
}
