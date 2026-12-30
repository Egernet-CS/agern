package dk.egernet.factory.db

import dk.egernet.factory.AppJson
import dk.egernet.factory.git.WorkflowFile
import kotlinx.serialization.builtins.ListSerializer
import java.sql.ResultSet
import java.util.UUID

/** The workflow files a push of [runId] was stopped for; [diff] is null when it is too large to be shown. */
data class WorkflowReviewRecord(
    val runId: UUID, val key: String, val headSha: String, val base: String, val files: List<WorkflowFile>, val diff: String?, val approvedBy: String?,
)

/** One row per run: what its owner has to allow, or allowed, before it is pushed (docs/ARCHITECTURE.md §6 "Workflow files"). */
class WorkflowReviewStore(private val db: Db) {
    private val filesSer = ListSerializer(WorkflowFile.serializer())

    private fun map(rs: ResultSet) = WorkflowReviewRecord(
        rs.uuid("run_id"), rs.getString("key"), rs.getString("head_sha"), rs.getString("base"),
        AppJson.decodeFromString(filesSer, rs.getString("files")), rs.getString("diff"), rs.getString("approved_by"),
    )

    fun get(runId: UUID): WorkflowReviewRecord? = db.queryOne("SELECT * FROM run_workflow_reviews WHERE run_id = ?", runId, map = ::map)

    /** Asks for [r]; an approval of anything else ends. */
    fun ask(r: WorkflowReviewRecord) = db.update(
        """INSERT INTO run_workflow_reviews (run_id, key, head_sha, base, files, diff) VALUES (?, ?, ?, ?, ?, ?)
           ON CONFLICT (run_id) DO UPDATE SET key = EXCLUDED.key, head_sha = EXCLUDED.head_sha, base = EXCLUDED.base, files = EXCLUDED.files,
             diff = EXCLUDED.diff, created_at = now(), approved_by = NULL, approved_at = NULL""",
        r.runId, r.key, r.headSha, r.base, JsonbParam(AppJson.encodeToString(filesSer, r.files)), r.diff,
    )

    /** Allows exactly the set [key]; false when that is not what waits. */
    fun approve(runId: UUID, key: String, by: String): Boolean = db.update(
        "UPDATE run_workflow_reviews SET approved_by = ?, approved_at = now() WHERE run_id = ? AND key = ? AND diff IS NOT NULL AND approved_at IS NULL",
        by, runId, key,
    ) == 1

    /** The approval is taken back, because the run could not go on. */
    fun reopen(runId: UUID, key: String) =
        db.update("UPDATE run_workflow_reviews SET approved_by = NULL, approved_at = NULL WHERE run_id = ? AND key = ?", runId, key)

    fun clear(runId: UUID) = db.update("DELETE FROM run_workflow_reviews WHERE run_id = ?", runId)
}
