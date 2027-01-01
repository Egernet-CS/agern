package dk.egernet.factory.db

import dk.egernet.factory.AppJson
import dk.egernet.factory.ConfirmationDetailDto
import dk.egernet.factory.ConfirmationDto
import dk.egernet.factory.ConfirmationFileDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** Exactly what a confirmation covers. Only the fields of its kind are set; what is shown to the person is stored with it. */
@Serializable
data class ConfirmationTarget(
    val title: String,
    val details: List<ConfirmationDetailDto>,
    val warnings: List<String> = emptyList(),
    val link: String? = null,
    // Runs
    val runId: String? = null, val headSha: String? = null, val base: String? = null, val closeIssue: Boolean? = null,
    // Releases
    val releaseId: String? = null, val approvalKey: String? = null,
    // Issues an outsider wrote: what goes to the agents, and the SHA-256 of the text the person sees
    val issueNumbers: List<Int>? = null, val pullNumbers: List<Int>? = null, val contentSha: String? = null,
    // Deploys: the approved definition the target was read from, and what is sent
    val deployTarget: String? = null, val definitionSha: String? = null, val command: String? = null, val timeoutSeconds: Long? = null,
    val path: String? = null, val fileSha: String? = null, val dest: String? = null,
    // A chat's branch: with [headSha] and [base], in the workspace member at [directory]
    val branch: String? = null, val directory: String? = null, val protectedPaths: List<String>? = null,
    // The difference the person reads ([ConfirmationStore.diff]), and whether all of it can be shown
    val diffKey: String? = null, val showable: Boolean = true,
)

data class ConfirmationRecord(
    val id: UUID, val kind: String, val repo: String, val ownerId: UUID, val sessionId: UUID?, val tokenName: String?,
    val target: ConfirmationTarget, val status: String, val result: String?,
    val createdAt: Instant, val expiresAt: Instant, val decidedAt: Instant?,
) {
    fun toDto() = ConfirmationDto(
        id.toString(), kind, repo, target.title, target.details, target.warnings,
        source = if (tokenName != null) "token" else "chat", sessionId = sessionId?.toString(), tokenName = tokenName,
        status = status, result = result, createdAt = createdAt.iso(), expiresAt = expiresAt.iso(), decidedAt = decidedAt?.iso(), link = target.link,
        diffKey = target.diffKey, showable = target.showable,
    )
}

/** Requests that wait for a person (docs/ARCHITECTURE.md §7 "Confirmations"). Every way out of `pending` is taken once. */
class ConfirmationStore(private val db: Db) {
    private val filesSer = ListSerializer(ConfirmationFileDto.serializer())

    private fun map(rs: ResultSet) = ConfirmationRecord(
        rs.uuid("id"), rs.getString("kind"), rs.getString("repo"), rs.uuid("owner_id"), rs.uuidOrNull("session_id"), rs.getString("token_name"),
        AppJson.decodeFromString(ConfirmationTarget.serializer(), rs.getString("target")), rs.getString("status"), rs.getString("result"),
        rs.instant("created_at"), rs.instant("expires_at"), rs.instantOrNull("decided_at"),
    )

    fun create(
        kind: String, repo: String, ownerId: UUID, sessionId: UUID?, tokenName: String?, target: ConfirmationTarget, now: Instant, expiresAt: Instant,
        files: List<ConfirmationFileDto>? = null,
    ): ConfirmationRecord {
        val id = UUID.randomUUID()
        db.update(
            "INSERT INTO confirmations(id, kind, repo, owner_id, session_id, token_name, target, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, kind, repo, ownerId, sessionId, tokenName, JsonbParam(AppJson.encodeToString(ConfirmationTarget.serializer(), target)), now, expiresAt,
        )
        // Without it the request cannot be confirmed on the page, so a failure in between does no harm.
        if (files != null) db.update("INSERT INTO confirmation_diffs(confirmation_id, files) VALUES (?, ?)", id, JsonbParam(AppJson.encodeToString(filesSer, files)))
        return get(id)!!
    }

    /** What the person reads before they confirm [id], as long as it waits. */
    fun diff(id: UUID): List<ConfirmationFileDto>? = db.queryOne(
        "SELECT d.files FROM confirmation_diffs d JOIN confirmations c ON c.id = d.confirmation_id WHERE c.id = ? AND c.status = 'pending'", id,
    ) { AppJson.decodeFromString(filesSer, it.getString("files")) }

    fun get(id: UUID): ConfirmationRecord? = db.queryOne("SELECT * FROM confirmations WHERE id = ?", id, map = ::map)

    fun pending(ownerId: UUID, now: Instant): List<ConfirmationRecord> = db.query(
        "SELECT * FROM confirmations WHERE owner_id = ? AND status = 'pending' AND expires_at > ? ORDER BY created_at, id", ownerId, now, map = ::map,
    )

    /** The owner's latest [limit], newest first. */
    fun list(ownerId: UUID, limit: Int): List<ConfirmationRecord> =
        db.query("SELECT * FROM confirmations WHERE owner_id = ? ORDER BY created_at DESC, id LIMIT ?", ownerId, limit, map = ::map)

    /** Takes a pending, unexpired confirmation of [ownerId] to [status]; false when it was decided, expired or is not theirs. */
    fun take(id: UUID, ownerId: UUID, status: String, now: Instant): Boolean = db.update(
        "UPDATE confirmations SET status = ?, decided_at = ? WHERE id = ? AND owner_id = ? AND status = 'pending' AND expires_at > ?",
        status, now, id, ownerId, now,
    ) == 1

    /** Ends a confirmed one that was at work. */
    fun finish(id: UUID, status: String, result: String?) =
        db.update("UPDATE confirmations SET status = ?, result = ? WHERE id = ? AND status = 'running'", status, result, id)

    /** Also drops the differences of what is decided: they may be private code, and nobody reads them again. */
    fun expire(now: Instant) {
        db.update(
            "UPDATE confirmations SET status = 'expired', result = 'Nobody confirmed it in time; nothing was done.' WHERE status = 'pending' AND expires_at <= ?", now,
        )
        db.update("DELETE FROM confirmation_diffs d USING confirmations c WHERE c.id = d.confirmation_id AND c.status <> 'pending'")
    }

    /** What was at work when the server stopped has an unknown outcome; old decided ones are removed. */
    fun recoverAfterRestart(before: Instant) {
        db.update(
            "UPDATE confirmations SET status = 'failed', result = 'Agern was restarted while this was running; check the outcome yourself.' WHERE status = 'running'",
        )
        db.update("DELETE FROM confirmations WHERE status <> 'pending' AND created_at < ?", before)
    }
}
