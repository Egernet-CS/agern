package dk.egernet.factory.auth

import dk.egernet.factory.AuditEntryDto
import dk.egernet.factory.db.Db
import dk.egernet.factory.db.instant
import dk.egernet.factory.db.iso
import dk.egernet.factory.db.uuidOrNull
import dk.egernet.factory.security.HiddenText
import org.slf4j.LoggerFactory
import java.util.UUID

/** Where an audited action came from: the client's address and the web session. */
data class AuditFrom(val remote: String?, val session: UUID? = null)

/**
 * The audit log (docs/ARCHITECTURE.md §4 "Audit log"): who signed in, failed to, proved the second factor, approved,
 * confirmed or changed something that matters, from where and in which web session. Rows are only ever added; each is also
 * one line in the server log (logger `agern.audit`), so it can be kept elsewhere. Never write a secret into [record]'s detail;
 * [redact] is only the net below that rule.
 */
class AuditLog(private val db: Db, private val redact: (String) -> String = { it }) {
    private val log = LoggerFactory.getLogger("agern.audit")

    fun record(userId: UUID?, username: String?, event: String, detail: String? = null, remote: String? = null, session: UUID? = null): Int {
        val safe = detail?.let { redact(it).take(MAX_DETAIL) }
        fun q(s: String?) = if (s == null) "-" else "\"" + HiddenText.escape(s).replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        log.info("event={} user={} ip={} session={} detail={}", event, q(username), remote ?: "-", session ?: "-", q(safe))
        return db.update(
            "INSERT INTO auth_audit(user_id, username, event, detail, remote, session_id) VALUES (?, ?, ?, ?, ?, ?)",
            userId, username, event, safe, remote, session,
        )
    }

    /** At most [limit] rows older than row [before], newest first; [username] and [event] match exactly. */
    fun list(before: Long?, limit: Int, username: String?, event: String?): List<AuditEntryDto> = db.query(
        """SELECT * FROM auth_audit WHERE id < ? AND (?::text IS NULL OR lower(username) = lower(?)) AND (?::text IS NULL OR event = ?)
           ORDER BY id DESC LIMIT ?""",
        before ?: Long.MAX_VALUE, username, username, event, event, limit,
    ) {
        AuditEntryDto(
            it.getLong("id"), it.instant("ts").iso(), it.getString("event"), it.getString("username"), it.getString("detail"),
            it.getString("remote"), it.uuidOrNull("session_id")?.toString(),
        )
    }

    private companion object { const val MAX_DETAIL = 2000 }
}
