package dk.egernet.factory

import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.deploy.DeployDefinitions
import dk.egernet.factory.deploy.DeployManager
import dk.egernet.factory.github.GhChangedFile
import dk.egernet.factory.security.HiddenText
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.mcp.PersonalTokenRef
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What an MCP credential may only ask for, and how a person decides it (docs/ARCHITECTURE.md §7 "Confirmations"). */
class ConfirmationTest {
    private val clock = MutableClock(java.time.Instant.now())
    private val world = TestWorld(twoFactor = false, clock = clock)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")

    @AfterTest fun tearDown() = world.close()

    init {
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo the thing.")
                "builder" -> p.result("Built it.")
                "approver" -> p.result(null, buildJsonObject { put("verdict", "APPROVE"); put("summary", "good") })
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "fine"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
    }

    private val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
    private val chatToken = s.mcpRegistry.issue(McpGrant(chat.id, alice.id, "demo-app", null, McpRegistry.CHAT_TOOLS + DeployManager.TOOLS))
    private val personalToken =
        s.mcpRegistry.issue(McpGrant(null, alice.id, "demo-app", null, McpRegistry.PERSONAL_TOOLS, PersonalTokenRef(UUID.randomUUID(), "laptop")))

    private fun call(token: String, tool: String, args: JsonObject) = Mcp.call(world, token, tool, args)
    private fun approveRun(token: String, id: UUID) = call(token, "factory_approve_run", buildJsonObject { put("runId", id.toString()) })
    private fun list(u: UserRecord = alice) = runBlocking { s.confirmations.list(u) }
    private fun only() = list().single { it.status == ConfirmationStatus.PENDING }
    private fun confirm(id: String, u: UserRecord = alice) = runBlocking { s.confirmations.confirm(u, UUID.fromString(id)) }
    private fun code(block: () -> Unit) = assertFailsWith<ApiException> { block() }.let { it.status.value to it.code }

