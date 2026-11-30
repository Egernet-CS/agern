package dk.egernet.factory.db

import dk.egernet.factory.ScreenshotDto
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * Metadata of a stored stage screenshot (without its bytes). [pair] and [side] are set together for one side of a
 * before/after pair; [commitSha] and [refName] say where a paired screenshot was taken (decided by the server);
 * [githubUrl] is where it was uploaded for the pull request comment (docs/ARCHITECTURE.md §6 "Screenshots").
 */
data class ScreenshotMeta(
    val id: UUID, val runId: UUID, val stageId: UUID, val caption: String, val mediaType: String, val size: Long,
    val sha256: String, val width: Int, val height: Int, val createdAt: Instant,
    val pair: String? = null, val side: String? = null, val commitSha: String? = null, val refName: String? = null,
    val githubUrl: String? = null,
) {
    fun toDto() = ScreenshotDto(
        id = id.toString(), caption = caption, mediaType = mediaType, size = size, width = width, height = height,
        createdAt = createdAt.iso(), pair = pair, side = side, commit = commitSha, ref = refName,
    )
}

/** A new screenshot, checked and ready to store; [pair] and [side] are both set or both null. */
class NewScreenshot(
    val caption: String, val mediaType: String, val data: ByteArray, val sha256: String, val width: Int, val height: Int,
    val pair: String? = null, val side: String? = null, val commitSha: String? = null, val refName: String? = null,
) {
    init {
        require((pair == null) == (side == null)) { "pair and side go together" }
        require(side == null || side in SIDES) { "side must be before or after" }
    }

    companion object {
        const val BEFORE = "before"
        const val AFTER = "after"
        val SIDES = setOf(BEFORE, AFTER)
    }
}

sealed interface ScreenshotInsertResult {
    /**
     * [position]: how many screenshots the stage has now, this one included. For an `after`: the `before` it pairs with
     * ([before]) and the round of that before's stage ([beforeRound]).
     */
    data class Ok(val meta: ScreenshotMeta, val position: Int, val before: ScreenshotMeta? = null, val beforeRound: Int? = null) :
        ScreenshotInsertResult
    data class TooMany(val count: Int) : ScreenshotInsertResult
    /** The stage already has this side of the pair. */
    data class DuplicateSide(val pair: String, val side: String) : ScreenshotInsertResult
    /** An `after` without a `before` of the same pair in this stage or an earlier stage of the same role. */
    data class NoBefore(val pair: String) : ScreenshotInsertResult
}

/** Screenshots of UX and UI design reviewer stages (docs/ARCHITECTURE.md §6 "Screenshots"). */
class ScreenshotStore(private val db: Db) {
    /** Never `data`: metadata queries do not load the bytes. */
    private val cols = "id, run_id, stage_id, caption, media_type, size_bytes, sha256, width, height, created_at, pair, side, commit_sha, ref_name, github_url"

    private fun map(rs: ResultSet) = ScreenshotMeta(
        rs.uuid("id"), rs.uuid("run_id"), rs.uuid("stage_id"), rs.getString("caption"), rs.getString("media_type"),
        rs.getLong("size_bytes"), rs.getString("sha256"), rs.getInt("width"), rs.getInt("height"), rs.instant("created_at"),
        rs.getString("pair"), rs.getString("side"), rs.getString("commit_sha"), rs.getString("ref_name"), rs.getString("github_url"),
    )

    /**
     * Stores a screenshot for [stageId] unless the stage already has [maxCount]. Checked under a per-stage lock,
     * so parallel calls cannot overshoot. A paired screenshot is also refused when the stage already has that side of
     * the pair, and an `after` when no `before` of the pair exists in this stage or an earlier stage of the same role
     * (the pairing rule: the before of the greatest round ≤ this stage's round, the later one on a tie).
     */
    fun insert(runId: UUID, stageId: UUID, s: NewScreenshot, maxCount: Int): ScreenshotInsertResult {
        val id = UUID.randomUUID()
        val res: ScreenshotInsertResult = db.tx { c ->
            c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("screenshots:$stageId")).use { it.executeQuery().close() }
            val n = c.prepare("SELECT count(*) FROM stage_screenshots WHERE stage_id = ?", arrayOf<Any?>(stageId))
                .use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
            if (n >= maxCount) return@tx ScreenshotInsertResult.TooMany(n)
            var before: Pair<UUID, Int>? = null
            if (s.pair != null && s.side != null) {
                val dup = c.prepare("SELECT 1 FROM stage_screenshots WHERE stage_id = ? AND pair = ? AND side = ?", arrayOf<Any?>(stageId, s.pair, s.side))
                    .use { ps -> ps.executeQuery().use { rs -> rs.next() } }
                if (dup) return@tx ScreenshotInsertResult.DuplicateSide(s.pair, s.side)
                if (s.side == NewScreenshot.AFTER) {
                    before = c.prepare(
                        """SELECT b.id, bs.round FROM stage_screenshots b
                           JOIN stages bs ON bs.id = b.stage_id
                           JOIN stages me ON me.id = ?
                           WHERE b.run_id = ? AND bs.run_id = me.run_id AND bs.role = me.role AND bs.round <= me.round
                             AND b.pair = ? AND b.side = 'before'
                           ORDER BY bs.round DESC, b.ordinal DESC LIMIT 1""",
                        arrayOf<Any?>(stageId, runId, s.pair),
                    ).use { ps -> ps.executeQuery().use { rs -> if (rs.next()) rs.uuid("id") to rs.getInt("round") else null } }
                        ?: return@tx ScreenshotInsertResult.NoBefore(s.pair)
                }
            }
            c.prepare(
                """INSERT INTO stage_screenshots(id, run_id, stage_id, caption, media_type, size_bytes, sha256, width, height, data,
                                                 pair, side, commit_sha, ref_name)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                arrayOf<Any?>(id, runId, stageId, s.caption, s.mediaType, s.data.size.toLong(), s.sha256, s.width, s.height, s.data,
                    s.pair, s.side, s.commitSha, s.refName),
            ).use { it.executeUpdate() }
            ScreenshotInsertResult.Ok(get(c, id)!!, n + 1, before?.let { get(c, it.first) }, before?.second)
        }
        return res
    }

    private fun get(c: java.sql.Connection, id: UUID): ScreenshotMeta? =
        c.prepare("SELECT $cols FROM stage_screenshots WHERE id = ?", arrayOf<Any?>(id)).use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) map(rs) else null }
        }

    fun get(id: UUID): ScreenshotMeta? = db.queryOne("SELECT $cols FROM stage_screenshots WHERE id = ?", id, map = ::map)

    /** The image bytes. */
    fun data(id: UUID): ByteArray? = db.queryOne("SELECT data FROM stage_screenshots WHERE id = ?", id) { it.getBytes("data") }

    /** All screenshots of a run in attach order. */
    fun forRun(runId: UUID): List<ScreenshotMeta> =
        db.query("SELECT $cols FROM stage_screenshots WHERE run_id = ? ORDER BY ordinal", runId, map = ::map)

    /** Records where the image was uploaded for the pull request comment. */
    fun setGithubUrl(id: UUID, url: String) = db.update("UPDATE stage_screenshots SET github_url = ? WHERE id = ?", url, id)
}
