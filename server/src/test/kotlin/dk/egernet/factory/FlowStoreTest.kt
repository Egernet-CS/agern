package dk.egernet.factory

import dk.egernet.factory.db.FlowRecord
import dk.egernet.factory.db.FlowStore
import dk.egernet.factory.db.RoleContent
import dk.egernet.factory.flow.BuiltInFlows
import dk.egernet.factory.flow.CatalogStatus
import dk.egernet.factory.flow.FlowDefinition
import dk.egernet.factory.flow.FlowDefinitions
import dk.egernet.factory.flow.FlowSnapshot
import dk.egernet.factory.flow.FlowSource
import dk.egernet.factory.flow.FlowStep
import dk.egernet.factory.flow.OnSuccess
import dk.egernet.factory.flow.ParsedFlow
import dk.egernet.factory.flow.RoleAccess
import dk.egernet.factory.flow.RoleOutput
import dk.egernet.factory.flow.RoleSnapshot
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Project flows, their versions, a project's default and a run's snapshot (docs/ARCHITECTURE.md §6 "Flow definitions"). */
class FlowStoreTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val db = s.db
    private val flows: FlowStore = s.flows
    private val alice = world.user("alice").id

    @AfterTest fun tearDown() = world.close()

    private fun definition(title: String) = FlowDefinition(OnSuccess.OPEN_PR, listOf(FlowStep.Agent("build", title, role = "builder")))

    private fun create(key: String, repo: String = "demo-app", definition: FlowDefinition = definition("one")): FlowRecord =
        flows.create(repo, key, "Quick", "No review", definition, alice, FlowSource.UI)

    private fun propose(key: String, sessionId: UUID? = null): FlowRecord =
        flows.propose("demo-app", key, "Quick", "", definition("one"), alice, FlowSource.MCP, sessionId)

    private fun chat(): UUID = s.sessions.create("demo-app", "chat", "opus", "idle", alice, null).id

    private fun refused(status: Int, code: String, block: () -> Unit) {
        val e = assertFailsWith<ApiException> { block() }
        assertEquals(status to code, e.status.value to e.code, e.message)
    }

    /** Version, status of each version of [key]. */
    private fun versions(key: String) = flows.versions("demo-app", key).map { it.version to it.status }

    @Test
    fun `standard is first, reserved and read-only`() {
        create("quick")
        create("a-flow")
        val list = flows.list("demo-app")
        assertEquals(listOf("standard", "a-flow", "quick"), list.map { it.key })
        val standard = list.first()
        assertEquals(standard, flows.get("demo-app", "standard"))
        assertTrue(standard.builtIn && standard.id == null && standard.currentVersion == null && standard.status == CatalogStatus.ACTIVE)
        assertEquals(BuiltInFlows.standard.toJson(), flows.definition("demo-app", "standard"))
        assertTrue(flows.versions("demo-app", "standard").isEmpty())
        refused(404, "not_found") { flows.version("demo-app", "standard", 1) }

        refused(409, "key_reserved") { create("standard", repo = "web-shop") }
        refused(409, "key_reserved") { propose("standard") }
        refused(409, "built_in") { flows.addVersion("demo-app", "standard", definition("x"), alice) }
        refused(409, "built_in") { flows.proposeVersion("demo-app", "standard", definition("x"), alice, null) }
        refused(409, "built_in") { flows.accept("demo-app", "standard", alice) }
        refused(409, "built_in") { flows.reject("demo-app", "standard", alice) }
        refused(409, "built_in") { flows.archive("demo-app", "standard") }
    }

    @Test
    fun `a key is unique per project`() {
        create("quick")
        create("quick", repo = "web-shop")
        refused(409, "flow_key_taken") { create("quick") }
        refused(409, "flow_key_taken") { create("quick", repo = "Demo-App") }
        refused(409, "flow_key_taken") { propose("quick") }
        assertEquals("quick", flows.get("DEMO-APP", "quick")?.key)
        flows.archive("demo-app", "quick")
        refused(409, "flow_key_taken") { create("quick") }
        assertEquals(1, flows.versions("web-shop", "quick").size)
    }

    @Test
    fun `keys, names and descriptions are validated`() {
        for (key in listOf("", "Quick", "1st", "a b", "a".repeat(42))) refused(400, "bad_request") { create(key) }
        fun named(name: String, description: String = "") =
            flows.create("demo-app", "quick", name, description, definition("one"), alice, FlowSource.API)
        refused(400, "bad_request") { named(" ") }
        refused(400, "bad_request") { named("x".repeat(81)) }
        refused(400, "bad_request") { named("x", "x".repeat(2001)) }
        named("x".repeat(80), "x".repeat(2000))
    }

    @Test
    fun `a created flow is active, and every added version becomes current`() {
        val flow = create("quick")
        assertEquals(CatalogStatus.ACTIVE, flow.status)
        assertEquals(1, flow.currentVersion)
        assertEquals(FlowSource.UI, flow.createdVia)
        assertEquals(flow, flows.byId(flow.id!!))
        val added = flows.addVersion("Demo-App", "quick", definition("two"), alice)
        assertEquals(2, added.version)
        assertEquals(2, flows.get("demo-app", "quick")!!.currentVersion)
        assertEquals(listOf(1 to CatalogStatus.ACTIVE, 2 to CatalogStatus.ACTIVE), versions("quick"))
        assertEquals(definition("two").toJson(), flows.definition("demo-app", "quick"))
        assertEquals(definition("one").toJson(), flows.version("demo-app", "quick", 1).definition)
        refused(404, "not_found") { flows.version("demo-app", "quick", 3) }
        refused(409, "not_proposed") { flows.accept("demo-app", "quick", alice) }
        refused(409, "not_proposed") { flows.reject("demo-app", "quick", alice) }
    }

    @Test
    fun `unknown flows are not found`() {
        create("quick", repo = "web-shop")
        refused(404, "not_found") { flows.addVersion("demo-app", "quick", definition("x"), alice) }
        refused(404, "not_found") { flows.proposeVersion("demo-app", "quick", definition("x"), alice, null) }
        refused(404, "not_found") { flows.accept("demo-app", "quick", alice) }
        refused(404, "not_found") { flows.reject("demo-app", "quick", alice) }
        refused(404, "not_found") { flows.archive("demo-app", "quick") }
        refused(404, "not_found") { flows.versions("demo-app", "quick") }
        refused(404, "not_found") { flows.definition("demo-app", "quick") }
        assertNull(flows.get("demo-app", "quick"))
    }

    @Test
    fun `a proposed flow is accepted or rejected once`() {
        val chat = chat()
        val proposed = propose("quick", chat)
        assertEquals(CatalogStatus.PROPOSED, proposed.status)
        assertNull(proposed.currentVersion)
        assertEquals(chat, proposed.proposedBySessionId)
        assertEquals(listOf(1 to CatalogStatus.PROPOSED), versions("quick"))
        assertEquals(listOf("standard", "quick"), flows.list("demo-app").map { it.key })
        refused(404, "not_found") { flows.definition("demo-app", "quick") }
        refused(409, "not_active") { flows.addVersion("demo-app", "quick", definition("x"), alice) }
        refused(409, "not_active") { flows.proposeVersion("demo-app", "quick", definition("x"), alice, null) }
        refused(409, "not_active") { flows.archive("demo-app", "quick") }

        val rejected = flows.reject("demo-app", "quick", alice)
        assertEquals(CatalogStatus.REJECTED, rejected.status)
        assertNull(rejected.currentVersion)
        assertEquals(alice, rejected.decidedBy)
        assertNotNull(rejected.decidedAt)
        assertEquals(listOf(1 to CatalogStatus.REJECTED), versions("quick"))
        assertEquals(listOf("standard"), flows.list("demo-app", includeArchived = true).map { it.key })
        refused(409, "not_proposed") { flows.accept("demo-app", "quick", alice) }

        val second = propose("quick")
        val accepted = flows.accept("demo-app", "quick", alice)
        assertEquals(second.id, accepted.id)
        assertEquals(CatalogStatus.ACTIVE, accepted.status)
        assertEquals(1, accepted.currentVersion)
        assertEquals(alice, accepted.decidedBy)
        val version = flows.version("demo-app", "quick", 1)
        assertEquals(CatalogStatus.ACTIVE, version.status)
        assertEquals(alice, version.decidedBy)
        assertNotNull(version.decidedAt)
        refused(409, "not_proposed") { flows.reject("demo-app", "quick", alice) }
    }

    @Test
    fun `a proposed version waits next to the one in use`() {
        create("quick")
        val proposed = flows.proposeVersion("demo-app", "quick", definition("two"), alice, chat())
        assertEquals(2 to CatalogStatus.PROPOSED, proposed.version to proposed.status)
        val flow = flows.get("demo-app", "quick")!!
        assertEquals(CatalogStatus.ACTIVE to 1, flow.status to flow.currentVersion)
        assertEquals(definition("one").toJson(), flows.definition("demo-app", "quick"))
        refused(409, "proposal_pending") { flows.proposeVersion("demo-app", "quick", definition("x"), alice, null) }

        // Accepting wins over a version saved in the meantime.
        flows.addVersion("demo-app", "quick", definition("three"), alice)
        assertEquals(3, flows.get("demo-app", "quick")!!.currentVersion)
        val accepted = flows.accept("demo-app", "quick", alice)
        assertEquals(2, accepted.currentVersion)
        assertNull(accepted.decidedBy, "the flow itself was never proposed")
        assertEquals(definition("two").toJson(), flows.definition("demo-app", "quick"))

        flows.proposeVersion("demo-app", "quick", definition("four"), alice, null)
        val rejected = flows.reject("demo-app", "quick", alice)
        assertEquals(CatalogStatus.ACTIVE to 2, rejected.status to rejected.currentVersion)
        assertEquals(
            listOf(1 to CatalogStatus.ACTIVE, 2 to CatalogStatus.ACTIVE, 3 to CatalogStatus.ACTIVE, 4 to CatalogStatus.REJECTED), versions("quick"),
        )
        assertEquals(5, flows.addVersion("demo-app", "quick", definition("five"), alice).version)
    }

    @Test
    fun `an archived flow keeps its versions and takes no more`() {
        create("quick")
        flows.proposeVersion("demo-app", "quick", definition("two"), alice, null)
        assertTrue(flows.archive("demo-app", "quick").archived)
        assertTrue(flows.archive("demo-app", "quick").archived)
        assertEquals(listOf("standard"), flows.list("demo-app").map { it.key })
        assertEquals(listOf("standard", "quick"), flows.list("demo-app", includeArchived = true).map { it.key })
        assertEquals(2, flows.versions("demo-app", "quick").size)
        refused(409, "flow_archived") { flows.addVersion("demo-app", "quick", definition("x"), alice) }
        refused(409, "flow_archived") { flows.proposeVersion("demo-app", "quick", definition("x"), alice, null) }
        refused(409, "flow_archived") { flows.accept("demo-app", "quick", alice) }
        assertEquals(CatalogStatus.ACTIVE, flows.reject("demo-app", "quick", alice).status)
        refused(409, "not_proposed") { flows.accept("demo-app", "quick", alice) }
    }

    @Test
    fun `the database keeps versions as they were made`() {
        val id = create("quick").id!!
        val chat = chat()
        val other = chat()
        flows.proposeVersion("demo-app", "quick", definition("two"), alice, chat)
        val before = flows.versions("demo-app", "quick")
        fun fails(sql: String, vararg params: Any?) = assertFailsWith<SQLException>(sql) { db.update(sql, *params) }
        for (version in 1..2) {
            val where = "WHERE flow_id = ? AND version = $version"
            fails("UPDATE flow_versions SET definition = '{}' $where", id)
            // Equal as jsonb, but not the same text.
            fails("UPDATE flow_versions SET definition = jsonb_set(definition, '{formatVersion}', '1.0') $where", id)
            fails("UPDATE flow_versions SET version = 9 $where", id)
            fails("UPDATE flow_versions SET created_at = now() + interval '1 day' $where", id)
            fails("UPDATE flow_versions SET created_by = ? $where", world.user("bob").id, id)
            fails("UPDATE flow_versions SET proposed_by_session_id = ? $where", other, id)
            fails("DELETE FROM flow_versions $where", id)
        }
        fails("UPDATE flow_versions SET status = 'proposed' WHERE flow_id = ? AND version = 1", id)
        fails("UPDATE flow_versions SET decided_by = ? WHERE flow_id = ? AND version = 1", alice, id)
        fails("TRUNCATE flow_versions CASCADE")
        fails("DELETE FROM flows WHERE id = ?", id)
        assertEquals(before, flows.versions("demo-app", "quick"))

        // Deleting the chat that proposed it only removes the reference, before and after the decision.
        assertTrue(s.sessions.delete(chat))
        assertNull(flows.version("demo-app", "quick", 2).proposedBySessionId)
        flows.accept("demo-app", "quick", alice)
        flows.proposeVersion("demo-app", "quick", definition("three"), alice, other)
        flows.reject("demo-app", "quick", alice)
        assertTrue(s.sessions.delete(other))
        assertNull(flows.version("demo-app", "quick", 3).proposedBySessionId)
        fails("UPDATE flow_versions SET status = 'active' WHERE flow_id = ? AND version = 3", id)
    }

    @Test
    fun `versions added at the same time get numbers of their own`() {
        create("quick")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val added = pool.invokeAll((1..20).map { i -> Callable { flows.addVersion("demo-app", "quick", definition("v$i"), alice).version } }).map { it.get() }
            assertEquals((2..21).toList(), added.sorted())
        } finally {
            pool.shutdownNow()
        }
        assertEquals(21, flows.get("demo-app", "quick")!!.currentVersion)
    }

    @Test
    fun `a stored definition parses back`() {
        create("copy", definition = BuiltInFlows.standard)
        val parsed = FlowDefinitions.parse(flows.definition("demo-app", "copy"), s.roles::flowRole)
        assertEquals(ParsedFlow.Valid(BuiltInFlows.standard), parsed)
    }

    @Test
    fun `the project default is an active flow of the project, apart from the other settings`() {
        val settings = s.projectSettings
        val quick = create("quick").id!!
        assertNull(settings.defaultFlowId("demo-app"))
        // Without a settings row.
        settings.setDefaultFlow("Demo-App", quick, alice)
        assertEquals(quick, settings.defaultFlowId("demo-app"))
        assertEquals(ProjectSettingsDto(), settings.get("demo-app"))

        val changed = ProjectSettingsDto(mergePolicy = MergePolicy.OWNER_APPROVES, reviewers = listOf("carol"), maxBuildingReleases = 3)
        settings.put("demo-app", changed, alice)
        assertEquals(quick, settings.defaultFlowId("demo-app"))
        settings.setDefaultFlow("demo-app", null, alice)
        assertNull(settings.defaultFlowId("demo-app"))
        settings.setDefaultFlow("demo-app", quick, alice)
        assertEquals(changed, settings.get("demo-app"))

        val elsewhere = create("quick", repo = "web-shop").id!!
        refused(404, "not_found") { settings.setDefaultFlow("demo-app", elsewhere, alice) }
        refused(404, "not_found") { settings.setDefaultFlow("demo-app", UUID.randomUUID(), alice) }
        val proposed = propose("proposed").id!!
        refused(409, "not_active") { settings.setDefaultFlow("demo-app", proposed, alice) }
        val archived = create("archived").id!!
        flows.archive("demo-app", "archived")
        refused(409, "flow_archived") { settings.setDefaultFlow("demo-app", archived, alice) }
        assertEquals(quick, settings.defaultFlowId("demo-app"))
    }

    private fun run(issue: Int): UUID = s.runs.createIfNoActive("demo-app", issue, "t", "feature", 2, alice, null)!!.id

    @Test
    fun `a run keeps the flow and roles it started with`() {
        val role = s.roles.create("docs", RoleContent("Docs", "", "Write the docs.", "sonnet", RoleAccess.WRITE, RoleOutput.TEXT), alice)
        val definition = FlowDefinition(OnSuccess.MERGE, listOf(FlowStep.Agent("docs", "Docs", role = "docs")))
        val flow = create("quick", definition = definition)
        val snapshot = FlowSnapshot(flow.key, flow.name, 1, definition.toJson(), listOf(RoleSnapshot.of(role)))
        val run = run(1)
        assertNull(s.runs.flowSnapshot(run))
        assertTrue(s.runs.setFlow(run, flow.id, 1, snapshot))
        assertFalse(s.runs.setFlow(run, null, null, snapshot.copy(name = "other")))

        s.roles.update("docs", RoleContent("Docs", "", "Write nothing.", "opus", RoleAccess.READ_ONLY, RoleOutput.TEXT))
        s.roles.delete("docs")
        flows.addVersion("demo-app", "quick", definition("two"), alice)
        assertEquals(snapshot, s.runs.flowSnapshot(run))
        val stored = s.runs.get(run)!!
        assertEquals(flow.id to 1, stored.flowId to stored.flowVersion)

        // `standard` has a snapshot but no version.
        val second = run(2)
        val roles = PIPELINE_ROLES.map { RoleSnapshot.of(s.roles.get(it)!!) }
        val standard = FlowSnapshot("standard", "Standard", null, BuiltInFlows.standard.toJson(), roles)
        assertTrue(s.runs.setFlow(second, null, null, standard))
        assertFalse(s.runs.setFlow(second, flow.id, 1, snapshot))
        assertEquals(standard, s.runs.flowSnapshot(second))
        assertNull(s.runs.get(second)!!.flowId)
        assertFailsWith<SQLException> { s.runs.setFlow(run(3), flow.id, null, snapshot) }
        assertFalse(s.runs.setFlow(UUID.randomUUID(), null, null, standard))
    }

    @Test
    fun `a stage may name its step`() {
        val run = run(1)
        assertNull(s.runs.createStage(run, "builder", 0, "opus").stepId)
        assertEquals("build", s.runs.createStage(run, "builder", 1, "opus", stepId = "build").stepId)
        assertEquals(listOf(null, "build"), s.runs.stages(run).map { it.stepId })
    }
}
