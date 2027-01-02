package dk.egernet.factory

import dk.egernet.factory.db.RoleContent
import dk.egernet.factory.db.RoleStore
import dk.egernet.factory.flow.BUILT_IN_FLOW_ROLES
import dk.egernet.factory.flow.CatalogStatus
import dk.egernet.factory.flow.FlowRole
import dk.egernet.factory.flow.RoleAccess
import dk.egernet.factory.flow.RoleCapabilities
import dk.egernet.factory.flow.RoleOutput
import dk.egernet.factory.flow.RoleSandbox
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The library of roles (docs/ARCHITECTURE.md §6 "Flow definitions"). */
class RoleStoreTest {
    private val db = TestDb.fresh()
    private val roles = RoleStore(db)
    private val alice = UUID.randomUUID().also { db.update("INSERT INTO users(id, username, display_name) VALUES (?, 'alice', 'Alice')", it) }

    @AfterTest fun tearDown() = (db.dataSource as java.io.Closeable).close()

    private val docs = RoleContent("Docs", "Writes docs", "Write the docs.", "sonnet", RoleAccess.WRITE, RoleOutput.TEXT)

    private fun refused(status: Int, code: String, block: () -> Unit) {
        val e = assertFailsWith<ApiException> { block() }
        assertEquals(status to code, e.status.value to e.code, e.message)
    }

    @Test
    fun `the built-in roles are today's`() {
        val all = roles.list()
        assertEquals(PIPELINE_ROLES, all.map { it.key })
        val reviewer = RoleCapabilities(RoleSandbox.REVIEW, screenshots = true)
        val worker = RoleCapabilities(images = true, messages = true)
        val capabilities = mapOf(
            "spec-writer" to worker.copy(sandbox = RoleSandbox.PLAN), "builder" to worker.copy(sandbox = RoleSandbox.BUILD),
            "ux" to reviewer, "ui-design" to reviewer,
            "security" to RoleCapabilities(), "code" to RoleCapabilities(), "approver" to RoleCapabilities(),
        )
        for (r in all) {
            assertEquals(r, roles.get(r.key))
            assertTrue(r.builtIn && r.id == null && r.ownerId == null && r.status == CatalogStatus.ACTIVE, r.key)
            assertEquals(javaClass.getResource("/prompts/${r.key}.md")!!.readText(), r.instructions)
            assertEquals(DEFAULT_PIPELINE_MODELS[r.key], r.defaultModel)
            assertEquals(BUILT_IN_FLOW_ROLES[r.key], roles.flowRole(r.key))
            assertEquals(capabilities[r.key], r.capabilities, r.key)
            assertTrue(r.name.isNotBlank() && r.description.isNotBlank())
        }
    }

    @Test
    fun `built-in roles cannot be changed`() {
        refused(409, "built_in") { roles.update("code", docs) }
        refused(409, "built_in") { roles.delete("code") }
        refused(409, "built_in") { roles.accept("code", alice) }
        refused(409, "built_in") { roles.reject("code", alice) }
        // A row from before the key became a built-in one: the built-in role wins.
        roles.create("docs", docs, alice)
        db.update("UPDATE roles SET key = 'code' WHERE key = 'docs'")
        assertTrue(roles.get("code")!!.builtIn)
        assertEquals(PIPELINE_ROLES, roles.list().map { it.key })
    }

    @Test
    fun `reserved and malformed keys are refused`() {
        for (key in PIPELINE_ROLES + "chat" + "advisor") {
            refused(409, "key_reserved") { roles.create(key, docs, alice) }
            refused(409, "key_reserved") { roles.propose(key, docs, alice, null) }
        }
        for (key in listOf("", "Docs", "1docs", "-docs", "my docs", "docs\n", "a".repeat(42))) refused(400, "bad_request") { roles.create(key, docs, alice) }
        assertNotNull(roles.create("a".repeat(41), docs, alice))
    }

