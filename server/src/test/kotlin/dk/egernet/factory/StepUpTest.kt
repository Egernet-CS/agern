package dk.egernet.factory

import dk.egernet.factory.auth.WebSessions
import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.github.GhChangedFile
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What needs a fresh second factor besides a login (docs/ARCHITECTURE.md §4 "Step-up"). */
class StepUpTest {
    private val clock = MutableClock(Instant.now())
    private val world = TestWorld(twoFactor = true, clock = clock)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice", admin = true)
    private val cookie: String
    /** What the next run's branch changes. */
    private var changed = emptyList<GhChangedFile>()

    @AfterTest fun tearDown() = world.close()

    init {
        s.db.update("UPDATE users SET totp_enabled = true WHERE id = ?", alice.id)
        // Signed in with the second factor, eleven minutes ago.
        cookie = "agern_session=" + s.webSessions.create(alice.id, WebSessions.FULL, null, null, secondFactor = true).first
        clock.advance(Duration.ofMinutes(11))
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo the thing.")
                "builder" -> p.result("Built it.")
                "approver" -> p.also { s.runs.list("demo-app", activeOnly = true).forEach { gh.changedFiles.putIfAbsent("demo-app:${it.branch}", changed) } }.result(null, buildJsonObject { put("verdict", "APPROVE"); put("summary", "good") })
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "fine"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
    }

    private suspend fun HttpClient.call(method: String, path: String, body: String = "{}"): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        header("Cookie", cookie)
        header("X-Factory-Request", "1")
        contentType(ContentType.Application.Json)
        setBody(body)
    }
    private suspend fun HttpResponse.code() =
        if (status.value < 400) null else AppJson.parseToJsonElement(bodyAsText()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun waiting(title: String, vararg files: String): RunRecord {
        s.projectSettings.put("demo-app", ProjectSettingsDto(mergePolicy = MergePolicy.OWNER_APPROVES), alice.id)
        val issue = gh.addIssue("demo-app", title, "body").number
        changed = files.map { GhChangedFile(it) }
        val run = runBlocking { s.orchestrator.start(alice, "demo-app", issue, null) }
        return world.awaitRun(run.id, setOf(RunStatus.NEEDS_HUMAN, RunStatus.FAILED, RunStatus.MERGED)).also { assertEquals(RunStatus.NEEDS_HUMAN, it.status, it.error) }
    }

    @Test
    fun `every sensitive change asks for it`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }.known(s)
        val p = "/api/projects/demo-app"
        val id = java.util.UUID.randomUUID()
        for ((method, path) in listOf(
            "POST" to "$p/sandbox/approval", "POST" to "$p/deploy/approval", "POST" to "$p/deploy/key", "POST" to "$p/deploy/key/rotate",
            "POST" to "$p/sandbox-vm/approval", "PUT" to "$p/settings", "POST" to "/api/runs/$id/merge-anyway", "POST" to "/api/runs/$id/workflow-review/approve",
            "POST" to "/api/confirmations/$id/confirm", "POST" to "/api/me/mcp-tokens", "PUT" to "/api/me/github-token",
            "PUT" to "/api/me/claude-credential", "POST" to "/api/me/two-factor", "POST" to "/api/admin/users/$id/reset-2fa",
            "POST" to "/api/admin/users/$id/disable", "POST" to "/api/admin/users/$id/enable", "POST" to "/api/admin/repositories/demo-app",
        )) assertEquals("step_up_required", c.call(method, path).code(), "$method $path")
        // Taking something back does not.
        for ((method, path) in listOf("DELETE" to "$p/deploy/approval", "POST" to "/api/runs/$id/workflow-review/reject", "POST" to "/api/confirmations/$id/decline", "DELETE" to "/api/me/mcp-tokens/$id")) {
            assertFalse(c.call(method, path).code() == "step_up_required", "$method $path")
        }
    }

    @Test
    fun `an approval asks for it only when protected files change`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }.known(s)
        val plain = waiting("Plain", "src/App.kt")
        assertEquals(null, c.call("POST", "/api/runs/${plain.id}/approve").code())
        assertEquals(RunStatus.MERGED, world.awaitRun(plain.id, RunStatus.TERMINAL).status)

        val guarded = waiting("Guarded", ".github/workflows/ci.yml")
        assertEquals("step_up_required", c.call("POST", "/api/runs/${guarded.id}/approve").code())
        assertEquals("step_up_required", c.call("POST", "/api/runs/${guarded.id}/retry", """{"mode":"update"}""").code())
        assertEquals(0, gh.mergeCallsOf(guarded.prNumber!!))
        s.webSessions.secondFactorProved(s.webSessions.find(cookie.substringAfter('='))!!.id)
        assertEquals(null, c.call("POST", "/api/runs/${guarded.id}/approve").code())
        assertEquals(RunStatus.MERGED, world.awaitRun(guarded.id, RunStatus.TERMINAL).status)
        assertTrue(s.auditLog.list(null, 50, "alice", "run_approved").size == 2)
    }

    @Test
    fun `a typed command that merges asks for it too, in any spelling`() = testApplication {
        application { agernModule(s) }
        val c = createClient { }.known(s)
        val chat = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null)
        for (text in listOf("/factory approve 5", " /factory  approve 5", "/Factory Approve 5", "/factory release approve", "/factory retry 5 update")) {
            assertEquals("step_up_required", c.call("POST", "/api/sessions/${chat.id}/input", """{"text":"$text"}""").code(), text)
        }
        assertFalse(FactoryService.commandMayMerge("/factory status"))
        assertFalse(FactoryService.commandMayMerge("please /factory approve 5"))
    }
}
