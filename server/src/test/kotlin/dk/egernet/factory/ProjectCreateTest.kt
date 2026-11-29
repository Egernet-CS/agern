package dk.egernet.factory

import dk.egernet.factory.github.GitHubException
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `POST /api/projects` and `GET /api/project-options` (docs/ARCHITECTURE.md §8 "New project") against the fake GitHub. */
class ProjectCreateTest {
    private val world = TestWorld(twoFactor = false)
    @AfterTest fun tearDown() = world.close()

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient {
        install(HttpCookies)
        install(WebSockets)
    }

    private suspend fun HttpClient.postJson(path: String, body: String): HttpResponse = post(path) {
        header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body)
    }

    private suspend fun ApplicationTestBuilder.login(user: String, pw: String, token: String? = "fake-$user"): HttpClient {
        val c = browser()
        val r = c.postJson("/api/auth/login", """{"username":"$user","password":"$pw"}""")
        assertEquals(200, r.status.value, r.bodyAsText())
        if (token != null) {
            val t = c.put("/api/me/github-token") {
                header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"token":"$token"}""")
            }
            assertEquals(200, t.status.value, t.bodyAsText())
        }
        return c
    }

    private fun json(s: String) = AppJson.parseToJsonElement(s)

    private suspend fun HttpResponse.error(): Pair<Int, Pair<String, String>> {
        val e = json(bodyAsText()).jsonObject["error"]!!.jsonObject
        return status.value to (e["code"]!!.jsonPrimitive.content to e["message"]!!.jsonPrimitive.content)
    }

    private fun createActions() = world.github.actions.filter { it.startsWith("create-repo") }

    private fun auditDetails(event: String) =
        world.services.db.query("SELECT detail FROM auth_audit WHERE event = ? ORDER BY id", event) { it.getString("detail") }

    @Test
    fun `creates a repository with the defaults and the creator can open it`() = testApplication {
        application { agernModule(world.services) }
        val alice = login("alice", "pw-a")
        val r = alice.postJson("/api/projects", """{"name":"new-thing","description":"  A fresh start  "}""")
        assertEquals(201, r.status.value, r.bodyAsText())
        val p = json(r.bodyAsText()).jsonObject
        assertEquals("new-thing", p["name"]!!.jsonPrimitive.content)
        assertEquals("test-org/new-thing", p["fullName"]!!.jsonPrimitive.content)
        assertEquals("A fresh start", p["description"]!!.jsonPrimitive.content)
        assertEquals("true", p["private"]!!.jsonPrimitive.content)
        assertEquals("main", p["defaultBranch"]!!.jsonPrimitive.content)

        val repo = world.github.repos.getValue("new-thing")
        assertTrue(repo.private)
        assertTrue("README.md" in repo.files, "readme defaults to on")
        assertEquals(listOf("create-repo new-thing private"), createActions())
        assertEquals(200, alice.get("/api/projects/new-thing").status.value)
        assertEquals(listOf("test-org/new-thing (private)"), auditDetails("project_created"))

        // With a .gitignore, a license, no README, public.
        val r2 = alice.postJson(
            "/api/projects", """{"name":"Open.Lib_2","visibility":"public","readme":false,"gitignore":"Kotlin","license":"mit"}""",
        )
        assertEquals(201, r2.status.value, r2.bodyAsText())
        val files = world.github.repos.getValue("Open.Lib_2").files.keys
        assertEquals(setOf(".gitignore", "LICENSE"), files)
        assertEquals("false", json(r2.bodyAsText()).jsonObject["private"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the project frame reaches viewers who can see the repository only`() = testApplication {
        application { agernModule(world.services) }
        val alice = login("alice", "pw-a")
        // bob's token can read public repositories only: alice's private repository stays hidden from him.
        val bob = login("bob", "pw-b", token = "fake-bob~read:org,public_repo")
        val aliceFeed = alice.webSocketSession("/api/ws/feed")
        val bobFeed = bob.webSocketSession("/api/ws/feed")
        withTimeout(10_000) { while (world.services.bus.feedSubscribers.value < 2) delay(10) }

        suspend fun nextProject(ws: DefaultClientWebSocketSession, ms: Long = 10_000): JsonObject? = withTimeoutOrNull(ms) {
            while (true) {
                val f = ws.incoming.receive() as? Frame.Text ?: continue
                val o = json(f.readText()).jsonObject
                if (o["type"]!!.jsonPrimitive.content == "project") return@withTimeoutOrNull o
            }
            @Suppress("UNREACHABLE_CODE") null
        }

        assertEquals(201, alice.postJson("/api/projects", """{"name":"secret-x"}""").status.value)
        // A failed creation emits nothing.
        assertEquals(409, alice.postJson("/api/projects", """{"name":"demo-app","visibility":"public"}""").status.value)
        assertEquals(201, alice.postJson("/api/projects", """{"name":"open-x","visibility":"public"}""").status.value)

        val a1 = nextProject(aliceFeed)!!
        assertEquals("secret-x", a1["repo"]!!.jsonPrimitive.content)
        assertEquals("secret-x", a1["project"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("open-x", nextProject(aliceFeed)!!["repo"]!!.jsonPrimitive.content)
        // bob's first project frame is the public one.
        assertEquals("open-x", nextProject(bobFeed)!!["repo"]!!.jsonPrimitive.content)
        assertNull(nextProject(bobFeed, 500), "no frame for the private repository")
        aliceFeed.close(); bobFeed.close()
    }

    @Test
    fun `taken and invalid names`() = testApplication {
        application { agernModule(world.services) }
        val alice = login("alice", "pw-a")
        val bob = login("bob", "pw-b")
        for ((c, name) in listOf(alice to "demo-app", alice to "Demo-App", bob to "private-lab")) {
            val (status, err) = c.postJson("/api/projects", """{"name":"$name"}""").error()
            assertEquals(409, status, name)
            assertEquals("repo_name_taken", err.first)
            assertTrue("already exists in test-org" in err.second, err.second)
        }
        for (name in listOf("", "..", ".", "a b", "x".repeat(101), "x.git", "X.GIT", "a/b")) {
            val (status, err) = alice.postJson("/api/projects", """{"name":"$name"}""").error()
            assertEquals(422, status, name)
            assertEquals("invalid_repo_name", err.first, name)
        }
        assertTrue(createActions().isEmpty())
        assertTrue(auditDetails("project_created").isEmpty())
    }

    @Test
    fun `bad inputs are refused before GitHub is asked`() = testApplication {
        application { agernModule(world.services) }
        val alice = login("alice", "pw-a")
        for (body in listOf(
            """{"name":"ok-1","description":"two\nlines"}""",
            """{"name":"ok-1","description":"${"d".repeat(351)}"}""",
            """{"name":"ok-1","visibility":"secret"}""",
            """{"name":"ok-1","gitignore":"../x"}""",
            """{"name":"ok-1","license":"m i t"}""",
            """{"name":"ok-1","template":"demo-app","gitignore":"Kotlin"}""",
            """{"name":"ok-1","template":"demo-app","license":"mit"}""",
        )) assertEquals(400, alice.postJson("/api/projects", body).status.value, body)
        assertTrue(createActions().isEmpty())
    }

    @Test
    fun `forbidden, missing scope and visibility`() = testApplication {
        application { agernModule(world.services) }
        world.github.createRepoForbiddenFor += "alice"
        val alice = login("alice", "pw-a")
        val (s1, e1) = alice.postJson("/api/projects", """{"name":"nope"}""").error()
        assertEquals(403, s1)
        assertEquals("repo_create_forbidden", e1.first)
        assertTrue("organization owner" in e1.second, e1.second)
        assertTrue("You need admin access" in e1.second, e1.second)
        world.github.createRepoForbiddenFor.clear()

        val noScope = login("alice", "pw-a", token = "fake-alice~read:org")
        val (s2, e2) = noScope.postJson("/api/projects", """{"name":"nope"}""").error()
        assertEquals(403, s2)
        assertEquals("github_scope_missing", e2.first)
        assertTrue("`repo`" in e2.second, e2.second)

        val publicOnly = login("alice", "pw-a", token = "fake-alice~read:org,public_repo")
        assertEquals("github_scope_missing", publicOnly.postJson("/api/projects", """{"name":"nope"}""").error().second.first)
        assertEquals(201, publicOnly.postJson("/api/projects", """{"name":"pub-ok","visibility":"public"}""").status.value)

        val full = login("alice", "pw-a")
        val (s3, e3) = full.postJson("/api/projects", """{"name":"inner","visibility":"internal"}""").error()
        assertEquals(403, s3)
        assertEquals("visibility_not_allowed", e3.first)
        assertTrue("does not allow you to create internal repositories" in e3.second, e3.second)
        world.github.internalSupported = true
        assertEquals(201, full.postJson("/api/projects", """{"name":"inner","visibility":"internal"}""").status.value)
        assertEquals("internal", world.github.repos.getValue("inner").visibility)
        assertEquals(listOf("test-org/pub-ok (public)", "test-org/inner (internal)"), auditDetails("project_created"))
    }

    @Test
    fun `templates`() = testApplication {
        application { agernModule(world.services) }
        world.github.setFile("demo-app", "src/app.kt", "fun main() {}")
        val alice = login("alice", "pw-a")
        val r = alice.postJson("/api/projects", """{"name":"from-tpl","description":"copy","template":"demo-app","visibility":"public"}""")
        assertEquals(201, r.status.value, r.bodyAsText())
        assertEquals("fun main() {}", world.github.repos.getValue("from-tpl").files["src/app.kt"])
        assertEquals(listOf("create-repo from-tpl from demo-app"), createActions())
        assertEquals(listOf("test-org/from-tpl (public, from template demo-app)"), auditDetails("project_created"))

        for (t in listOf("no-such-repo", "private-lab", "../x")) {
            val (s, e) = alice.postJson("/api/projects", """{"name":"t2","template":"$t"}""").error()
            assertEquals(422, s, t)
            assertEquals("template_not_found", e.first, t)
        }
        val (s, e) = alice.postJson("/api/projects", """{"name":"t2","template":"demo-app","visibility":"internal"}""").error()
        assertEquals(422, s)
        assertEquals("visibility_not_allowed", e.first)
        // Name taken, reported by /generate with string errors.
        assertEquals("repo_name_taken", alice.postJson("/api/projects", """{"name":"FROM-TPL","template":"demo-app"}""").error().second.first)
    }

    @Test
    fun `GitHub unavailable and no token`() = testApplication {
        application { agernModule(world.services) }
        val alice = login("alice", "pw-a")
        val none = login("root", "pw-r", token = null)
        assertEquals("forbidden", none.postJson("/api/projects", """{"name":"x1"}""").error().second.first)
        assertEquals(403, none.get("/api/project-options").status.value)

        world.github.serverError = 503
        val (s1, e1) = alice.postJson("/api/projects", """{"name":"x1"}""").error()
        assertEquals(502, s1)
        assertEquals("github_error", e1.first)
        world.github.serverError = null
        world.github.unreachable = true
        val (s2, e2) = alice.postJson("/api/projects", """{"name":"x1"}""").error()
        assertEquals(502, s2)
        assertEquals("github_unreachable", e2.first)
        world.github.unreachable = false
        assertTrue(createActions().isEmpty())
    }

    @Test
    fun `project options`() = testApplication {
        application { agernModule(world.services) }
        val alice = login("alice", "pw-a")
        val o = json(alice.get("/api/project-options").bodyAsText()).jsonObject
        assertEquals("test-org", o["org"]!!.jsonPrimitive.content)
        assertEquals(listOf("private", "public"), o["visibilities"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("Kotlin" in o["gitignoreTemplates"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("mit" in o["licenses"]!!.jsonArray.map { it.jsonObject["key"]!!.jsonPrimitive.content })
        assertEquals(listOf("demo-app"), o["templates"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        val names = o["existingNames"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("private-lab" in names && "demo-app" in names)

        world.github.internalSupported = true
        val o2 = json(alice.get("/api/project-options").bodyAsText()).jsonObject
        assertEquals(listOf("private", "internal", "public"), o2["visibilities"]!!.jsonArray.map { it.jsonPrimitive.content })

        val bob = login("bob", "pw-b")
        val bobNames = json(bob.get("/api/project-options").bodyAsText()).jsonObject["existingNames"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse("private-lab" in bobNames, "only what bob's token lists")
    }

    @Test
    fun `mapping GitHub refusals`() {
        fun map(status: Int, msg: String, details: List<String> = emptyList(), vis: String = "private", scope: Boolean = false) =
            repoCreateFailure(GitHubException(status, msg, details = details), "acme", "x", vis, scope)

        val taken = map(422, "GitHub create repository failed: 422 Repository creation failed.", listOf("name: name already exists on this account"))
        assertEquals(HttpStatusCode.Conflict to "repo_name_taken", taken.status to taken.code)
        val takenTpl = map(422, "Unprocessable", listOf("Could not clone: Name already exists on this account"))
        assertEquals("repo_name_taken", takenTpl.code)
        val badName = map(422, "Repository creation failed.", listOf("name: name is too long"))
        assertEquals("invalid_repo_name", badName.code)
        assertTrue("name is too long" in badName.message, badName.message)
        val vis = map(422, "Repository creation failed.", listOf("visibility: can't be internal"), vis = "internal")
        assertEquals(HttpStatusCode.Forbidden to "visibility_not_allowed", vis.status to vis.code)
        assertEquals("github_scope_missing", map(404, "Not Found", scope = true).code)
        val forbidden = map(403, "GitHub create repository failed: 403 Resource not accessible by personal access token")
        assertEquals("repo_create_forbidden", forbidden.code)
        assertTrue("(GitHub: Resource not accessible by personal access token)" in forbidden.message, forbidden.message)
        assertFalse("create repository failed" in forbidden.message)
        val rate = map(403, "API rate limit exceeded for user ID 1.")
        assertEquals(HttpStatusCode.BadGateway to "github_error", rate.status to rate.code)
        assertEquals("github_error", map(429, "slow down, rate limit").code)
        assertEquals("github_error", map(503, "GitHub failed: …").code)
        assertEquals("github_token_invalid", map(401, "Bad credentials").code)
        val other = map(422, "Repository creation failed.", listOf("license_template: is not a valid license"))
        assertEquals("repo_create_rejected", other.code)
        assertTrue("license_template" in other.message)
        assertEquals("repo_create_rejected", map(422, "Validation Failed", listOf("code: custom")).code)
        // Tokens never reach the message.
        val leak = map(422, "Validation Failed", listOf("token ghp_abcdefghijklmnop1234 is odd"))
        assertFalse("ghp_abcdefghijklmnop1234" in leak.message)
    }
}