    @Test
    fun `contents are validated on create, propose and update`() {
        roles.create("docs", docs, alice)
        val review = docs.copy(access = RoleAccess.READ_ONLY, output = RoleOutput.REVIEW)
        val messages = RoleCapabilities(messages = true)
        val invalid = listOf(
            docs.copy(name = " "), docs.copy(name = "x".repeat(81)), docs.copy(name = "a\u0000"), docs.copy(description = "x".repeat(2001)),
            docs.copy(instructions = "\n "), docs.copy(instructions = "é".repeat(32 * 1024) + "x"), docs.copy(instructions = "a\u0000"),
            docs.copy(defaultModel = ""), docs.copy(defaultModel = "a model"),
            docs.copy(output = RoleOutput.REVIEW), docs.copy(output = RoleOutput.APPROVAL),
            docs.copy(access = RoleAccess.READ_ONLY, capabilities = RoleCapabilities(RoleSandbox.BUILD)),
            review.copy(capabilities = messages), review.copy(output = RoleOutput.APPROVAL, capabilities = messages),
        )
        for (content in invalid) {
            refused(400, "bad_request") { roles.create("other", content, alice) }
            refused(400, "bad_request") { roles.propose("other", content, alice, null) }
            refused(400, "bad_request") { roles.update("docs", content) }
        }
        val largest = docs.copy(
            name = "😀".repeat(80), description = "😀".repeat(2000), instructions = "é".repeat(32 * 1024),
            capabilities = RoleCapabilities(RoleSandbox.BUILD, screenshots = true, images = true, messages = true),
        )
        val stored = roles.update("docs", largest)
        assertEquals(largest, RoleContent(stored.name, stored.description, stored.instructions, stored.defaultModel, stored.access, stored.output, stored.capabilities))
    }

    @Test
    fun `a copy of a built-in role can be created, edited and deleted`() {
        val code = roles.get("code")!!
        val copy = RoleContent("My " + code.name, code.description, code.instructions, code.defaultModel, code.access, code.output, code.capabilities)
        val created = roles.create("my-code", copy, alice)
        assertEquals(created, roles.get("my-code"))
        assertEquals(alice, created.ownerId)
        assertEquals(false, created.builtIn)
        roles.create("a-role", docs, alice)
        assertEquals(PIPELINE_ROLES + "a-role" + "my-code", roles.list().map { it.key })
        refused(409, "role_key_taken") { roles.create("my-code", docs, alice) }
        refused(409, "role_key_taken") { roles.propose("my-code", docs, alice, null) }

        val updated = roles.update("my-code", copy.copy(instructions = "Be strict."))
        assertEquals("Be strict.", updated.instructions)
        assertEquals(created.id, updated.id)
        assertEquals(FlowRole("my-code", RoleAccess.READ_ONLY, RoleOutput.REVIEW), roles.flowRole("my-code"))
        roles.delete("my-code")
        assertNull(roles.get("my-code"))
        refused(404, "not_found") { roles.delete("my-code") }
        refused(404, "not_found") { roles.update("my-code", docs) }
        refused(404, "not_found") { roles.accept("my-code", alice) }
    }

    @Test
    fun `a proposal is decided once`() {
        val proposed = roles.propose("docs", docs, alice, null)
        assertEquals(CatalogStatus.PROPOSED, proposed.status)
        assertNull(roles.flowRole("docs"))
        assertTrue("docs" in roles.list().map { it.key })
        refused(409, "role_key_taken") { roles.create("docs", docs, alice) }
        refused(409, "not_active") { roles.update("docs", docs) }
        refused(409, "not_active") { roles.delete("docs") }

        val rejected = roles.reject("docs", alice)
        assertEquals(CatalogStatus.REJECTED, rejected.status)
        assertEquals(alice, rejected.decidedBy)
        assertNotNull(rejected.decidedAt)
        assertEquals(rejected, roles.get("docs"))
        assertTrue("docs" !in roles.list().map { it.key })
        refused(409, "not_proposed") { roles.accept("docs", alice) }
        refused(409, "not_active") { roles.update("docs", docs) }

        // The key is free again.
        val second = roles.propose("docs", docs.copy(name = "Docs 2"), alice, null)
        assertEquals(second, roles.get("docs"))
        val accepted = roles.accept("docs", alice)
        assertEquals(CatalogStatus.ACTIVE, accepted.status)
        assertEquals(alice, accepted.decidedBy)
        assertEquals(FlowRole("docs", RoleAccess.WRITE, RoleOutput.TEXT), roles.flowRole("docs"))
        refused(409, "not_proposed") { roles.accept("docs", alice) }
        refused(409, "not_proposed") { roles.reject("docs", alice) }
    }
}