    private fun <T : Any> waitFor(get: () -> T?): T {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) { get()?.let { return it }; Thread.sleep(20) }
        error("timed out: ${list()}")
    }

    private fun waiting(title: String): RunRecord {
        s.projectSettings.put("demo-app", ProjectSettingsDto(mergePolicy = MergePolicy.OWNER_APPROVES), alice.id)
        val run = runBlocking { s.orchestrator.start(alice, "demo-app", gh.addIssue("demo-app", title, "body").number, null) }
        return world.awaitRun(run.id, setOf(RunStatus.NEEDS_HUMAN, RunStatus.FAILED, RunStatus.MERGED)).also { assertEquals(RunStatus.NEEDS_HUMAN, it.status, it.error) }
    }

    @Test
    fun `an agent's approval only asks, and the owner's confirmation merges exactly what was shown`() {
        for ((source, token) in mapOf("chat" to chatToken, "token" to personalToken)) {
            val run = waiting("From $source")
            val asked = approveRun(token, run.id)
            assertFalse(asked.isError, asked.text)
            assertTrue(asked.text.startsWith("Not done yet"), asked.text)
            assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
            assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
            // Asking again does not pile up.
            approveRun(token, run.id)
            val c = only()
            assertEquals(source, c.source)
            assertEquals(ConfirmationKind.APPROVE_RUN, c.kind)
            val details = c.details.associate { it.label to it.value }
            assertEquals(run.mergeTarget!!.headSha, details["Commit"])
            assertEquals("main", details["Into"])
            val done = confirm(c.id)
            assertEquals(ConfirmationStatus.DONE, done.status, done.result)
            assertEquals(RunStatus.MERGED, s.runs.get(run.id)!!.status)
            assertEquals(run.mergeTarget!!.headSha, gh.squashMergeShas[run.prNumber])
            // The agent can read the outcome.
            assertTrue("done" in call(token, "factory_confirmation_status", buildJsonObject { put("id", c.id) }).text)
            assertEquals(409 to "confirmation_decided", code { confirm(c.id) })
        }
    }

    @Test
    fun `a request lapses when the commit it names is not the pull request's head any more`() {
        val run = waiting("Moves")
        approveRun(chatToken, run.id)
        val c = only()
        gh.addCommit("demo-app", run.branch!!, "pushed later")
        val after = confirm(c.id)
        assertEquals(ConfirmationStatus.LAPSED, after.status, after.result)
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
        // A new request names the new commit and says that nobody reviewed it.
        approveRun(chatToken, run.id)
        val again = only()
        assertTrue(again.warnings.any { "have not looked at this commit" in it }, again.warnings.toString())
        // What Agern learns meanwhile ends it without anybody confirming.
        gh.setPullBase(run.prNumber, "develop")
        runBlocking { s.orchestrator.checkOutside(run.id, force = true) }
        assertEquals(ConfirmationStatus.LAPSED, list().single { it.id == again.id }.status)
        assertEquals(0, gh.mergeCallsOf(run.prNumber))
    }

    @Test
    fun `a request expires, can be declined, and only its owner sees it`() {
        val bob = world.user("bob")
        val run = waiting("Slow")
        approveRun(chatToken, run.id)
        val c = only()
        assertTrue(list(bob).isEmpty())
        assertEquals(404 to "not_found", code { confirm(c.id, bob) })
        clock.advance(Confirmations.TTL)
        assertEquals(409 to "confirmation_expired", code { confirm(c.id) })
        assertEquals(ConfirmationStatus.EXPIRED, list().single().status)
        approveRun(chatToken, run.id)
        val second = only()
        assertEquals(ConfirmationStatus.DECLINED, runBlocking { s.confirmations.decline(alice, UUID.fromString(second.id)) }.status)
        assertEquals(409 to "confirmation_decided", code { confirm(second.id) })
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
        assertEquals(0, gh.mergeCallsOf(run.prNumber!!))
    }

    @Test
    fun `a confirmation is used once, also when it is sent twice at the same time`() {
        ready()
        call(chatToken, "factory_deploy_exec", buildJsonObject { put("target", "kiosk"); put("command", "restart") })
        val id = only().id
        val results = runBlocking {
            (1..6).map { async(kotlinx.coroutines.Dispatchers.IO) { runCatching { s.confirmations.confirm(alice, UUID.fromString(id)) }.isSuccess } }.awaitAll()
        }
        assertEquals(1, results.count { it })
        waitFor { list().firstOrNull { it.id == id && it.status == ConfirmationStatus.DONE } }
        assertEquals(listOf("exec kiosk restart"), world.deployTransport.calls)
    }

    private val def = "targets:\n  kiosk:\n    host: kiosk.example.net\n    user: deploy\n    hostKey: ${HostKeys.ed25519()}\n"

    private fun ready(content: String = def) {
        world.deployFile(content)
        val root = world.user("root", admin = true)
        runBlocking {
            s.deploys.approve(root, "demo-app", DeployDefinitions.sha256(content))
            if (s.deploys.status(root, "demo-app").key == null) s.deploys.generateKey(root, "demo-app")
        }
    }

    @Test
    fun `a deploy runs only when confirmed, with the command, file and definition that were shown`() {
        ready()
        call(chatToken, "factory_deploy_exec", buildJsonObject { put("target", "kiosk"); put("command", "one\ntwo") })
        assertTrue(world.deployTransport.calls.isEmpty())
        val c = only()
        assertEquals("one\ntwo", c.details.single { it.label == "Command" }.value)
        assertEquals("kiosk (deploy@kiosk.example.net)", c.details.single { it.label == "Target" }.value)
        // Another approved definition since: not what was confirmed.
        ready(def.replace("kiosk.example.net", "other.example.net"))
        val changed = confirm(c.id)
        waitFor { list().firstOrNull { it.id == changed.id && it.status == ConfirmationStatus.LAPSED } }
        assertTrue(world.deployTransport.calls.isEmpty())

        val dir = Files.createDirectories(s.workspaces.mainDir("alice", "demo-app"))
        Files.writeString(dir.resolve("app.bin"), "version 1")
        val copy = buildJsonObject { put("target", "kiosk"); put("path", "app.bin"); put("dest", "/opt/") }
        call(chatToken, "factory_deploy_copy", copy)
        val file = only()
        Files.writeString(dir.resolve("app.bin"), "version 2")
        confirm(file.id)
        val lapsed = waitFor { list().firstOrNull { it.id == file.id && it.status == ConfirmationStatus.LAPSED } }
        assertTrue("app.bin changed" in lapsed.result!!, lapsed.result)
        assertTrue(world.deployTransport.copies.isEmpty())
        call(chatToken, "factory_deploy_copy", copy)
        confirm(only().id)
        waitFor { world.deployTransport.copies.singleOrNull() }
        assertEquals("version 2", world.deployTransport.copies.single().content.toString(Charsets.UTF_8))
    }

    /** The names of what a person could not see, as the tools must refuse it. */
    private val invisible = listOf(
        0x07, 0x0D, 0x1B, 0x7F, 0xA0, 0xAD, 0x61C, 0x200B, 0x200D, 0x200E, 0x200F, 0x2028, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2060,
        0x2066, 0x2067, 0x2068, 0x2069, 0x2800, 0x3164, 0xFE0F, 0xFEFF, 0xE0041,
    )

    @Test
    fun `a deploy whose command, path or destination has invisible characters is refused when it is asked for`() {
        ready()
        val dir = Files.createDirectories(s.workspaces.mainDir("alice", "demo-app"))
        for (cp in invisible) {
            val name = "U+%04X".format(cp)
            val c = String(Character.toChars(cp))
            val exec = call(chatToken, "factory_deploy_exec", buildJsonObject { put("target", "kiosk"); put("command", "echo ok${c}; reboot") })
            assertTrue(exec.isError && "$name at character 8" in exec.text, "$name: ${exec.text}")
            val dest = call(chatToken, "factory_deploy_copy", buildJsonObject { put("target", "kiosk"); put("path", "a"); put("dest", "/opt/a$c") })
            assertTrue(dest.isError && "dest must be" in dest.text, "$name: ${dest.text}")
        }
        // In a directory's name, and behind a link with an ordinary name.
        val hidden = Files.createDirectories(dir.resolve("a\u202Eb"))
        Files.writeString(hidden.resolve("app.bin"), "x")
        Files.createSymbolicLink(dir.resolve("plain.bin"), hidden.resolve("app.bin"))
        for (path in listOf("a\u202Eb/app.bin", "plain.bin")) {
            val r = call(chatToken, "factory_deploy_copy", buildJsonObject { put("target", "kiosk"); put("path", path); put("dest", "/opt/") })
            assertTrue(r.isError && "U+202E" in r.text, r.text)
        }
        assertTrue(list().isEmpty())
        // Several lines, tabs and other scripts are fine, and a long command is kept whole.
        val command = "if true; then\n\techo blåbær 日本 🚀\nfi\n" + "# padding\n".repeat(2000) + "echo last"
        val ok = call(chatToken, "factory_deploy_exec", buildJsonObject { put("target", "kiosk"); put("command", command) })
        assertFalse(ok.isError, ok.text)
        assertEquals(command, only().details.single { it.label == "Command" }.value)
    }

    @Test
    fun `hidden characters are written out and a cut text says so`() {
        assertEquals("a⟨U+000A⟩.claude/x⟨U+202E⟩", HiddenText.escape("a\n.claude/x\u202E"))
        assertEquals("⟨U+D800⟩", HiddenText.escape("\uD800"))
        assertEquals("U+E0041 at character 3", HiddenText.find("🚀a\uDB40\uDC41"))
        assertEquals(null, HiddenText.find("one\n\ttwo", "\n\t"))
        assertEquals("abc", HiddenText.cut("abc", 3))
        assertEquals("ab… (3 more characters not shown)", HiddenText.cut("abcde", 2))
        assertEquals("a… (2 more characters not shown)", HiddenText.cut("a🚀", 2))
    }

    @Test
    fun `a protected path cannot pass for two, or hide what it is`() {
        val run = waiting("Paths")
        gh.changedFiles["demo-app:${run.branch}"] = listOf(GhChangedFile(".claude/a\nREADME.md"), GhChangedFile(".agern/\u202Eab"))
        gh.addCommit("demo-app", run.branch!!, "more files")
        approveRun(chatToken, run.id)
        val c = only()
        assertEquals(".agern/⟨U+202E⟩ab\n.claude/a⟨U+000A⟩README.md", c.details.single { it.label == "Protected files" }.value)
        assertTrue(c.warnings.any { "normally invisible" in it }, c.warnings.toString())
        // The change itself is read on GitHub, for exactly the commit that is merged.
        val sha = c.details.single { it.label == "Commit" }.value
        assertEquals(run.prUrl!!.substringBefore("/pull/") + "/compare/main...$sha", c.details.single { it.label == "Read the changes" }.url)
    }

    @Test
    fun `no MCP credential decides a confirmation, over the web API or as a tool`() = testApplication {
        application { agernModule(s) }
        val run = waiting("Web")
        approveRun(chatToken, run.id)
        val id = only().id
        // No tool confirms.
        assertTrue(Mcp.tools(world, chatToken).none { it.contains("confirm") && it != "factory_confirmation_status" })
        val anonymous = createClient { }
        for (token in listOf(chatToken, personalToken)) {
            for (path in listOf("confirmations/$id/confirm", "confirmations/$id/decline", "runs/${run.id}/approve")) {
                val r = anonymous.post("/api/$path") {
                    header("X-Factory-Request", "1"); header("Authorization", "Bearer $token"); contentType(ContentType.Application.Json); setBody("{}")
                }
                assertEquals(401, r.status.value, path)
            }
            for (path in listOf("confirmations", "confirmations/$id/diff")) assertEquals(401, anonymous.get("/api/$path") { header("Authorization", "Bearer $token") }.status.value)
        }
        val c: HttpClient = createClient { install(HttpCookies) }
        c.post("/api/auth/login") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"username":"alice","password":"pw-a"}""")
        }
        assertEquals(200, c.get("/api/confirmations").status.value)
        assertEquals(404, c.get("/api/confirmations/$id/diff").status.value)
        // A bearer next to a web session is refused as well, and so is a request without the CSRF header.
        assertEquals(401, c.post("/api/confirmations/$id/confirm") { header("X-Factory-Request", "1"); header("Authorization", "Bearer $personalToken") }.status.value)
        assertEquals(403, c.post("/api/confirmations/$id/confirm").status.value)
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
        val done = c.post("/api/confirmations/$id/confirm") { header("X-Factory-Request", "1") }
        assertEquals(200, done.status.value, done.bodyAsText())
        assertEquals(RunStatus.MERGED, s.runs.get(run.id)!!.status)
    }

    @Test
    fun `what was running when the server stopped has an unknown outcome`() {
        val run = waiting("Restart")
        approveRun(chatToken, run.id)
        val id = only().id
        s.db.update("UPDATE confirmations SET status = 'running' WHERE id = ?", UUID.fromString(id))
        s.confirmations.recoverAfterRestart()
        val c = list().single()
        assertEquals(ConfirmationStatus.FAILED, c.status)
        assertTrue("restarted" in c.result!!)
    }
}
