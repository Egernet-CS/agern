package dk.egernet.factory

import dk.egernet.factory.db.ProjectSettingsStore
import dk.egernet.factory.mcp.McpAuthenticator
import dk.egernet.factory.security.Tokens
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A repository is the same project in any letter case (docs/ARCHITECTURE.md §6 "Merge policy"). */
class RepoNameCaseTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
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

    @Test
    fun `a run started with another spelling has the project's policy and name`() {
        s.projectSettings.put("demo-app", ProjectSettingsDto(mergePolicy = MergePolicy.OWNER_APPROVES), alice.id)
        val issue = world.github.addIssue("demo-app", "Case", "body").number
        val run = runBlocking { s.orchestrator.start(alice, "Demo-APP", issue, null) }
        assertEquals("demo-app", run.repo)
        assertEquals(MergePolicy.OWNER_APPROVES, run.mergePolicy)
        // The issue has one active run whatever the spelling.
        val second = runCatching { runBlocking { s.orchestrator.start(alice, "DEMO-app", issue, null) } }.exceptionOrNull() as ApiException
        assertEquals(409, second.status.value)
        world.awaitRun(run.id, setOf(RunStatus.NEEDS_HUMAN, RunStatus.MERGED, RunStatus.FAILED))
    }

    @Test
    fun `settings are found, replaced and listed without regard to case`() {
        val store = ProjectSettingsStore(s.db)
        store.put("Demo-App", ProjectSettingsDto(mergePolicy = MergePolicy.GITHUB), alice.id)
        assertEquals(MergePolicy.GITHUB, store.get("demo-app").mergePolicy)
        store.put("demo-app", ProjectSettingsDto(mergePolicy = MergePolicy.OWNER_APPROVES, maxBuildingReleases = 3), alice.id)
        assertEquals(MergePolicy.OWNER_APPROVES, store.get("DEMO-APP").mergePolicy)
        assertEquals(setOf("demo-app"), store.all().keys)
        assertEquals(3, s.releaseStore.buildingLimit("Demo-App"))
    }

    @Test
    fun `the web API and personal tokens use GitHub's spelling`() = testApplication {
        application { agernModule(s) }
        val c = createClient { install(HttpCookies) }
        c.post("/api/auth/login") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"username":"alice","password":"pw-a"}""")
        }
        val created = c.post("/api/projects/DEMO-app/releases") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"name":"r1"}""")
        }
        assertEquals(201, created.status.value, created.bodyAsText())
        assertEquals("demo-app", s.releaseStore.byName("demo-app", "r1")!!.repo)
        assertTrue("\"r1\"" in c.get("/api/projects/Demo-App/releases").bodyAsText())
        assertEquals(401, createClient { }.get("/api/projects/Demo-App").status.value)

        // A token stored before with another spelling.
        val secret = McpAuthenticator.newToken()
        s.mcpTokens.create(alice.id, "DEMO-APP", "old", Tokens.sha256Hex(secret), s.clock.instant(), s.clock.instant().plusSeconds(3600))
        val grant = runBlocking { s.mcpAuth.authenticate(secret, "local") } as dk.egernet.factory.mcp.McpAuth.Granted
        assertEquals("demo-app", grant.grant.repo)
    }

    @Test
    fun `the migration keeps the strictest of rows that differ only by case and archives the others`() {
        val source = java.nio.file.Paths.get(javaClass.getResource("/db/migration")!!.toURI())
        val dir = java.nio.file.Files.createTempDirectory("agern-migrations")
        val db = try {
            java.nio.file.Files.list(source).use { files ->
                files.filter { (Regex("^V(\\d+)__").find(it.fileName.toString())?.groupValues?.get(1)?.toInt() ?: 99) < 49 }
                    .forEach { java.nio.file.Files.copy(it, dir.resolve(it.fileName.toString())) }
            }
            TestDb.fresh(migrations = "filesystem:$dir")
        } finally {
            dir.toFile().deleteRecursively()
        }
        try {
            val user = UUID.randomUUID()
            db.update("INSERT INTO users(id, username, display_name) VALUES (?, 'k', 'K')", user)
            fun row(repo: String, policy: String, day: Int, reviewers: String = "") = db.update(
                "INSERT INTO project_settings(repo, merge_policy, reviewers, updated_by, updated_at) VALUES (?, ?, ?, ?, ?)",
                repo, policy, reviewers, user, java.time.Instant.parse("2026-01-0${day}T00:00:00Z"),
            )
            row("App", "automatic", 9); row("app", "owner_approves", 1, "carol"); row("APP", "owner_approves", 2, "dave")
            row("lib", "automatic", 1); row("Lib", "github", 1)
            row("single", "automatic", 1)
            org.flywaydb.core.Flyway.configure().dataSource(db.dataSource).locations(dk.egernet.factory.db.Db.MIGRATIONS).load().migrate()
            val kept = db.query("SELECT repo, merge_policy, reviewers FROM project_settings ORDER BY repo") { Triple(it.getString(1), it.getString(2), it.getString(3)) }
            assertEquals(setOf(Triple("APP", "owner_approves", "dave"), Triple("Lib", "github", ""), Triple("single", "automatic", "")), kept.toSet())
            val archived = db.query("SELECT repo, settings->>'merge_policy', settings->>'reviewers' FROM project_settings_archive") {
                Triple(it.getString(1), it.getString(2), it.getString(3))
            }
            assertEquals(setOf(Triple("App", "automatic", ""), Triple("app", "owner_approves", "carol"), Triple("lib", "automatic", "")), archived.toSet())
        } finally {
            (db.dataSource as java.io.Closeable).close()
        }
    }
}
