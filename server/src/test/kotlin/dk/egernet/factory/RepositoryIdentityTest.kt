package dk.egernet.factory

import dk.egernet.factory.db.RepositoryStore
import dk.egernet.factory.flow.BuiltInFlows
import dk.egernet.factory.flow.FlowSource
import dk.egernet.factory.github.FakeGitHub
import dk.egernet.factory.github.Repositories
import dk.egernet.factory.mcp.McpAuth
import dk.egernet.factory.security.Tokens
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A name on GitHub may belong to another repository later (docs/ARCHITECTURE.md §4 "Repository identity"). */
class RepositoryIdentityTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val alice = world.user("alice", admin = true)

    @AfterTest fun tearDown() = world.close()

    private val oldId = world.github.repos["demo-app"]!!.id

    /** `demo-app` was deleted, and somebody made a repository of that name. */
    private fun replace(id: Long = 777, createdAt: Instant = Instant.now()) {
        world.github.repos["demo-app"] = FakeGitHub.Repo("demo-app", "another one", true, id = id, createdAt = createdAt)
        s.access.forgetRepo("demo-app")
    }

    private fun code(block: () -> Unit) = assertFailsWith<ApiException> { block() }.code

    private fun history(): UUID {
        val run = s.sessions.create("demo-app", "chat", "opus", "idle", alice.id, null).id
        s.projectSettings.put("demo-app", ProjectSettingsDto(mergePolicy = MergePolicy.OWNER_APPROVES), alice.id)
        s.db.update("INSERT INTO deploy_approvals(repo, sha256, content, approved_by) VALUES ('demo-app', 'x', 'targets: []', ?)", alice.id)
        s.db.update("INSERT INTO deploy_keys(repo, public_key, fingerprint, private_key_enc, created_by) VALUES ('demo-app', 'k', 'f', '\\x00', ?)", alice.id)
        return run
    }

    private fun approvals() = s.db.query("SELECT repo FROM deploy_approvals WHERE repo = 'demo-app'") { it.getString("repo") }.size

    private fun token(): String = ("agern_pat_" + Tokens.random(32)).also {
        s.mcpTokens.create(alice.id, "demo-app", "laptop", Tokens.sha256Hex(it), Instant.now(), Instant.now() + Duration.ofDays(1))
    }

    @Test
    fun `another repository under the name gets nothing until an admin decides`() {
        assertEquals(oldId, s.access.requireVisible(alice, "demo-app").id)
        history()
        val token = token()
        replace()
        assertEquals("repository_replaced", code { s.access.requireVisible(alice, "Demo-App") })
        assertFalse(s.access.canSee(alice, "demo-app"))
        assertTrue(runBlocking { s.factory.listProjects(alice) }.none { it.name == "demo-app" })
        // Whoever asks GitHub, also the pipeline with a client of its own.
        val client = s.access.requireClient(alice)
        assertNull(client.getRepo("test-org", "demo-app"))
        assertFailsWith<dk.egernet.factory.github.GitHubException> { client.listIssues("test-org", "demo-app", "open") }
        assertNull(s.access.visibleRepo(alice, "demo-app"))
        assertTrue(runCatching { runBlocking { s.deploys.status(alice, "demo-app") } }.isFailure)
        assertFalse(mcp(token), "the old project's token")
        assertEquals(listOf("demo-app"), s.repositories.blocked().map { it.name })
        assertEquals(1, s.auditLog.list(null, 10, null, "repository_blocked").size)
        // Somebody who cannot read the new one learns nothing about it.
        val bob = world.user("bob")
        world.github.repos["demo-app"] = world.github.repos["demo-app"]!!.copy(visibleTo = setOf("alice"))
        assertEquals("not_found", code { s.access.requireVisible(bob, "demo-app") })
        // It survives a restart.
        assertTrue(Repositories(RepositoryStore(s.db)).isBlocked("DEMO-APP"))
    }

    @Test
    fun `every call about a blocked repository is refused, and other failures pass unchanged`() {
        s.access.requireVisible(alice, "demo-app")
        history()
        replace()
        s.access.canSee(alice, "demo-app")
        val client = s.access.requireClient(alice)
        // checkRunsRefused and rememberCheckRunsRefused only read and write memory.
        val methods = dk.egernet.factory.github.GitHubClient::class.java.methods.filter { m ->
            !java.lang.reflect.Modifier.isStatic(m.modifiers) && m.parameterTypes.take(2) == listOf(String::class.java, String::class.java) &&
                m.name !in setOf("createOrgRepo", "createRepoFromTemplate", "getRepo", "checkRunsRefused", "rememberCheckRunsRefused")
        }
        assertTrue(methods.size > 40, "${methods.size}")
        for (m in methods) {
            val args = m.parameterTypes.mapIndexed { i, t ->
                when {
                    i == 0 -> "test-org"
                    i == 1 -> "demo-app"
                    t == String::class.java -> "x"
                    t == Int::class.java -> 1
                    t == Long::class.java -> 1L
                    t == Boolean::class.java -> false
                    t == List::class.java -> emptyList<String>()
                    else -> emptyMap<String, String>()
                }
            }
            val e = runCatching { m.invoke(client, *args.toTypedArray()) }.exceptionOrNull()?.cause
            assertEquals(404, (e as? dk.egernet.factory.github.GitHubException)?.status, m.name)
        }
        world.github.unreachable = true
        assertFailsWith<java.net.ConnectException> { client.getRepo("test-org", "web-shop") }
        assertFailsWith<java.net.ConnectException> { client.listOrgRepos("test-org") }
        world.github.unreachable = false
    }

    private fun mcp(token: String): Boolean = runBlocking { s.mcpAuth.authenticate(token, "192.0.2.1") } is McpAuth.Granted

    @Test
    fun `the old repository back under its name needs no decision`() {
        s.access.requireVisible(alice, "demo-app")
        history()
        val old = world.github.repos["demo-app"]!!
        replace()
        assertFalse(s.access.canSee(alice, "demo-app"))
        world.github.repos["demo-app"] = old
        s.access.forgetRepo("demo-app")
        assertTrue(s.access.canSee(alice, "demo-app"))
        assertTrue(s.repositories.blocked().isEmpty())
    }

    @Test
    fun `the same project keeps everything`() {
        s.access.requireVisible(alice, "demo-app")
        val chat = history()
        replace()
        s.access.canSee(alice, "demo-app")
        assertEquals("conflict", code { s.decideRepository("demo-app", 5, same = true) }, "decided about another repository")
        s.decideRepository("demo-app", 777, same = true)
        assertTrue(s.access.canSee(alice, "demo-app"))
        assertEquals("demo-app", s.sessions.get(chat)!!.repo)
        assertEquals(1, approvals())
        assertEquals("not_found", code { s.decideRepository("demo-app", 777, same = true) })
    }

    @Test
    fun `another project starts from nothing`() {
        s.access.requireVisible(alice, "demo-app")
        val chat = history()
        val token = token()
        val clone = Files.createDirectories(s.workspaces.mainDir("alice", "demo-app"))
        Files.writeString(clone.resolve("old.txt"), "old")
        val member = s.sessions.create("web-shop", "chat", "opus", "idle", alice.id, null, contextRepos = listOf("lib", "demo-app")).id
        val flow = s.flows.create("demo-app", "quick", "Quick", "", BuiltInFlows.standard, alice.id, FlowSource.UI).id!!
        s.projectSettings.setDefaultFlow("demo-app", flow, alice.id)
        replace()
        s.access.canSee(alice, "demo-app")
        s.decideRepository("demo-app", 777, same = false)

        assertEquals(777, s.access.requireVisible(alice, "demo-app").id)
        assertEquals(0, approvals())
        assertTrue(s.db.query("SELECT repo FROM deploy_keys") { it.getString("repo") }.isEmpty())
        assertEquals(MergePolicy.AUTOMATIC, s.projectSettings.get("demo-app").mergePolicy)
        assertFalse(mcp(token))
        assertFalse(Files.exists(clone))
        // The old data has a name nobody can open, also when a repository of that name turns up.
        val archived = s.sessions.get(chat)!!.repo
        assertTrue(archived.startsWith("demo-app.replaced-"), archived)
        assertFalse(s.access.canSee(alice, archived))
        world.github.repos[archived] = FakeGitHub.Repo(archived, null, false, id = 778)
        s.access.forgetRepo(archived)
        assertFalse(s.access.canSee(alice, archived))
        assertEquals("old", Files.readString(s.workspaces.mainDir("alice", archived).resolve("old.txt")))
        assertEquals(listOf("lib", archived), s.sessions.get(member)!!.contextRepos)
        assertEquals(listOf("standard"), s.flows.list("demo-app").map { it.key })
        assertNull(s.projectSettings.defaultFlowId("demo-app"))
        assertEquals(flow, s.flows.get(archived, "quick")!!.id)
        assertEquals(flow, s.projectSettings.defaultFlowId(archived))
    }

    @Test
    fun `data from before ids were recorded goes to a repository that is older, not to a younger one`() {
        history()
        assertTrue(s.access.canSee(alice, "demo-app"), "the fake repository is from 2020")
        assertEquals(oldId, s.repositories.get("demo-app")!!.githubId)
        s.db.update("DELETE FROM repositories")
        world.close()

        val w = TestWorld(twoFactor = false)
        try {
            val u = w.user("alice", admin = true)
            w.services.sessions.create("demo-app", "chat", "opus", "idle", u.id, null)
            w.github.repos["demo-app"] = FakeGitHub.Repo("demo-app", null, true, id = 777, createdAt = Instant.now() + Duration.ofHours(1))
            assertFalse(w.services.access.canSee(u, "demo-app"))
            assertNull(w.services.repositories.blocked().single().githubId)
            // Without any data there is nothing to protect.
            w.github.repos["web-shop"] = FakeGitHub.Repo("web-shop", null, true, id = 779, createdAt = Instant.now() + Duration.ofHours(1))
            assertTrue(w.services.access.canSee(u, "web-shop"))
        } finally {
            w.close()
        }
    }

    @Test
    fun `every column with a repository's name is known`() {
        val columns = s.db.query(
            """SELECT c.table_name, c.column_name FROM information_schema.columns c JOIN information_schema.tables t USING (table_schema, table_name)
               WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE' AND c.data_type = 'text' AND c.column_name LIKE '%repo%'""",
        ) { it.getString("table_name") to it.getString("column_name") }.toSet()
        val known = RepositoryStore.NAMED.toSet() + RepositoryStore.GRANTS.map { it to "repo" } + RepositoryStore.LISTED.map { it to "context_repos" }
        // head_repo: `owner/name` of a pull request's source, only shown.
        assertEquals(columns - ("release_pulls" to "head_repo"), known)
    }
}
