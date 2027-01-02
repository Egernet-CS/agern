package dk.egernet.factory

import dk.egernet.factory.db.Db
import dk.egernet.factory.db.FlowStore
import dk.egernet.factory.db.ProjectSettingsStore
import dk.egernet.factory.db.RoleStore
import dk.egernet.factory.db.RunStore
import org.flywaydb.core.Flyway
import java.nio.file.Files
import java.nio.file.Paths
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The tables for roles and flows arrive in a database that is in use (docs/ARCHITECTURE.md §6 "Flow definitions"). */
class FlowMigrationTest {
    @Test
    fun `existing runs, stages and projects read as standard`() {
        val source = Paths.get(javaClass.getResource("/db/migration")!!.toURI())
        val dir = Files.createTempDirectory("agern-migrations")
        val db = try {
            Files.list(source).use { files ->
                files.filter { Regex("^V(\\d+)__").find(it.fileName.toString())!!.groupValues[1].toInt() <= 59 }
                    .forEach { Files.copy(it, dir.resolve(it.fileName.toString())) }
            }
            TestDb.fresh(migrations = "filesystem:$dir")
        } finally {
            dir.toFile().deleteRecursively()
        }
        try {
            val user = UUID.randomUUID()
            val run = UUID.randomUUID()
            db.update("INSERT INTO users(id, username, display_name) VALUES (?, 'alice', 'Alice')", user)
            db.update(
                """INSERT INTO runs(id, repo, issue_number, issue_title, issue_kind, status, max_rounds, owner_id)
                   VALUES (?, 'demo-app', 7, 'Old', 'feature', 'merged', 2, ?)""",
                run, user,
            )
            db.update("INSERT INTO stages(id, run_id, role, round, model, status) VALUES (?, ?, 'builder', 0, 'opus', 'done')", UUID.randomUUID(), run)
            db.update("INSERT INTO project_settings(repo, merge_policy, updated_by) VALUES ('demo-app', 'owner_approves', ?)", user)

            Flyway.configure().dataSource(db.dataSource).locations(Db.MIGRATIONS).load().migrate()

            val runs = RunStore(db)
            val old = runs.get(run)!!
            assertEquals("Old", old.issueTitle)
            assertNull(old.flowId)
            assertNull(old.flowVersion)
            assertNull(runs.flowSnapshot(run))
            val stage = runs.stages(run).single()
            assertEquals("builder", stage.role)
            assertNull(stage.stepId)
            val settings = ProjectSettingsStore(db)
            assertEquals(MergePolicy.OWNER_APPROVES, settings.get("demo-app").mergePolicy)
            assertNull(settings.defaultFlowId("demo-app"))
            assertEquals(listOf("standard"), FlowStore(db).list("demo-app").map { it.key })
            assertEquals(PIPELINE_ROLES, RoleStore(db).list().map { it.key })
        } finally {
            (db.dataSource as java.io.Closeable).close()
        }
    }
}
