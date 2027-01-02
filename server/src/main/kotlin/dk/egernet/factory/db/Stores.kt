package dk.egernet.factory.db

import dk.egernet.factory.AgentSessionDto
import dk.egernet.factory.AppJson
import dk.egernet.factory.EventDto
import dk.egernet.factory.FindingDto
import dk.egernet.factory.OwnerDto
import dk.egernet.factory.RunDto
import dk.egernet.factory.RunStatus
import dk.egernet.factory.SettingsDto
import dk.egernet.factory.SoftwareRequestDto
import dk.egernet.factory.StageDto
import dk.egernet.factory.UserDto
import dk.egernet.factory.flow.FlowSnapshot
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import java.sql.ResultSet
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val ISO_MILLIS = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)

/** ISO-8601 UTC with exactly three fraction digits, so timestamps also compare correctly as strings. */
fun Instant.iso(): String = ISO_MILLIS.format(this)

// ---------------------------------------------------------------- users

data class UserRecord(
    val id: UUID, val username: String, val displayName: String, val isAdmin: Boolean,
    val githubLogin: String?, val githubTokenEnc: ByteArray?,
    val claudeCredKind: String?, val claudeCredEnc: ByteArray?,
    val totpEnabled: Boolean = false, val totpSecretEnc: ByteArray? = null, val totpPendingEnc: ByteArray? = null,
    val totpLastStep: Long? = null, val totpFailures: Int = 0, val totpLockedUntil: Instant? = null,
    val githubTokenKind: String? = null, val githubTokenScopes: List<String>? = null,
    val imageProvider: String? = null, val imageModel: String? = null, val imageKeyEnc: ByteArray? = null,
    /** An admin closed the account. */
    val disabledAt: Instant? = null,
    /** Since when the login provider says the account does not exist any more. */
    val missingSince: Instant? = null,
) {
    /** The account may be used: no session or token of any other is accepted (docs/ARCHITECTURE.md §4 "Removed users"). */
    val active: Boolean get() = disabledAt == null && missingSince == null

    fun toDto() = UserDto(
        id = id.toString(), username = username, displayName = displayName, isAdmin = isAdmin,
        githubLogin = githubLogin, hasGithubToken = githubTokenEnc != null,
        hasClaudeCredential = claudeCredEnc != null, claudeCredentialKind = if (claudeCredEnc != null) claudeCredKind else null,
        twoFactorEnabled = totpEnabled,
        twoFactorLockedUntil = totpLockedUntil?.takeIf { it.isAfter(Instant.now()) }?.iso(),
        githubTokenKind = if (githubTokenEnc != null) githubTokenKind else null,
        githubTokenScopes = if (githubTokenEnc != null) githubTokenScopes else null,
        imageProvider = if (imageKeyEnc != null) imageProvider else null,
        imageModel = if (imageKeyEnc != null) imageModel else null,
        disabled = disabledAt != null, missing = missingSince != null,
    )
    fun owner() = OwnerDto(username, displayName)
    override fun toString() = "UserRecord($username)"
}

class UserStore(private val db: Db) {
    private fun map(rs: ResultSet) = UserRecord(
        rs.uuid("id"), rs.getString("username"), rs.getString("display_name"), rs.getBoolean("is_admin"),
        rs.getString("github_login"), rs.getBytes("github_token_enc"),
        rs.getString("claude_cred_kind"), rs.getBytes("claude_cred_enc"),
        rs.getBoolean("totp_enabled"), rs.getBytes("totp_secret_enc"), rs.getBytes("totp_pending_enc"),
        rs.getLong("totp_last_step").let { if (rs.wasNull()) null else it }, rs.getInt("totp_failures"),
        rs.instantOrNull("totp_locked_until"),
        rs.getString("github_token_kind"),
        rs.getString("github_token_scopes")?.let { s -> s.split(',').filter { it.isNotEmpty() } },
        rs.getString("image_provider"), rs.getString("image_model"), rs.getBytes("image_key_enc"),
        rs.instantOrNull("disabled_at"), rs.instantOrNull("missing_since"),
    )

    fun byId(id: UUID) = db.queryOne("SELECT * FROM users WHERE id = ?", id, map = ::map)
    fun byUsername(u: String) = db.queryOne("SELECT * FROM users WHERE username = ?", u, map = ::map)
    fun all() = db.query("SELECT * FROM users ORDER BY username", map = ::map)

    /** Create or refresh the row for a user who just logged in. */
    fun upsertOnLogin(username: String, displayName: String, isAdmin: Boolean): UserRecord {
        db.update(
            """INSERT INTO users(id, username, display_name, is_admin, last_login_at) VALUES (?, ?, ?, ?, now())
               ON CONFLICT (username) DO UPDATE SET display_name = EXCLUDED.display_name,
                 is_admin = EXCLUDED.is_admin, last_login_at = now(), missing_since = NULL""",
            UUID.randomUUID(), username, displayName, isAdmin,
        )
        return byUsername(username)!!
    }

    /**
     * The account of a person whose password [auth] was just checked, created on their first login. Where the provider
     * takes a name in any letter case, all spellings, and all names of one directory entry, are one account: a new one
     * would have no second factor. Null when the provider does tell the case apart and another account differs only in
     * that: which of the two people it is cannot be told. [isAdmin] decides on the account's own name.
     */
    fun signIn(auth: dk.egernet.factory.auth.AuthResult, isAdmin: (username: String) -> Boolean): UserRecord? = db.tx { c ->
        fun rows(sql: String, vararg params: Any?): List<UserRecord> = c.prepare(sql, params).use { ps ->
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }
        fun run(sql: String, vararg params: Any?) = c.prepare(sql, params).use { it.executeUpdate() }
        // Two first logins at once must not create two spellings.
        c.prepare("SELECT pg_advisory_xact_lock(hashtext(lower(?)))", arrayOf(auth.username)).use { it.execute() }
        // The one with a second factor first, then the oldest: a later spelling never replaces an enrolled account.
        val sameName = rows("SELECT * FROM users WHERE lower(username) = lower(?) ORDER BY totp_enabled DESC, created_at, id", auth.username)
        val found = when {
            !auth.anyCase -> sameName.firstOrNull { it.username == auth.username } ?: if (sameName.isEmpty()) null else return@tx null
            else -> auth.directoryDn?.let { rows("SELECT * FROM users WHERE directory_dn = ?", it).firstOrNull() } ?: sameName.firstOrNull()
        }
        val id = found?.id ?: UUID.randomUUID()
        val name = found?.username ?: auth.username
        if (found == null) run("INSERT INTO users(id, username, display_name) VALUES (?, ?, ?)", id, name, auth.displayName)
        run(
            "UPDATE users SET display_name = ?, is_admin = ?, last_login_at = now(), missing_since = NULL, directory_dn = COALESCE(?, directory_dn) WHERE id = ?",
            auth.displayName, isAdmin(name), auth.directoryDn, id,
        )
        rows("SELECT * FROM users WHERE id = ?", id).single()
    }

    /** Accounts whose name differs from [username] at most in letter case, the one [signIn] would choose first. */
    fun byUsernameAnyCase(username: String): UserRecord? =
        db.queryOne("SELECT * FROM users WHERE lower(username) = lower(?) ORDER BY totp_enabled DESC, created_at, id", username, map = ::map)

    fun isActive(id: UUID): Boolean =
        db.queryOne("SELECT 1 AS x FROM users WHERE id = ? AND disabled_at IS NULL AND missing_since IS NULL", id) { true } ?: false

    fun setDisabled(id: UUID, at: Instant?) = db.update("UPDATE users SET disabled_at = ? WHERE id = ?", at, id)

    /** Records whether the login provider still knows the account; true when that changed. */
    fun setMissing(id: UUID, since: Instant?): Boolean = db.update(
        "UPDATE users SET missing_since = ? WHERE id = ? AND (missing_since IS NULL) <> (?::timestamptz IS NULL)", since, id, since,
    ) > 0

    /** Takes the admin right from everyone not named in [admins] any more; returns their names. */
    fun demoteAdminsExcept(admins: Set<String>): List<String> = all().filter { u -> u.isAdmin && admins.none { it.equals(u.username, ignoreCase = true) } }
        .onEach { db.update("UPDATE users SET is_admin = FALSE WHERE id = ?", it.id) }.map { it.username }

    /** [scopes]: classic token scopes (null = unknown, e.g. fine-grained); stored as a comma list. Not secret. */
    fun setGithub(id: UUID, login: String?, tokenEnc: ByteArray?, kind: String? = null, scopes: List<String>? = null) = db.update(
        "UPDATE users SET github_login = ?, github_token_enc = ?, github_token_kind = ?, github_token_scopes = ? WHERE id = ?",
        login, tokenEnc, kind, scopes?.joinToString(","), id,
    )

    /** Replaces (or with nulls removes) the Claude credential; the recorded limit windows belonged to the old one and go too. */
    fun setClaude(id: UUID, kind: String?, enc: ByteArray?): Int = db.tx { c ->
        val n = c.prepare("UPDATE users SET claude_cred_kind = ?, claude_cred_enc = ? WHERE id = ?", arrayOf<Any?>(kind, enc, id)).use { it.executeUpdate() }
        c.prepare("DELETE FROM claude_usage_windows WHERE user_id = ?", arrayOf<Any?>(id)).use { it.executeUpdate() }
        n
    }

    /** Replaces (or with nulls removes) the image provider setting; [keyEnc] is the encrypted API key. */
    fun setImageProvider(id: UUID, provider: String?, model: String?, keyEnc: ByteArray?) = db.update(
        "UPDATE users SET image_provider = ?, image_model = ?, image_key_enc = ? WHERE id = ?", provider, model, keyEnc, id,
    )

    /**
     * Replaces the stored image credential only if the row still holds [oldEnc] for [provider] (compare-and-set, so a
     * re-login or removal made meanwhile wins). Returns whether it changed.
     */
    fun replaceImageKey(id: UUID, provider: String, oldEnc: ByteArray, newEnc: ByteArray): Boolean = db.update(
        "UPDATE users SET image_key_enc = ? WHERE id = ? AND image_provider = ? AND image_key_enc = ?", newEnc, id, provider, oldEnc,
    ) > 0

    fun setTotpPending(id: UUID, enc: ByteArray?) = db.update("UPDATE users SET totp_pending_enc = ? WHERE id = ?", enc, id)

    fun confirmTotp(id: UUID, secretEnc: ByteArray, step: Long) = db.update(
        """UPDATE users SET totp_enabled = TRUE, totp_secret_enc = ?, totp_pending_enc = NULL, totp_last_step = ?,
           totp_failures = 0, totp_locked_until = NULL WHERE id = ?""", secretEnc, step, id,
    )

    /** Atomically records an accepted time step; false if that step (or a later one) was already used. */
    fun acceptTotpStep(id: UUID, step: Long): Boolean = db.update(
        "UPDATE users SET totp_last_step = ?, totp_failures = 0 WHERE id = ? AND (totp_last_step IS NULL OR totp_last_step < ?)",
        step, id, step,
    ) == 1

    fun resetTotpFailures(id: UUID) = db.update("UPDATE users SET totp_failures = 0 WHERE id = ?", id)

    /**
     * Counts a try before its code is checked, so tries made at the same time cannot outnumber the limit. False when the
     * account is locked or [maxFailures] tries are already counted.
     */
    fun beginTotpAttempt(id: UUID, maxFailures: Int, now: Instant): Boolean = db.update(
        """UPDATE users SET totp_failures = totp_failures + 1
           WHERE id = ? AND totp_failures < ? AND (totp_locked_until IS NULL OR totp_locked_until <= ?)""",
        id, maxFailures, now,
    ) == 1

    /** Locks for [lockMinutes] when [maxFailures] tries are counted. Returns the lock end if this call locked. */
    fun lockTotp(id: UUID, maxFailures: Int, lockMinutes: Long, now: Instant): Instant? {
        val until = now.plus(lockMinutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MILLIS)
        return until.takeIf {
            db.update("UPDATE users SET totp_failures = 0, totp_locked_until = ? WHERE id = ? AND totp_failures >= ?", until, id, maxFailures) == 1
        }
    }

    fun resetTotp(id: UUID) = db.update(
        """UPDATE users SET totp_enabled = FALSE, totp_secret_enc = NULL, totp_pending_enc = NULL, totp_last_step = NULL,
           totp_failures = 0, totp_locked_until = NULL WHERE id = ?""", id,
    )
}

class TwoFactorStore(private val db: Db, val auditLog: dk.egernet.factory.auth.AuditLog = dk.egernet.factory.auth.AuditLog(db)) {
    fun replaceRecoveryCodes(userId: UUID, hashes: List<String>) = db.tx { c ->
        c.prepare("DELETE FROM recovery_codes WHERE user_id = ?", arrayOf<Any?>(userId)).use { it.executeUpdate() }
        for (h in hashes) {
            c.prepare("INSERT INTO recovery_codes(id, user_id, code_hash) VALUES (?, ?, ?)", arrayOf<Any?>(UUID.randomUUID(), userId, h))
                .use { it.executeUpdate() }
        }
    }

    /** Marks a matching unused code as used. Single-use is enforced by the conditional update. */
    fun consumeRecoveryCode(userId: UUID, hash: String): Boolean {
        val rows = db.query("SELECT id, code_hash FROM recovery_codes WHERE user_id = ? AND used_at IS NULL", userId) {
            it.uuid("id") to it.getString("code_hash")
        }
        var match: UUID? = null
        for ((id, h) in rows) if (java.security.MessageDigest.isEqual(h.toByteArray(), hash.toByteArray())) match = id
        if (match == null) return false
        return db.update("UPDATE recovery_codes SET used_at = now() WHERE id = ? AND used_at IS NULL", match) == 1
    }

    fun deleteRecoveryCodes(userId: UUID) = db.update("DELETE FROM recovery_codes WHERE user_id = ?", userId)

    fun audit(userId: UUID?, username: String?, event: String, detail: String? = null, remote: String? = null, session: UUID? = null) =
        auditLog.record(userId, username, event, detail, remote, session)

    fun auditEvents(userId: UUID): List<String> = db.query("SELECT event FROM auth_audit WHERE user_id = ? ORDER BY id", userId) { it.getString("event") }
}

// ---------------------------------------------------------------- web sessions

/** One login of a browser. [id] names it in lists and logs; the cookie value itself is stored only as a hash. */
data class WebSession(
    val id: UUID, val userId: UUID, val stage: String, val createdAt: Instant, val lastUsedAt: Instant, val expiresAt: Instant,
    val remote: String?, val userAgent: String?,
    /** When this session last proved the second factor. */
    val secondFactorAt: Instant?,
)

class WebSessionStore(private val db: Db) {
    private fun hash(cookieValue: String) = dk.egernet.factory.security.Tokens.sha256Hex(cookieValue)

    private fun map(rs: ResultSet) = WebSession(
        rs.uuid("public_id"), rs.uuid("user_id"), rs.getString("stage"), rs.instant("created_at"), rs.instant("last_used_at"),
        rs.instant("expires_at"), rs.getString("remote"), rs.getString("user_agent"), rs.instantOrNull("second_factor_at"),
    )

    fun create(cookieValue: String, s: WebSession) {
        db.update(
            """INSERT INTO web_sessions(id, public_id, user_id, stage, created_at, last_used_at, expires_at, remote, user_agent, second_factor_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            hash(cookieValue), s.id, s.userId, s.stage, s.createdAt, s.lastUsedAt, s.expiresAt, s.remote, s.userAgent, s.secondFactorAt,
        )
    }

    fun find(cookieValue: String, now: Instant, idleSince: Instant): WebSession? = db.queryOne(
        "SELECT * FROM web_sessions WHERE id = ? AND expires_at > ? AND last_used_at > ?", hash(cookieValue), now, idleSince, map = ::map,
    )

    fun get(id: UUID): WebSession? = db.queryOne("SELECT * FROM web_sessions WHERE public_id = ?", id, map = ::map)

    fun listFull(userId: UUID, now: Instant, idleSince: Instant): List<WebSession> = db.query(
        "SELECT * FROM web_sessions WHERE user_id = ? AND stage = 'full' AND expires_at > ? AND last_used_at > ? ORDER BY last_used_at DESC, public_id",
        userId, now, idleSince, map = ::map,
    )

    fun touch(id: UUID, at: Instant, remote: String?) =
        db.update("UPDATE web_sessions SET last_used_at = ?, remote = COALESCE(?, remote) WHERE public_id = ? AND last_used_at < ?", at, remote, id, at)

    fun setSecondFactor(id: UUID, at: Instant) = db.update("UPDATE web_sessions SET second_factor_at = ? WHERE public_id = ?", at, id)

    fun delete(id: UUID): Boolean = db.update("DELETE FROM web_sessions WHERE public_id = ?", id) > 0

    /** Every session of [userId], pending logins too, except [keep]; returns those removed. */
    fun deleteAllFor(userId: UUID, keep: UUID? = null): List<WebSession> = db.query(
        "DELETE FROM web_sessions WHERE user_id = ? AND (?::uuid IS NULL OR public_id <> ?) RETURNING *", userId, keep, keep, map = ::map,
    )

    /** Removes and returns what is over at [now] or was not used since [idleSince]. */
    fun deleteExpired(now: Instant, idleSince: Instant): List<WebSession> =
        db.query("DELETE FROM web_sessions WHERE expires_at <= ? OR last_used_at <= ? RETURNING *", now, idleSince, map = ::map)

    /** The users with a session. */
    fun userIds(): Set<UUID> = db.query("SELECT DISTINCT user_id FROM web_sessions") { it.uuid("user_id") }.toSet()
}

/** A browser the user proved with a code (docs/ARCHITECTURE.md §4 "Known computers"). */
class KnownDevice(
    val id: UUID, val userId: UUID, val keyId: String, val publicKey: ByteArray, val userAgent: String?, val remote: String?,
    val createdAt: Instant, val provedAt: Instant, val lastUsedAt: Instant,
)

class KnownDeviceStore(private val db: Db) {
    private fun map(rs: ResultSet) = KnownDevice(
        rs.uuid("id"), rs.uuid("user_id"), rs.getString("key_id"), rs.getBytes("public_key"), rs.getString("user_agent"), rs.getString("remote"),
        rs.instant("created_at"), rs.instant("proved_at"), rs.instant("last_used_at"),
    )

    /** Adds [d], or renews the row its user has for the key; true when it was added. */
    fun put(d: KnownDevice): Boolean = db.query(
        """INSERT INTO known_devices(id, user_id, key_id, public_key, user_agent, remote, created_at, proved_at, last_used_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (user_id, key_id) DO UPDATE SET user_agent = EXCLUDED.user_agent, remote = EXCLUDED.remote,
             proved_at = EXCLUDED.proved_at, last_used_at = EXCLUDED.last_used_at
           RETURNING id""",
        d.id, d.userId, d.keyId, d.publicKey, d.userAgent, d.remote, d.createdAt, d.provedAt, d.lastUsedAt,
    ) { it.uuid("id") }.single() == d.id

    fun find(userId: UUID, keyId: String): KnownDevice? =
        db.queryOne("SELECT * FROM known_devices WHERE user_id = ? AND key_id = ?", userId, keyId, map = ::map)

    fun list(userId: UUID): List<KnownDevice> =
        db.query("SELECT * FROM known_devices WHERE user_id = ? ORDER BY last_used_at DESC, id", userId, map = ::map)

    fun touch(id: UUID, at: Instant, remote: String?) =
        db.update("UPDATE known_devices SET last_used_at = ?, remote = COALESCE(?, remote) WHERE id = ? AND last_used_at < ?", at, remote, id, at)

    fun delete(userId: UUID, id: UUID): KnownDevice? =
        db.queryOne("DELETE FROM known_devices WHERE user_id = ? AND id = ? RETURNING *", userId, id, map = ::map)

    fun deleteAllFor(userId: UUID, keepKey: String?): List<KnownDevice> =
        db.query("DELETE FROM known_devices WHERE user_id = ? AND (?::text IS NULL OR key_id <> ?) RETURNING *", userId, keepKey, keepKey, map = ::map)

    fun deleteExpired(unusedSince: Instant, provedBefore: Instant): List<KnownDevice> =
        db.query("DELETE FROM known_devices WHERE last_used_at <= ? OR proved_at <= ? RETURNING *", unusedSince, provedBefore, map = ::map)
}

// ---------------------------------------------------------------- agent sessions

/** `context_repos` as stored: comma-separated repository names. */
internal fun splitRepos(s: String?): List<String> = s?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
internal fun joinRepos(repos: Collection<String>): String = repos.distinct().joinToString(",")

data class SessionRecord(
    val id: UUID, val repo: String, val kind: String, val model: String, val status: String,
    val ownerId: UUID, val ownerUsername: String, val ownerDisplayName: String,
    val title: String?, val runId: UUID?, val parentSessionId: UUID?, val issueNumber: Int?,
    val claudeSessionId: String?, val costUsd: Double?, val numTurns: Int?, val lastActivity: String?,
    val createdAt: Instant, val updatedAt: Instant, val endedAt: Instant?,
    /** Member repositories of a workspace checked out for this session (docs/ARCHITECTURE.md §4 "Visibility"). */
    val contextRepos: List<String> = emptyList(),
) {
    fun toDto(live: Boolean) = AgentSessionDto(
        id = id.toString(), repo = repo, kind = kind, model = model, status = status,
        owner = OwnerDto(ownerUsername, ownerDisplayName), title = title, runId = runId?.toString(),
        parentSessionId = parentSessionId?.toString(), issueNumber = issueNumber,
        createdAt = createdAt.iso(), updatedAt = updatedAt.iso(), endedAt = endedAt?.iso(),
        costUsd = costUsd, numTurns = numTurns, lastActivity = lastActivity, live = live,
    )
}

class SessionStore(private val db: Db) {
    private val select = """SELECT s.*, u.username AS owner_username, u.display_name AS owner_display_name
        FROM agent_sessions s JOIN users u ON u.id = s.owner_id"""

    private fun map(rs: ResultSet) = SessionRecord(
        rs.uuid("id"), rs.getString("repo"), rs.getString("kind"), rs.getString("model"), rs.getString("status"),
        rs.uuid("owner_id"), rs.getString("owner_username"), rs.getString("owner_display_name"),
        rs.getString("title"), rs.uuidOrNull("run_id"), rs.uuidOrNull("parent_session_id"), rs.intOrNull("issue_number"),
        rs.getString("claude_session_id"), rs.doubleOrNull("cost_usd"), rs.intOrNull("num_turns"), rs.getString("last_activity"),
        rs.instant("created_at"), rs.instant("updated_at"), rs.instantOrNull("ended_at"),
        splitRepos(rs.getString("context_repos")),
    )

    fun create(
        repo: String, kind: String, model: String, status: String, ownerId: UUID, title: String?,
        runId: UUID? = null, parentSessionId: UUID? = null, issueNumber: Int? = null, contextRepos: List<String> = emptyList(),
        round: Int? = null,
    ): SessionRecord {
        val id = UUID.randomUUID()
        db.update(
            """INSERT INTO agent_sessions(id, repo, kind, model, status, owner_id, title, run_id, parent_session_id, issue_number, context_repos, round)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            id, repo, kind, model, status, ownerId, title, runId, parentSessionId, issueNumber, joinRepos(contextRepos), round,
        )
        return get(id)!!
    }

    /** Adds [repos] to the session's recorded context repositories (a chat's checkouts, as a union). */
    fun addContextRepos(id: UUID, repos: Collection<String>) {
        if (repos.isEmpty()) return
        db.tx { c ->
            val current = c.prepare("SELECT context_repos FROM agent_sessions WHERE id = ? FOR UPDATE", arrayOf<Any?>(id))
                .use { ps -> ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } } ?: return@tx
            val merged = (splitRepos(current) + repos).distinct()
            if (merged.size != splitRepos(current).size) {
                c.prepare("UPDATE agent_sessions SET context_repos = ? WHERE id = ?", arrayOf<Any?>(joinRepos(merged), id)).use { it.executeUpdate() }
            }
        }
    }

    fun get(id: UUID) = db.queryOne("$select WHERE s.id = ?", id, map = ::map)

    /** Deletes a chat session (events and attachments cascade). False when there is no such chat. */
    fun delete(id: UUID): Boolean = db.update("DELETE FROM agent_sessions WHERE id = ? AND kind = 'chat'", id) == 1

    fun list(repo: String?, kind: String?, activeOnly: Boolean): List<SessionRecord> {
        val where = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        if (repo != null) { where += "s.repo = ?"; params += repo }
        if (kind != null) { where += "s.kind = ?"; params += kind }
        if (activeOnly) where += "s.status IN ('starting','running','idle')"
        val w = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        return db.query("$select $w ORDER BY s.created_at DESC LIMIT 500", *params.toTypedArray(), map = ::map)
    }

    fun byRun(runId: UUID) = db.query("$select WHERE s.run_id = ? ORDER BY s.created_at", runId, map = ::map)

    fun setStatus(id: UUID, status: String, ended: Boolean = false) = db.update(
        "UPDATE agent_sessions SET status = ?, updated_at = now(), ended_at = CASE WHEN ? THEN now() ELSE ended_at END WHERE id = ?",
        status, ended, id,
    )

    fun reopen(id: UUID) = db.update("UPDATE agent_sessions SET ended_at = NULL, updated_at = now() WHERE id = ?", id)

    fun setClaudeSessionId(id: UUID, cid: String) =
        db.update("UPDATE agent_sessions SET claude_session_id = ?, updated_at = now() WHERE id = ?", cid, id)

    fun clearClaudeSessionId(id: UUID) =
        db.update("UPDATE agent_sessions SET claude_session_id = NULL, updated_at = now() WHERE id = ?", id)
    /** The session that started the Claude conversation [claudeSessionId] as a [kind]; null when there is none. */
    fun firstOfConversation(claudeSessionId: String, kind: String): UUID? =
        db.query("SELECT id FROM agent_sessions WHERE claude_session_id = ? AND kind = ? ORDER BY created_at LIMIT 1", claudeSessionId, kind) { it.getObject("id", UUID::class.java) }.firstOrNull()


    fun setUsage(id: UUID, cost: Double?, turns: Int?) =
        db.update("UPDATE agent_sessions SET cost_usd = ?, num_turns = ?, updated_at = now() WHERE id = ?", cost, turns, id)

    /** The kind of Claude credential (`oauth_token` / `api_key`) the session's process was last launched with. */
    fun setCredKind(id: UUID, kind: String) =
        db.update("UPDATE agent_sessions SET cred_kind = ? WHERE id = ?", kind.takeIf { it == "api_key" } ?: "oauth_token", id)

    fun setActivity(id: UUID, activity: String?) =
        db.update("UPDATE agent_sessions SET last_activity = ?, updated_at = now() WHERE id = ?", activity, id)

    fun setTitle(id: UUID, title: String) =
        db.update("UPDATE agent_sessions SET title = ?, updated_at = now() WHERE id = ? AND title IS NULL", title, id)

    fun countActiveByRepo(): Map<String, Int> = db.query(
        "SELECT repo, count(*) AS n FROM agent_sessions WHERE status IN ('starting','running') GROUP BY repo",
    ) { it.getString("repo") to it.getInt("n") }.toMap()

    /** Agents doing work right now: a chat mid-turn or a pipeline agent starting/running (all repos). */
    fun countBusy(): Int =
        db.queryOne("SELECT count(*) AS n FROM agent_sessions WHERE status IN ('starting','running')") { it.getInt("n") } ?: 0

    /**
     * On startup no process can be alive: chats become idle (resumable), and so do the advisors of runs that still need
     * a human; every other unfinished session (stage agents, advisors of ended runs) fails.
     */
    fun recoverAfterRestart() {
        db.update("UPDATE agent_sessions SET status = 'idle', updated_at = now() WHERE kind = 'chat' AND status IN ('starting','running')")
        db.update(
            """UPDATE agent_sessions s SET status = 'idle', updated_at = now() FROM runs r
               WHERE s.kind = 'advisor' AND s.status IN ('starting','running','idle') AND r.id = s.run_id AND r.status = 'needs_human'""",
        )
        db.update(
            """UPDATE agent_sessions s SET status = 'failed', updated_at = now(), ended_at = now()
               WHERE s.kind <> 'chat' AND s.status IN ('starting','running','idle')
                 AND NOT (s.kind = 'advisor' AND EXISTS (SELECT 1 FROM runs r WHERE r.id = s.run_id AND r.status = 'needs_human'))""",
        )
    }
}

// ---------------------------------------------------------------- events

class EventStore(private val db: Db) {
    private val counters = ConcurrentHashMap<UUID, AtomicLong>()

    private fun counter(sessionId: UUID) = counters.computeIfAbsent(sessionId) {
        AtomicLong(db.queryOne("SELECT COALESCE(max(seq), 0) AS m FROM events WHERE session_id = ?", sessionId) { it.getLong("m") } ?: 0)
    }

    @Synchronized
    fun append(sessionId: UUID, type: String, payload: JsonElement): EventDto {
        val seq = counter(sessionId).incrementAndGet()
        val ts = Instant.now()
        db.update(
            "INSERT INTO events(session_id, seq, ts, type, payload) VALUES (?, ?, ?, ?, ?)",
            sessionId, seq, ts, type, JsonbParam(payload.toString()),
        )
        return EventDto(seq, sessionId.toString(), ts.iso(), type, payload)
    }

    /** The `result` text of the session's last `claude` event of type `result`, or null. */
    fun lastResultText(sessionId: UUID): String? = db.queryOne(
        """SELECT payload->>'result' AS r FROM events WHERE session_id = ? AND type = 'claude' AND payload->>'type' = 'result'
           ORDER BY seq DESC LIMIT 1""",
        sessionId,
    ) { it.getString("r") }

    fun list(sessionId: UUID, after: Long, limit: Int): List<EventDto> = db.query(
        "SELECT seq, ts, type, payload::text AS p FROM events WHERE session_id = ? AND seq > ? ORDER BY seq LIMIT ?",
        sessionId, after, limit,
    ) { EventDto(it.getLong("seq"), sessionId.toString(), it.instant("ts").iso(), it.getString("type"), AppJson.parseToJsonElement(it.getString("p"))) }
}

// ---------------------------------------------------------------- runs & stages

data class StageRecord(
    val id: UUID, val runId: UUID, val role: String, val round: Int, val model: String, val status: String, val verdict: String?,
    val summary: String?, val findings: List<FindingDto>, val sessionId: UUID?, val startedAt: Instant?, val endedAt: Instant?,
    /** A warning the server recorded on the stage (docs/ARCHITECTURE.md §6 "Screenshots"); null: none. */
    val warning: String? = null,
    /** What a structured verdict says besides summary and findings; null for old stages and unstructured verdicts. */
    val details: dk.egernet.factory.StageDetailsDto? = null,
    /** The flow step the stage belongs to (docs/ARCHITECTURE.md §6 "Flow definitions"); null: none recorded. */
    val stepId: String? = null,
) {
    fun toDto(screenshots: List<dk.egernet.factory.ScreenshotDto> = emptyList(), images: List<dk.egernet.factory.GeneratedImageDto> = emptyList()) = StageDto(
        id.toString(), role, round, model, status, verdict, summary, findings, sessionId?.toString(), startedAt?.iso(), endedAt?.iso(),
        screenshots, images, warning,
        headline = details?.headline, checked = details?.checked.orEmpty(),
        evidence = details?.evidence.orEmpty(), notes = details?.notes.orEmpty(),
    )
}

data class RunRecord(
    val id: UUID, val repo: String, val issueNumber: Int, val issueTitle: String, val issueKind: String,
    val status: String, val round: Int, val maxRounds: Int, val branch: String?, val prNumber: Int?, val prUrl: String?,
    val ownerId: UUID, val ownerUsername: String, val ownerDisplayName: String, val startedBySessionId: UUID?,
    val error: String?, val createdAt: Instant, val updatedAt: Instant, val endedAt: Instant?,
    /** JSON of [dk.egernet.factory.RunSandboxDto], set when the run prepared its workspace. */
    val sandboxJson: String? = null,
    /** Set for a release run (docs/ARCHITECTURE.md §6 "Releases"). */
    val releaseId: UUID? = null,
    /** The branch the run starts from and merges into; null = the repository's default branch. */
    val baseBranch: String? = null,
    /** The run's advisor session (docs/ARCHITECTURE.md §6 "Conversation at needs human"). */
    val advisorSessionId: UUID? = null,
    /** The worktree HEAD the last completed review saw; set when the conversation starts. */
    val reviewedSha: String? = null,
    /** [dk.egernet.factory.ReviewState]. */
    val reviewState: String = dk.egernet.factory.ReviewState.NONE,
    val followUpFrom: Int? = null,
    /** The failed run this one continues from (docs/ARCHITECTURE.md §6 "Retrying a run"). */
    val continuesRunId: UUID? = null,
    /** The spec the builder got: written by this run's spec-writer or reused from [continuesRunId]. */
    val spec: String? = null,
    /** The builder's last final message (for a step retry, whose reviewers need it). */
    val builderSummary: String? = null,
    /** [dk.egernet.factory.FailureKind] of a failed run. */
    val failureKind: String? = null,
    /** [dk.egernet.factory.FailedStep] that failed after the builder finished. */
    val failedStep: String? = null,
    /** A workspace run: the member repository it changes and its directory (docs/ARCHITECTURE.md §6 "Workspace runs"). */
    val targetRepo: String? = null,
    val targetDir: String? = null,
    /** Member repositories checked out for this run (docs/ARCHITECTURE.md §4 "Visibility"). */
    val contextRepos: List<String> = emptyList(),
    /** [dk.egernet.factory.MergePolicy] snapshotted when the run was created (docs/ARCHITECTURE.md §6 "Merge policy"). */
    val mergePolicy: String = dk.egernet.factory.MergePolicy.AUTOMATIC,
    /** The pull request was merged on GitHub, outside Agern; [mergedBy] is who merged it, when GitHub reports it. */
    val mergedOnGitHub: Boolean = false,
    val mergedBy: String? = null,
    /** JSON of [dk.egernet.factory.RunChecksDto] (without the waiting times): the checks last evaluated before a merge. */
    val checksJson: String? = null,
    /** While `waiting_for_checks`: since when, and when it stops waiting (docs/ARCHITECTURE.md §6 "Checks before a merge"). */
    val checksWaitingSince: Instant? = null,
    val checksDeadline: Instant? = null,
    /** Who approved the merge that waits for its checks: a username, or null for the approver agent. */
    val mergeApprovedBy: String? = null,
    /** Set while the run sleeps before retrying an operation that failed for lack of network. */
    val wait: RunWait? = null,
    /** [dk.egernet.factory.RunKind]: `issue`, or `sync` (brings a release up to date; [issueNumber] is 0). */
    val kind: String = dk.egernet.factory.RunKind.ISSUE,
    /** A sync run: the commit it last pushed to its release branch. */
    val syncPushedSha: String? = null,
    /** JSON of [dk.egernet.factory.RunSandboxVmDto]: the run's sandbox VM decision and preview; null for runs without one. */
    val sandboxVmJson: String? = null,
    /** Update rounds started on the run, and its limit ("Update and merge", docs/ARCHITECTURE.md §6 "Retrying a run"). */
    val updateRounds: Int = 0,
    val maxUpdateRounds: Int = 0,
    /** JSON list of [dk.egernet.factory.RunOverlapDto]: other active runs of the project when the run started. */
    val overlapsJson: String? = null,
    /** A partial delivery (docs/ARCHITECTURE.md §6 "Partial delivery"): merging it leaves the issue open. */
    val partial: Boolean = false,
    /** Who marked the run partial or complete on the run page; null when the spec decided (or nobody changed it). */
    val partialSetBy: String? = null,
    /** JSON of [dk.egernet.factory.RunDeliveryDto]: the spec's Delivery plan; null when the spec has none. */
    val deliveryJson: String? = null,
    /** JSON of [dk.egernet.factory.RunProjectFilesDto]: the project files the run got; null for runs from before. */
    val projectFilesJson: String? = null,
    /** JSON of [dk.egernet.factory.RunEscalationDto]: the approver's structured escalation; null without one. */
    val escalationJson: String? = null,
    /** The id of the run's "Agern: before/after screenshots" pull request comment (docs/ARCHITECTURE.md §6 "Screenshots"). */
    val screenshotsCommentId: Long? = null,
    /** JSON list of [dk.egernet.factory.RunCheckRerunDto]: the automatic re-runs of failed checks; null: none. */
    val checkRerunsJson: String? = null,
    /**
     * While a `needs_human` run is watched after its checks failed (docs/ARCHITECTURE.md §6 "Watching after a failure"):
     * the head commit it is watched and pinned for, and until when.
     */
    val checksWatchSha: String? = null,
    val checksWatchUntil: Instant? = null,
    /** JSON of [dk.egernet.factory.RunReviewInfo]: what a review run reviews; null for every other kind. */
    val reviewJson: String? = null,
    /** The commit and base branch the last review round looked at (docs/ARCHITECTURE.md §6 "What an approval covers"). */
    val gateSha: String? = null,
    val gateBase: String? = null,
    /** The reviewers of that round are done. */
    val gateReviewed: Boolean = false,
    /** The commit and base branch the current approval covers; null without one. */
    val approvedSha: String? = null,
    val approvedBase: String? = null,
    /** A person gave the approval after seeing which protected files the commit changes (§6 "Protected files"). */
    val approvedProtected: Boolean = false,
    /** JSON of [dk.egernet.factory.RunMergeTargetDto]: the target last shown to people. */
    val mergeTargetJson: String? = null,
    /** The flow version the run was started with, both null for `standard`; the snapshot is read with [RunStore.flowSnapshot]. */
    val flowId: UUID? = null,
    val flowVersion: Int? = null,
) {
    /** [mergeTargetJson] decoded; null when there is none (or it cannot be read). */
    val mergeTarget: dk.egernet.factory.RunMergeTargetDto?
        get() = mergeTargetJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunMergeTargetDto.serializer(), it) }.getOrNull() }

    val isSync: Boolean get() = kind == dk.egernet.factory.RunKind.SYNC

    /** A review run of a pull request a person opened (docs/ARCHITECTURE.md §6 "Review runs"). */
    val isReview: Boolean get() = kind == dk.egernet.factory.RunKind.REVIEW

    /** [reviewJson] decoded; null when there is none (or it cannot be read). */
    val review: dk.egernet.factory.RunReviewInfo?
        get() = reviewJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunReviewInfo.serializer(), it) }.getOrNull() }

    /** [projectFilesJson] decoded; null when there is none (or it cannot be read). */
    val projectFiles: dk.egernet.factory.RunProjectFilesDto?
        get() = projectFilesJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunProjectFilesDto.serializer(), it) }.getOrNull() }

    /** [sandboxVmJson] decoded; null when there is none (or it cannot be read). */
    val sandboxVm: dk.egernet.factory.RunSandboxVmDto?
        get() = sandboxVmJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunSandboxVmDto.serializer(), it) }.getOrNull() }

    /** [checksJson] decoded; null when there is none (or it cannot be read). */
    val checks: dk.egernet.factory.RunChecksDto?
        get() = checksJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunChecksDto.serializer(), it) }.getOrNull() }

    /** [checkRerunsJson] decoded, oldest first; empty when there is none (or it cannot be read). */
    val checkReruns: List<dk.egernet.factory.RunCheckRerunDto>
        get() = checkRerunsJson?.let { runCatching { AppJson.decodeFromString(checkRerunListSer, it) }.getOrNull() }.orEmpty()

    /**
     * Whether Agern watches this run's checks at [now] (docs/ARCHITECTURE.md §6 "Watching after a failure"): it needs a
     * human because the checks failed at the merge, a head is watched, and the deadline has not passed.
     */
    fun checksWatched(now: Instant): Boolean =
        status == dk.egernet.factory.RunStatus.NEEDS_HUMAN && failureKind == dk.egernet.factory.FailureKind.CHECKS &&
            failedStep == dk.egernet.factory.FailedStep.MERGE && checksWatchSha != null && checksWatchUntil?.isAfter(now) == true

    /** Whether the owner can start an update round now ([updatable]). */
    val updateAvailable: Boolean get() = updatable(status, failureKind, branch, prNumber, updateRounds, maxUpdateRounds)

    /** Whether the owner can bring the branch up to date now, "Update from base branch" ([updatableOnDemand]). */
    val updateOnDemand: Boolean get() =
        updatableOnDemand(status, releaseId, kind, mergePolicy, branch, prNumber, updateRounds, maxUpdateRounds)

    /** [overlapsJson] decoded; empty when there is none (or it cannot be read). */
    val overlaps: List<dk.egernet.factory.RunOverlapDto>
        get() = overlapsJson?.let { runCatching { AppJson.decodeFromString(overlapListSer, it) }.getOrNull() }.orEmpty()

    /** [deliveryJson] decoded; null when there is none (or it cannot be read). */
    val delivery: dk.egernet.factory.RunDeliveryDto?
        get() = deliveryJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunDeliveryDto.serializer(), it) }.getOrNull() }

    /** [escalationJson] decoded; null when there is none (or it cannot be read). */
    val escalation: dk.egernet.factory.RunEscalationDto?
        get() = escalationJson?.let { decodeEscalation(it) }
}

internal fun decodeEscalation(json: String): dk.egernet.factory.RunEscalationDto? =
    runCatching { AppJson.decodeFromString(dk.egernet.factory.RunEscalationDto.serializer(), json) }.getOrNull()

internal val overlapListSer = ListSerializer(dk.egernet.factory.RunOverlapDto.serializer())
internal val updatePullListSer = ListSerializer(dk.egernet.factory.RunUpdatePullDto.serializer())

/**
 * The rule for "Update from base branch" (docs/ARCHITECTURE.md §6 "Retrying a run"): a single run (no release, not a
 * sync run) that needs a human (any merge policy, any failure), or is `ready` under policy `github`; with a branch, a
 * pull request and update rounds left.
 */
fun updatableOnDemand(
    status: String?, releaseId: UUID?, kind: String, mergePolicy: String, branch: String?, prNumber: Int?, updateRounds: Int, maxUpdateRounds: Int,
): Boolean = releaseId == null && kind == dk.egernet.factory.RunKind.ISSUE &&
    (status == RunStatus.NEEDS_HUMAN || (status == RunStatus.READY && mergePolicy == dk.egernet.factory.MergePolicy.GITHUB)) &&
    branch != null && prNumber != null && updateRounds < maxUpdateRounds

/**
 * The one rule for "Update and merge": a run that needs a human because its merge was refused for a conflict with its
 * target ([dk.egernet.factory.FailureKind.UPDATABLE]), with a branch and a pull request, and update rounds left.
 */
fun updatable(status: String?, failureKind: String?, branch: String?, prNumber: Int?, updateRounds: Int, maxUpdateRounds: Int): Boolean =
    status == RunStatus.NEEDS_HUMAN && failureKind in dk.egernet.factory.FailureKind.UPDATABLE && branch != null && prNumber != null &&
        updateRounds < maxUpdateRounds

/** One row of `run_updates`: an update round of a run (see [dk.egernet.factory.RunUpdateDto]). */
data class RunUpdateRecord(
    val id: UUID, val runId: UUID, val number: Int, val round: Int, val maxRounds: Int, val trigger: String, val target: String,
    val reason: String?, val status: String, val mergeStatus: String?, val targetSha: String?, val headBefore: String?,
    val headAfter: String?, val incomingCount: Int, val incoming: List<String>, val conflicts: List<String>,
    val migrations: List<String>, val commits: List<String>, val error: String?, val startedAt: Instant, val endedAt: Instant?,
    val pulls: List<dk.egernet.factory.RunUpdatePullDto> = emptyList(),
) {
    /** E.g. "Update round 1 of 2 (automatic): merged `release/1.0` (3 commits); 2 conflicted files; builder added 1 commit — resolved". */
    val summary: String get() {
        fun n(k: Int, one: String, many: String = one + "s") = "$k ${if (k == 1) one else many}"
        val parts = mutableListOf<String>()
        when (mergeStatus) {
            UpdateMerge.UP_TO_DATE -> parts += "already up to date with `$target`"
            UpdateMerge.MERGED, UpdateMerge.CONFLICT -> parts += "merged `$target` (${n(incomingCount, "commit")})"
        }
        if (conflicts.isNotEmpty()) parts += n(conflicts.size, "conflicted file")
        if (migrations.isNotEmpty()) parts += n(migrations.size, "migration problem")
        if (commits.isNotEmpty()) parts += "builder added ${n(commits.size, "commit")}"
        val head = "Update round $number of $maxRounds" + if (trigger in UpdateTrigger.AUTOMATIC) " (automatic)" else ""
        return head + (if (parts.isEmpty()) "" else ": " + parts.joinToString("; ")) + " — $status"
    }

    fun toDto() = dk.egernet.factory.RunUpdateDto(
        number, round, maxRounds, trigger, target, reason, status, mergeStatus, targetSha, incomingCount, incoming, conflicts,
        migrations, commits, error, startedAt.iso(), endedAt?.iso(), summary, pulls,
    )
}

/** [RunUpdateRecord.trigger]. */
object UpdateTrigger {
    const val OWNER = "owner"; const val RELEASE = "release"
    /** Started by Agern because the run's target moved (docs/ARCHITECTURE.md §6 "Retrying a run", "Update and merge"). */
    const val BASE_MOVED = "base_moved"
    /** The triggers of rounds no person started. */
    val AUTOMATIC = setOf(RELEASE, BASE_MOVED)
}

/** [RunUpdateRecord.mergeStatus]. */
object UpdateMerge { const val UP_TO_DATE = "up_to_date"; const val MERGED = "merged"; const val CONFLICT = "conflict" }

/** [RunUpdateRecord.status]. */
object UpdateStatus {
    const val RUNNING = "running"; const val RESOLVED = "resolved"; const val FAILED = "failed"; const val CANCELLED = "cancelled"
}

private val stringListSer = ListSerializer(String.serializer())

private fun jsonList(list: List<String>) = JsonbParam(AppJson.encodeToString(stringListSer, list))

private fun ResultSet.stringList(col: String): List<String> =
    getString(col)?.let { runCatching { AppJson.decodeFromString(stringListSer, it) }.getOrNull() }.orEmpty()

internal val checkRerunListSer = ListSerializer(dk.egernet.factory.RunCheckRerunDto.serializer())

/** A `run_updates` row selected with [RUN_UPDATE_COLUMNS]. */
internal fun mapRunUpdate(rs: ResultSet) = RunUpdateRecord(
    rs.uuid("id"), rs.uuid("run_id"), rs.getInt("number"), rs.getInt("round"), rs.getInt("max_rounds"), rs.getString("trigger"),
    rs.getString("target"), rs.getString("reason"), rs.getString("status"), rs.getString("merge_status"), rs.getString("target_sha"),
    rs.getString("head_before"), rs.getString("head_after"), rs.getInt("incoming_count"), rs.stringList("incoming_text"),
    rs.stringList("conflicts_text"), rs.stringList("migrations_text"), rs.stringList("commits_text"), rs.getString("error"),
    rs.instant("started_at"), rs.instantOrNull("ended_at"),
    rs.getString("pulls_text")?.let { runCatching { AppJson.decodeFromString(updatePullListSer, it) }.getOrNull() }.orEmpty(),
)

/** The columns of `run_updates u` for [mapRunUpdate] (JSON lists as text). */
internal const val RUN_UPDATE_COLUMNS = "u.*, u.incoming::text AS incoming_text, u.conflicts::text AS conflicts_text, " +
    "u.migrations::text AS migrations_text, u.commits::text AS commits_text, u.pulls::text AS pulls_text"

/** A run's network wait (docs/ARCHITECTURE.md §6 "Transient failures"): see [dk.egernet.factory.RunWaitDto]. */
data class RunWait(val reason: String, val since: Instant, val nextAt: Instant, val attempts: Int, val detail: String)

/** The wait columns of `runs` (aliased with [prefix]) as a [RunWait], or null when there is none. */
internal fun ResultSet.runWait(prefix: String = ""): RunWait? {
    val reason = getString("${prefix}wait_reason") ?: return null
    val since = instantOrNull("${prefix}wait_since") ?: return null
    val next = instantOrNull("${prefix}wait_next_at") ?: return null
    return RunWait(reason, since, next, getInt("${prefix}wait_attempts"), getString("${prefix}wait_detail") ?: "")
}

/** Statuses in which a run can be waiting for the network. */
internal val WAITABLE_STATUSES = setOf(RunStatus.QUEUED, RunStatus.SPEC, RunStatus.BUILDING, RunStatus.REVIEWING, RunStatus.APPROVING)

internal fun RunWait.toDto() = dk.egernet.factory.RunWaitDto(reason, since.iso(), nextAt.iso(), attempts, detail.ifBlank { "The network could not be reached" })

/** [clock]: the time source of the checks watch shown on a run ([RunRecord.checksWatched]); tests use a controllable one. */
class RunStore(
    private val db: Db, private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    /** Applied to every error text before it is stored: it may quote the output of git or of an agent's container. */
    private val redact: (String) -> String = { it },
) {
    val workflowReviews = WorkflowReviewStore(db)

    companion object {
        /** The error of a sync run a restart interrupted. */
        const val SYNC_RESTART_ERROR = "Server restarted while the release branch was being brought up to date; use \"Bring up to date\" again."

        /** The error of a review run a restart interrupted (docs/ARCHITECTURE.md §6 "Review runs"). */
        const val REVIEW_RESTART_ERROR = "Server restarted while the review run was in progress; start a new review run on the pull request."

        /** The statuses of an active run, as SQL. */
        private const val ACTIVE_SQL = "'queued','spec','building','reviewing','approving','waiting_for_checks','needs_human'"

        /** How many automatic re-runs of failed checks a run keeps (the newest). */
        const val MAX_CHECK_RERUNS = 20
    }

    private val screenshots = ScreenshotStore(db)
    private val images = ImageStore(db)
    private val findingsSer = ListSerializer(FindingDto.serializer())
    private val select = """SELECT r.*, r.other_runs::text AS other_runs_text, r.delivery::text AS delivery_text, r.escalation::text AS escalation_text, r.review::text AS review_text, u.username AS owner_username, u.display_name AS owner_display_name
        FROM runs r JOIN users u ON u.id = r.owner_id"""

    private fun map(rs: ResultSet) = RunRecord(
        rs.uuid("id"), rs.getString("repo"), rs.getInt("issue_number"), rs.getString("issue_title"), rs.getString("issue_kind"),
        rs.getString("status"), rs.getInt("round"), rs.getInt("max_rounds"), rs.getString("branch"), rs.intOrNull("pr_number"),
        rs.getString("pr_url"), rs.uuid("owner_id"), rs.getString("owner_username"), rs.getString("owner_display_name"),
        rs.uuidOrNull("started_by_session_id"), rs.getString("error"), rs.instant("created_at"), rs.instant("updated_at"),
        rs.instantOrNull("ended_at"), rs.getString("sandbox"), rs.uuidOrNull("release_id"), rs.getString("base_branch"),
        rs.uuidOrNull("advisor_session_id"), rs.getString("reviewed_sha"), rs.getString("review_state"), rs.intOrNull("follow_up_from"),
        rs.uuidOrNull("continues_run_id"), rs.getString("spec"), rs.getString("builder_summary"),
        rs.getString("failure_kind"), rs.getString("failed_step"),
        rs.getString("target_repo"), rs.getString("target_dir"), splitRepos(rs.getString("context_repos")),
        rs.getString("merge_policy"), rs.getBoolean("merged_on_github"), rs.getString("merged_by"),
        rs.getString("checks"), rs.instantOrNull("checks_waiting_since"), rs.instantOrNull("checks_deadline"),
        rs.getString("merge_approved_by"), rs.runWait(), rs.getString("kind"), rs.getString("sync_pushed_sha"),
        rs.getString("sandbox_vm"), rs.getInt("update_rounds"), rs.getInt("max_update_rounds"), rs.getString("other_runs_text"),
        rs.getBoolean("partial"), rs.getString("partial_set_by"), rs.getString("delivery_text"),
        projectFilesJson = rs.getString("project_files"),
        escalationJson = rs.getString("escalation_text"),
        screenshotsCommentId = rs.getLong("screenshots_comment_id").takeUnless { rs.wasNull() },
        checkRerunsJson = rs.getString("check_reruns"),
        checksWatchSha = rs.getString("checks_watch_sha"),
        checksWatchUntil = rs.instantOrNull("checks_watch_until"),
        reviewJson = rs.getString("review_text"),
        gateSha = rs.getString("gate_sha"), gateBase = rs.getString("gate_base"), gateReviewed = rs.getBoolean("gate_reviewed"),
        approvedSha = rs.getString("approved_sha"), approvedBase = rs.getString("approved_base"),
        approvedProtected = rs.getBoolean("approved_protected"),
        mergeTargetJson = rs.getString("merge_target"),
        flowId = rs.uuidOrNull("flow_id"), flowVersion = rs.intOrNull("flow_version"),
    )

    private fun mapStage(rs: ResultSet) = StageRecord(
        rs.uuid("id"), rs.uuid("run_id"), rs.getString("role"), rs.getInt("round"), rs.getString("model"), rs.getString("status"),
        rs.getString("verdict"), rs.getString("summary"),
        AppJson.decodeFromString(findingsSer, rs.getString("findings_text")),
        rs.uuidOrNull("session_id"), rs.instantOrNull("started_at"), rs.instantOrNull("ended_at"), rs.getString("warning"),
        rs.getString("details_text")?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.StageDetailsDto.serializer(), it) }.getOrNull() },
        rs.getString("step_id"),
    )

    /**
     * Creates a run unless the issue already has an active one (checked under a row lock on the repo/issue).
     * A release run has [releaseId] and [baseBranch] (`release/<name>`).
     */
    fun createIfNoActive(
        repo: String, issueNumber: Int, issueTitle: String, issueKind: String, maxRounds: Int, ownerId: UUID, startedBy: UUID?,
        releaseId: UUID? = null, baseBranch: String? = null, continuesRunId: UUID? = null, spec: String? = null,
        targetRepo: String? = null, targetDir: String? = null, contextRepos: List<String> = emptyList(),
        mergePolicy: String = dk.egernet.factory.MergePolicy.AUTOMATIC,
        maxUpdateRounds: Int = 2,
    ): RunRecord? {
        val id = UUID.randomUUID()
        val inserted = db.tx { c ->
            c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("$repo#$issueNumber")).use { it.executeQuery().close() }
            val active = c.prepare(
                "SELECT count(*) FROM runs WHERE repo = ? AND issue_number = ? AND kind = 'issue' AND status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human')",
                arrayOf<Any?>(repo, issueNumber),
            ).use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
            if (active > 0) return@tx false
            c.prepare(
                """INSERT INTO runs(id, repo, issue_number, issue_title, issue_kind, status, max_rounds, owner_id, started_by_session_id,
                     release_id, base_branch, continues_run_id, spec, target_repo, target_dir, context_repos, merge_policy, max_update_rounds)
                   VALUES (?, ?, ?, ?, ?, 'queued', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                arrayOf<Any?>(
                    id, repo, issueNumber, issueTitle, issueKind, maxRounds, ownerId, startedBy, releaseId, baseBranch, continuesRunId, spec,
                    targetRepo, targetDir, joinRepos(contextRepos), mergePolicy, maxUpdateRounds,
                ),
            ).use { it.executeUpdate() }
            true
        }
        return if (inserted) get(id) else null
    }

    /**
     * Creates a sync run of release [releaseId] (docs/ARCHITECTURE.md §6 "Bringing a release up to date"): `kind = sync`,
     * `issue_number = 0`, starting from and pushing to [releaseBranch], working on the local branch [branch]. Null when
     * the release already has a sync run in progress (checked under a per-release advisory lock).
     */
    fun createSync(
        id: UUID, repo: String, title: String, maxRounds: Int, ownerId: UUID, releaseId: UUID, releaseBranch: String, branch: String,
    ): RunRecord? {
        val inserted = db.tx { c ->
            c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("sync:$releaseId")).use { it.executeQuery().close() }
            val active = c.prepare(
                "SELECT count(*) FROM runs WHERE release_id = ? AND kind = 'sync' AND status IN ('queued','building','reviewing')",
                arrayOf<Any?>(releaseId),
            ).use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
            if (active > 0) return@tx false
            c.prepare(
                """INSERT INTO runs(id, repo, issue_number, issue_title, issue_kind, status, max_rounds, owner_id, release_id, base_branch,
                     branch, kind)
                   VALUES (?, ?, 0, ?, 'task', 'queued', ?, ?, ?, ?, ?, 'sync')""",
                arrayOf<Any?>(id, repo, title, maxRounds, ownerId, releaseId, releaseBranch, branch),
            ).use { it.executeUpdate() }
            true
        }
        return if (inserted) get(id) else null
    }

    /**
     * Creates a review run of pull request [prNumber] of [prRepo] (docs/ARCHITECTURE.md §6 "Review runs"): `kind = review`,
     * `issue_number = 0`, local branch [branch], no fix or update rounds. Null when the pull request already has an active
     * run of any kind (checked under an advisory lock on the pull request, so two concurrent starts create one run).
     * [releaseId]: a release-linked review run of a pull item (docs/ARCHITECTURE.md §6 "External pull requests").
     */
    fun createReviewIfNoActive(
        id: UUID, repo: String, prRepo: String, prNumber: Int, prUrl: String, title: String, ownerId: UUID, startedBy: UUID?,
        baseBranch: String, branch: String, mergePolicy: String, review: dk.egernet.factory.RunReviewInfo, releaseId: UUID? = null,
    ): RunRecord? {
        val inserted = db.tx { c ->
            c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("$prRepo#pr$prNumber")).use { it.executeQuery().close() }
            val active = c.prepare(
                "SELECT count(*) FROM runs WHERE COALESCE(target_repo, repo) = ? AND pr_number = ? AND status IN ($ACTIVE_SQL)",
                arrayOf<Any?>(prRepo, prNumber),
            ).use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
            if (active > 0) return@tx false
            c.prepare(
                """INSERT INTO runs(id, repo, issue_number, issue_title, issue_kind, status, max_rounds, owner_id, started_by_session_id,
                     base_branch, branch, pr_number, pr_url, merge_policy, max_update_rounds, kind, review, release_id)
                   VALUES (?, ?, 0, ?, 'task', 'queued', 0, ?, ?, ?, ?, ?, ?, ?, 0, 'review', ?, ?)""",
                arrayOf<Any?>(
                    id, repo, title, ownerId, startedBy, baseBranch, branch, prNumber, prUrl, mergePolicy,
                    JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunReviewInfo.serializer(), review)), releaseId,
                ),
            ).use { it.executeUpdate() }
            true
        }
        return if (inserted) get(id) else null
    }

    /** The newest active run (any kind) that has pull request [prNumber] of [prRepo], or null. */
    fun activeRunForPull(prRepo: String, prNumber: Int): RunRecord? = db.queryOne(
        "$select WHERE COALESCE(r.target_repo, r.repo) = ? AND r.pr_number = ? AND r.status IN ($ACTIVE_SQL) ORDER BY r.created_at DESC LIMIT 1",
        prRepo, prNumber, map = ::map,
    )

    /** Whether a run that is no review run recorded pull request [prNumber] of [prRepo]: Agern opened it. */
    fun ownsPull(prRepo: String, prNumber: Int): Boolean = (db.queryOne(
        "SELECT count(*) AS n FROM runs WHERE COALESCE(target_repo, repo) = ? AND pr_number = ? AND kind <> 'review'",
        prRepo, prNumber,
    ) { it.getInt("n") } ?: 0) > 0

    /** The pull request numbers of [prRepo] that a run that is no review run recorded: Agern opened them ([ownsPull], batched). */
    fun ownPullNumbers(prRepo: String): Set<Int> = db.query(
        "SELECT DISTINCT pr_number FROM runs WHERE COALESCE(target_repo, repo) = ? AND pr_number IS NOT NULL AND kind <> 'review'", prRepo,
    ) { it.getInt("pr_number") }.toSet()

    /** Records what review run [id] reviews (its reviewed commit and commit authors, after its set-up). */
    fun setReview(id: UUID, review: dk.egernet.factory.RunReviewInfo) = db.update(
        "UPDATE runs SET review = ?, updated_at = now() WHERE id = ?",
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunReviewInfo.serializer(), review)), id,
    )

    /** The latest sync run of release [releaseId], or null. */
    fun latestSync(releaseId: UUID): RunRecord? =
        db.queryOne("$select WHERE r.release_id = ? AND r.kind = 'sync' ORDER BY r.created_at DESC LIMIT 1", releaseId, map = ::map)

    /** The latest sync run of each of [releaseIds] (one query). */
    fun latestSyncs(releaseIds: Collection<UUID>): Map<UUID, RunRecord> {
        if (releaseIds.isEmpty()) return emptyMap()
        return db.query(
            "SELECT DISTINCT ON (r.release_id) r.*, r.other_runs::text AS other_runs_text, r.delivery::text AS delivery_text, r.escalation::text AS escalation_text, r.review::text AS review_text, u.username AS owner_username, u.display_name AS owner_display_name " +
                "FROM runs r JOIN users u ON u.id = r.owner_id WHERE r.kind = 'sync' AND r.release_id IN (" +
                releaseIds.joinToString(",") { "?" } + ") ORDER BY r.release_id, r.created_at DESC",
            *releaseIds.toTypedArray(), map = ::map,
        ).associateBy { it.releaseId!! }
    }

    /** A sync run pushed [sha] to its release branch. */
    fun setSyncPushed(id: UUID, sha: String) =
        db.update("UPDATE runs SET sync_pushed_sha = ?, updated_at = now() WHERE id = ?", sha, id)

    fun get(id: UUID) = db.queryOne("$select WHERE r.id = ?", id, map = ::map)

    /**
     * A failed (or cancelled) run becomes active again for a step retry: `queued`, error, end time and failure cleared.
     * Refused (false) when the run is not failed/cancelled any more or the issue has another active run; checked under
     * the same lock as [createIfNoActive].
     */
    fun reactivate(id: UUID): Boolean = db.tx { c ->
        val run = get(id) ?: return@tx false
        c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("${run.repo}#${run.issueNumber}")).use { it.executeQuery().close() }
        val active = c.prepare(
            "SELECT count(*) FROM runs WHERE repo = ? AND issue_number = ? AND id <> ? AND kind = 'issue' AND status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human')",
            arrayOf<Any?>(run.repo, run.issueNumber, id),
        ).use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
        if (active > 0) return@tx false
        c.prepare(
            """UPDATE runs SET status = 'queued', error = NULL, ended_at = NULL, failure_kind = NULL, failed_step = NULL, updated_at = now()
               WHERE id = ? AND status IN ('failed','cancelled')""",
            arrayOf<Any?>(id),
        ).use { it.executeUpdate() } == 1
    }

    /**
     * An update round starts ("Update and merge"): an updatable `needs_human` run ([RunRecord.updateAvailable]) becomes
     * `building` in round [round], with one more update round counted and its error and failure cleared. One
     * conditional update, so of two concurrent starts only one wins (false for the other).
     */
    fun startUpdate(
        id: UUID, round: Int, from: Set<String> = setOf(RunStatus.NEEDS_HUMAN), updatableKindRequired: Boolean = true,
    ): Boolean {
        require(from.isNotEmpty())
        val kind = if (updatableKindRequired) " AND failure_kind IN ('migration_conflict', 'merge_conflict')" else ""
        return db.update(
            """UPDATE runs SET status = 'building', round = ?, update_rounds = update_rounds + 1, error = NULL, failure_kind = NULL,
                 failed_step = NULL, checks_watch_sha = NULL, checks_watch_until = NULL, updated_at = now()
               WHERE id = ? AND status IN (${from.joinToString(",") { "?" }})$kind
                 AND branch IS NOT NULL AND pr_number IS NOT NULL AND update_rounds < max_update_rounds""",
            round, id, *from.toTypedArray(),
        ) == 1
    }

    /** Why [startReadyUpdate] did not start the round. */
    enum class ReadyUpdateRefusal { ACTIVE_RUN_EXISTS, NOT_AVAILABLE }

    /**
     * "Update from base branch" on a `ready` run of policy `github`: the run becomes `building` again in round [round],
     * with one more update round counted and its end time cleared. Refused when the issue has another active run (checked
     * under the same lock as [createIfNoActive] and [reactivate]) or the run is not such a run any more. Null when started.
     */
    fun startReadyUpdate(id: UUID, round: Int): ReadyUpdateRefusal? = db.tx { c ->
        val run = get(id) ?: return@tx ReadyUpdateRefusal.NOT_AVAILABLE
        c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("${run.repo}#${run.issueNumber}")).use { it.executeQuery().close() }
        val active = c.prepare(
            "SELECT count(*) FROM runs WHERE repo = ? AND issue_number = ? AND id <> ? AND kind = 'issue' AND status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human')",
            arrayOf<Any?>(run.repo, run.issueNumber, id),
        ).use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
        if (active > 0) return@tx ReadyUpdateRefusal.ACTIVE_RUN_EXISTS
        val n = c.prepare(
            """UPDATE runs SET status = 'building', round = ?, update_rounds = update_rounds + 1, error = NULL, ended_at = NULL,
                 failure_kind = NULL, failed_step = NULL, updated_at = now()
               WHERE id = ? AND status = 'ready' AND merge_policy = 'github' AND release_id IS NULL AND kind = 'issue'
                 AND branch IS NOT NULL AND pr_number IS NOT NULL AND update_rounds < max_update_rounds""",
            arrayOf<Any?>(round, id),
        ).use { it.executeUpdate() }
        if (n == 1) null else ReadyUpdateRefusal.NOT_AVAILABLE
    }

    /**
     * The other active issue runs of [repo] (not [exceptId], no sync runs), newest first, at most [limit]: what a run that
     * starts now is warned about (docs/ARCHITECTURE.md §6 "Other active runs").
     */
    fun otherActiveIssueRuns(repo: String, exceptId: UUID, limit: Int = 10): List<RunRecord> = db.query(
        """$select WHERE r.repo = ? AND r.id <> ? AND r.kind = 'issue'
           AND r.status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human')
           ORDER BY r.created_at DESC LIMIT ?""",
        repo, exceptId, limit, map = ::map,
    )

    /** Stores the snapshot of other active runs on the run. */
    fun setOverlaps(id: UUID, overlaps: List<dk.egernet.factory.RunOverlapDto>) = db.update(
        "UPDATE runs SET other_runs = ?, updated_at = now() WHERE id = ?", JsonbParam(AppJson.encodeToString(overlapListSer, overlaps)), id,
    )

    /** The pull requests that came in with an update round's merge. */
    fun recordUpdatePulls(id: UUID, pulls: List<dk.egernet.factory.RunUpdatePullDto>) = db.update(
        "UPDATE run_updates SET pulls = ? WHERE id = ?", JsonbParam(AppJson.encodeToString(updatePullListSer, pulls)), id,
    )

    fun createUpdate(runId: UUID, number: Int, round: Int, maxRounds: Int, trigger: String, target: String, reason: String?): UUID {
        val id = UUID.randomUUID()
        db.update(
            "INSERT INTO run_updates(id, run_id, number, round, max_rounds, trigger, target, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            id, runId, number, round, maxRounds, trigger, target, reason,
        )
        return id
    }

    /** What the merge of the target did ([dk.egernet.factory.git.BaseMerge]) and the migration problems found before it. */
    fun recordUpdateMerge(
        id: UUID, mergeStatus: String, targetSha: String, headBefore: String, incomingCount: Int, incoming: List<String>,
        conflicts: List<String>, migrations: List<String>,
    ) = db.update(
        """UPDATE run_updates SET merge_status = ?, target_sha = ?, head_before = ?, incoming_count = ?, incoming = ?, conflicts = ?,
             migrations = ? WHERE id = ?""",
        mergeStatus, targetSha, headBefore, incomingCount, jsonList(incoming.take(50)), jsonList(conflicts), jsonList(migrations), id,
    )

    /** The branch after the builder: its head and the builder's commits. */
    fun recordUpdateBuilder(id: UUID, headAfter: String, commits: List<String>) = db.update(
        "UPDATE run_updates SET head_after = ?, commits = ? WHERE id = ?", headAfter, jsonList(commits), id,
    )

    /** A `running` update becomes [status] (`resolved`, `failed` or `cancelled`); false when it was not running any more. */
    fun finishUpdate(id: UUID, status: String, error: String? = null): Boolean = db.update(
        "UPDATE run_updates SET status = ?, error = ?, ended_at = now() WHERE id = ? AND status = 'running'", status, error?.let(redact)?.take(4000), id,
    ) == 1

    fun update(id: UUID): RunUpdateRecord? =
        db.queryOne("SELECT $RUN_UPDATE_COLUMNS FROM run_updates u WHERE u.id = ?", id, map = ::mapRunUpdate)

    /** The run's update rounds, oldest first. */
    fun updates(runId: UUID): List<RunUpdateRecord> =
        db.query("SELECT $RUN_UPDATE_COLUMNS FROM run_updates u WHERE u.run_id = ? ORDER BY u.number", runId, map = ::mapRunUpdate)

    /** The newest run that continues [id], if any. */
    fun continuedBy(id: UUID): UUID? = db.queryOne(
        "SELECT id FROM runs WHERE continues_run_id = ? ORDER BY created_at DESC LIMIT 1", id,
    ) { it.uuid("id") }

    fun setSpec(id: UUID, spec: String) = db.update("UPDATE runs SET spec = ?, updated_at = now() WHERE id = ?", spec, id)
    fun setBuilderSummary(id: UUID, summary: String) =
        db.update("UPDATE runs SET builder_summary = ?, updated_at = now() WHERE id = ?", summary, id)
    fun setFailure(id: UUID, kind: String?, step: String?) =
        db.update("UPDATE runs SET failure_kind = ?, failed_step = ?, updated_at = now() WHERE id = ?", kind, step, id)

    /** A run whose push waited for its workflow files goes on; false when it does not wait for that (any more). */
    fun resumeAtPush(id: UUID): Boolean = db.update(
        """UPDATE runs SET status = 'queued', error = NULL, failure_kind = NULL, failed_step = NULL, updated_at = now()
           WHERE id = ? AND status = 'needs_human' AND failure_kind = 'workflows_unapproved'""", id,
    ) == 1

    /** For a step retry: the stages a failure skipped (reviewers, approver) are pending again. */
    fun reopenSkippedStages(runId: UUID) = db.update(
        "UPDATE stages SET status = 'pending', ended_at = NULL WHERE run_id = ? AND status = 'skipped' AND role <> 'spec-writer'", runId,
    )

    /** [statuses]: when not null, only runs in one of these statuses (`active` = [RunStatus.ACTIVE]). */
    fun list(repo: String?, activeOnly: Boolean, limit: Int = 200, statuses: Set<String>? = null): List<RunRecord> {
        val where = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        if (repo != null) { where += "r.repo = ?"; params += repo }
        if (activeOnly) where += "r.status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human')"
        if (statuses != null) {
            if (statuses.isEmpty()) return emptyList()
            where += "r.status IN (" + statuses.joinToString(",") { "?" } + ")"
            params.addAll(statuses)
        }
        val w = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        params += limit
        return db.query("$select $w ORDER BY r.created_at DESC LIMIT ?", *params.toTypedArray(), map = ::map)
    }

    fun activeRunFor(repo: String, issueNumber: Int): UUID? = db.queryOne(
        "SELECT id FROM runs WHERE repo = ? AND issue_number = ? AND kind = 'issue' AND status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human') ORDER BY created_at DESC LIMIT 1",
        repo, issueNumber,
    ) { it.uuid("id") }

    /** Active runs (including `needs_human`) of a release. */
    fun activeByRelease(releaseId: UUID): List<RunRecord> = db.query(
        "$select WHERE r.release_id = ? AND r.status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human') ORDER BY r.created_at",
        releaseId, map = ::map,
    )

    /**
     * Pull request numbers of earlier runs of the issue that ended without merging (their PRs may still be open): failed,
     * cancelled, and `ready` runs whose pull request waits on GitHub.
     */
    fun earlierUnmergedPulls(repo: String, issueNumber: Int, exceptRunId: UUID, targetRepo: String? = null): List<Int> = db.query(
        """SELECT DISTINCT pr_number FROM runs WHERE repo = ? AND issue_number = ? AND id <> ? AND pr_number IS NOT NULL
           AND status IN ('failed','cancelled','ready') AND target_repo IS NOT DISTINCT FROM CAST(? AS text) ORDER BY pr_number""",
        repo, issueNumber, exceptRunId, targetRepo,
    ) { it.getInt("pr_number") }

    /** A pull request of a release's issue run that did not merge (see [unmergedReleasePulls]). */
    data class ReleasePull(val runId: UUID, val issueNumber: Int, val targetRepo: String?, val prNumber: Int, val branch: String?)

    /**
     * Pull requests of a release's issue runs that did not end as `merged` (their pull requests may still be open);
     * closed at release cleanup (docs/ARCHITECTURE.md §6 "Releasing"). Only issue runs: the pull request of a release-linked
     * review run is someone else's and is never closed by Agern (§6 "External pull requests").
     */
    fun unmergedReleasePulls(releaseId: UUID): List<ReleasePull> = db.query(
        """SELECT id, issue_number, target_repo, pr_number, branch FROM runs
           WHERE release_id = ? AND kind = 'issue' AND pr_number IS NOT NULL AND status <> 'merged' ORDER BY created_at""",
        releaseId,
    ) { ReleasePull(it.uuid("id"), it.getInt("issue_number"), it.getString("target_repo"), it.getInt("pr_number"), it.getString("branch")) }

    fun activeRunsByIssue(repo: String): Map<Int, UUID> = db.query(
        "SELECT issue_number, id FROM runs WHERE repo = ? AND kind = 'issue' AND status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human')",
        repo,
    ) { it.getInt("issue_number") to it.uuid("id") }.toMap()

    fun countActiveByRepo(): Map<String, Int> = db.query(
        "SELECT repo, count(*) AS n FROM runs WHERE status IN ('queued','spec','building','reviewing','approving','waiting_for_checks','needs_human') GROUP BY repo",
    ) { it.getString("repo") to it.getInt("n") }.toMap()

    /**
     * Runs a restart would fail (see [failUnfinishedAfterRestart]): every active status except `needs_human` and
     * `waiting_for_checks`, which survive a restart.
     */
    fun countInProgress(): Int =
        db.queryOne("SELECT count(*) AS n FROM runs WHERE status IN ('queued','spec','building','reviewing','approving')") { it.getInt("n") } ?: 0

    /** A terminal or `needs_human` status also ends a network wait. */
    fun setStatus(id: UUID, status: String, error: String? = null, clearError: Boolean = false): Int {
        val n = db.update(
            """UPDATE runs SET status = ?, error = CASE WHEN ? THEN NULL ELSE COALESCE(?, error) END, updated_at = now(),
               ended_at = CASE WHEN ? THEN now() ELSE ended_at END WHERE id = ?""",
            status, clearError, error?.let(redact), status in RunStatus.TERMINAL, id,
        )
        if (status !in WAITABLE_STATUSES) clearWait(id)
        return n
    }

    /** The run sleeps for the network until [nextAt]; [attempts] failed since [since] (docs/ARCHITECTURE.md §6 "Transient failures"). */
    fun setWait(id: UUID, since: Instant, nextAt: Instant, attempts: Int, detail: String) = db.update(
        """UPDATE runs SET wait_reason = 'network', wait_since = ?, wait_next_at = ?, wait_attempts = ?, wait_detail = ?, updated_at = now()
           WHERE id = ?""",
        since, nextAt, attempts, redact(detail).take(500), id,
    )

    fun clearWait(id: UUID) = db.update(
        """UPDATE runs SET wait_reason = NULL, wait_since = NULL, wait_next_at = NULL, wait_attempts = 0, wait_detail = NULL
           WHERE id = ? AND wait_reason IS NOT NULL""", id,
    )

    /**
     * The runs whose pull request Agern follows on GitHub (docs/ARCHITECTURE.md §6 "Merge policy"): every `ready` run,
     * and `needs_human` runs of policy `github`; only those with a pull request.
     */
    fun followable(): List<RunRecord> = db.query(
        """$select WHERE r.pr_number IS NOT NULL
           AND (r.status = 'ready' OR (r.status = 'needs_human' AND r.merge_policy = 'github')) ORDER BY r.created_at""",
        map = ::map,
    )

    /**
     * A `ready` run whose pull request was merged on GitHub becomes `merged` (with [mergedBy]); conditional on the run
     * still being `ready`, and `ended_at` stays as it was. False when the run is no longer `ready`.
     */
    fun readyToMerged(id: UUID, mergedBy: String?): Boolean = db.update(
        """UPDATE runs SET status = 'merged', merged_on_github = true, merged_by = ?, error = NULL, updated_at = now()
           WHERE id = ? AND status = 'ready'""",
        mergedBy, id,
    ) == 1

    /** A `ready` run whose pull request was closed on GitHub becomes `cancelled` with [error]; `ended_at` stays. */
    fun readyToCancelled(id: UUID, error: String): Boolean = db.update(
        "UPDATE runs SET status = 'cancelled', error = ?, updated_at = now() WHERE id = ? AND status = 'ready'",
        redact(error), id,
    ) == 1

    /**
     * The spec's Delivery plan of run [id] ([delivery], null: none) and whether the run is a partial delivery, as the spec
     * decides it; clears who set it (docs/ARCHITECTURE.md §6 "Partial delivery").
     */
    fun setDelivery(id: UUID, partial: Boolean, delivery: dk.egernet.factory.RunDeliveryDto?) = db.update(
        "UPDATE runs SET partial = ?, partial_set_by = NULL, delivery = ?, updated_at = now() WHERE id = ?",
        partial, delivery?.let { JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunDeliveryDto.serializer(), it)) }, id,
    )

    /** The run owner [setBy] marks run [id] as a partial delivery or a complete one; the plan stays as it is. */
    fun setPartial(id: UUID, partial: Boolean, setBy: String) = db.update(
        "UPDATE runs SET partial = ?, partial_set_by = ?, updated_at = now() WHERE id = ?", partial, setBy, id,
    )

    /**
     * The runs of [repo] whose pull request may have been merged or closed on GitHub outside Agern (docs/ARCHITECTURE.md
     * §6 "Pull requests merged or closed on GitHub"): runs with a pull request (review runs included), not sync runs, in a status the outside
     * check may end (`approving` and `waiting_for_checks` are left to their merge gate).
     */
    fun eligibleForOutsideCheck(repo: String): List<RunRecord> = db.query(
        """$select WHERE r.repo = ? AND r.pr_number IS NOT NULL AND r.kind <> 'sync'
           AND r.status IN ('queued','spec','building','reviewing','needs_human','ready') ORDER BY r.created_at""",
        repo, map = ::map,
    )

    /** Records that the run's pull request was merged on GitHub, by [mergedBy] when known. */
    fun setMergedOnGitHub(id: UUID, mergedBy: String?) = db.update(
        "UPDATE runs SET merged_on_github = true, merged_by = ?, updated_at = now() WHERE id = ?", mergedBy, id,
    )

    fun setStageRound(runId: UUID, role: String, round: Int) = db.update(
        "UPDATE stages SET round = ? WHERE run_id = ? AND role = ? AND status = 'pending'", round, runId, role,
    )

    /**
     * Marks the run as changed (stage updates included) so `updatedAt` orders the versions clients see;
     * strictly increasing at millisecond resolution, the precision of the API's timestamps.
     */
    fun touch(id: UUID) = db.update(
        "UPDATE runs SET updated_at = GREATEST(now(), date_trunc('milliseconds', updated_at) + interval '1 millisecond') WHERE id = ?", id,
    )

    fun setSandboxVm(id: UUID, info: dk.egernet.factory.RunSandboxVmDto) = db.update(
        "UPDATE runs SET sandbox_vm = ?, updated_at = now() WHERE id = ?",
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunSandboxVmDto.serializer(), info)), id,
    )

    /** Records the project files the run got (docs/ARCHITECTURE.md §5 "Project files"). */
    fun setProjectFiles(id: UUID, files: dk.egernet.factory.RunProjectFilesDto) = db.update(
        "UPDATE runs SET project_files = ?, updated_at = now() WHERE id = ?",
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunProjectFilesDto.serializer(), files)), id,
    )

    /**
     * The project files the most recent run before [before] recorded for files repository [filesRepo] (a run's
     * `target_repo`, else its `repo`); null when there is none.
     */
    fun previousProjectFiles(filesRepo: String, before: UUID): dk.egernet.factory.RunProjectFilesDto? = db.queryOne(
        """SELECT project_files FROM runs WHERE COALESCE(target_repo, repo) = ? AND project_files IS NOT NULL AND id <> ?
           AND created_at <= (SELECT created_at FROM runs WHERE id = ?) ORDER BY created_at DESC LIMIT 1""",
        filesRepo, before, before,
    ) { rs -> rs.getString("project_files")?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunProjectFilesDto.serializer(), it) }.getOrNull() } }

    fun setSandbox(id: UUID, info: dk.egernet.factory.RunSandboxDto) = db.update(
        "UPDATE runs SET sandbox = ?, updated_at = now() WHERE id = ?",
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunSandboxDto.serializer(), info)), id,
    )

    /** Records the checks last evaluated before a merge (the waiting times live in their own columns). */
    fun setChecks(id: UUID, checks: dk.egernet.factory.RunChecksDto) = db.update(
        "UPDATE runs SET checks = ?, updated_at = now() WHERE id = ?",
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunChecksDto.serializer(), checks.copy(waitingSince = null, deadline = null, watchUntil = null))), id,
    )

    /**
     * When Agern first saw [sha] as the head of the run's pull request: recorded as [now] the first time (a new head
     * starts again), so the settle period survives restarts. [force] records [now] even for the same head (a push).
     */
    fun headSeenAt(id: UUID, sha: String, now: Instant, force: Boolean = false): Instant {
        db.update(
            """UPDATE runs SET checks_head_sha = ?, checks_head_seen_at = ? WHERE id = ?
               AND (? OR checks_head_sha IS DISTINCT FROM ? OR checks_head_seen_at IS NULL)""",
            sha, now, id, force, sha,
        )
        return db.queryOne("SELECT checks_head_seen_at FROM runs WHERE id = ?", id) { it.instantOrNull("checks_head_seen_at") } ?: now
    }

    /**
     * A review round looks at [target] now: what it approves is bound to that commit and base branch, and any earlier
     * approval ends (docs/ARCHITECTURE.md §6 "What an approval covers").
     */
    fun setGateTarget(id: UUID, target: dk.egernet.factory.RunMergeTargetDto) = db.update(
        """UPDATE runs SET gate_sha = ?, gate_base = ?, gate_reviewed = FALSE, merge_target = ?, approved_sha = NULL, approved_base = NULL, approved_protected = FALSE
           WHERE id = ?""",
        target.headSha, target.base, mergeTargetParam(target), id,
    )

    /** The review round of [setGateTarget] is done: its target is shown as reviewed, unless people see a newer one by now. */
    fun setGateReviewed(id: UUID) = db.update(
        """UPDATE runs SET gate_reviewed = TRUE, merge_target = CASE
             WHEN merge_target->>'headSha' = gate_sha AND merge_target->>'base' = gate_base THEN jsonb_set(merge_target, '{reviewed}', 'true')
             ELSE merge_target END
           WHERE id = ? AND gate_sha IS NOT NULL""",
        id,
    )

    /** The target people see from now on; the approval and what was reviewed stay as they are. */
    fun setMergeTarget(id: UUID, target: dk.egernet.factory.RunMergeTargetDto) =
        db.update("UPDATE runs SET merge_target = ? WHERE id = ?", mergeTargetParam(target), id)

    private fun mergeTargetParam(t: dk.egernet.factory.RunMergeTargetDto) =
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunMergeTargetDto.serializer(), t))

    /** Binds the run's approval to commit [sha] into [base]; [protectedSeen]: it covers the commit's protected files too. */
    fun setApproval(id: UUID, sha: String, base: String, protectedSeen: Boolean = false) =
        db.update("UPDATE runs SET approved_sha = ?, approved_base = ?, approved_protected = ? WHERE id = ?", sha, base, protectedSeen, id)

    /** The run's approval no longer holds. */
    fun clearApproval(id: UUID) =
        db.update("UPDATE runs SET approved_sha = NULL, approved_base = NULL, approved_protected = FALSE WHERE id = ?", id)

    /** Who approved the merge (null: the approver agent); kept for the merge comment after a wait or a restart. */
    fun setMergeApprovedBy(id: UUID, username: String?) =
        db.update("UPDATE runs SET merge_approved_by = ? WHERE id = ?", username, id)

    /**
     * The run starts waiting for its checks: status `waiting_for_checks` (error cleared), since [since] until [deadline].
     * False when the run is not `approving` (or already waiting) any more, e.g. cancelled meanwhile.
     */
    fun startWaitingForChecks(id: UUID, since: Instant, deadline: Instant): Boolean = db.update(
        """UPDATE runs SET status = 'waiting_for_checks', error = NULL, checks_waiting_since = ?, checks_deadline = ?, updated_at = now()
           WHERE id = ? AND status IN ('approving','waiting_for_checks')""",
        since, deadline, id,
    ) == 1

    /** The waiting times are cleared once the run stops waiting. */
    fun clearChecksWait(id: UUID) =
        db.update("UPDATE runs SET checks_waiting_since = NULL, checks_deadline = NULL WHERE id = ?", id)

    /** Appends [rerun] to the run's automatic re-runs of failed checks, keeping the newest [MAX_CHECK_RERUNS]. */
    fun addCheckRerun(id: UUID, rerun: dk.egernet.factory.RunCheckRerunDto) {
        val list = (get(id)?.checkReruns.orEmpty() + rerun).takeLast(MAX_CHECK_RERUNS)
        db.update("UPDATE runs SET check_reruns = ?, updated_at = now() WHERE id = ?", JsonbParam(AppJson.encodeToString(checkRerunListSer, list)), id)
    }

    /** Agern watches head [sha] of the run until [until] (docs/ARCHITECTURE.md §6 "Watching after a failure"). */
    fun startChecksWatch(id: UUID, sha: String, until: Instant) =
        db.update("UPDATE runs SET checks_watch_sha = ?, checks_watch_until = ? WHERE id = ?", sha, until, id)

    /** Agern no longer watches the run's checks (and no longer pins its merge to a head). True when one was cleared. */
    fun clearChecksWatch(id: UUID): Boolean =
        db.update("UPDATE runs SET checks_watch_sha = NULL, checks_watch_until = NULL WHERE id = ? AND checks_watch_sha IS NOT NULL", id) == 1

    /** `needs_human` runs whose failed checks are watched (deadline not checked: the watcher clears passed ones). */
    fun watchedForChecks(): List<RunRecord> = db.query(
        "$select WHERE r.status = 'needs_human' AND r.failure_kind = 'checks' AND r.checks_watch_sha IS NOT NULL ORDER BY r.created_at",
        map = ::map,
    )

    /** Runs in `waiting_for_checks` (resumed after a restart). */
    fun waitingForChecks(): List<RunRecord> = db.query("$select WHERE r.status = 'waiting_for_checks' ORDER BY r.created_at", map = ::map)

    fun setRound(id: UUID, round: Int) = db.update("UPDATE runs SET round = ?, updated_at = now() WHERE id = ?", round, id)
    fun setContextRepos(id: UUID, repos: List<String>) =
        db.update("UPDATE runs SET context_repos = ?, updated_at = now() WHERE id = ?", joinRepos(repos), id)
    fun setBranch(id: UUID, branch: String) = db.update("UPDATE runs SET branch = ?, updated_at = now() WHERE id = ?", branch, id)
    fun setPr(id: UUID, number: Int, url: String) =
        db.update("UPDATE runs SET pr_number = ?, pr_url = ?, updated_at = now() WHERE id = ?", number, url, id)
    /** The run's before/after screenshots comment on its pull request (docs/ARCHITECTURE.md §6 "Screenshots"). */
    fun setScreenshotsCommentId(id: UUID, commentId: Long?) =
        db.update("UPDATE runs SET screenshots_comment_id = ? WHERE id = ?", commentId, id)

    /**
     * Binds [sessionId] as the run's advisor unless it already has one (concurrent first messages); records
     * [headSha] as the reviewed commit when none is recorded yet. Returns the run's advisor session id afterwards.
     */
    fun bindAdvisor(id: UUID, sessionId: UUID, headSha: String?): UUID? {
        db.update(
            """UPDATE runs SET advisor_session_id = ?, reviewed_sha = COALESCE(reviewed_sha, ?), updated_at = now()
               WHERE id = ? AND advisor_session_id IS NULL""",
            sessionId, headSha, id,
        )
        return get(id)?.advisorSessionId
    }

    fun setReviewState(id: UUID, state: String) =
        db.update("UPDATE runs SET review_state = ?, updated_at = now() WHERE id = ?", state, id)

    /** Moves the review state from [from] to [to]; false when it was not [from] (another caller won). */
    fun casReviewState(id: UUID, from: String, to: String): Boolean =
        db.update("UPDATE runs SET review_state = ?, updated_at = now() WHERE id = ? AND review_state = ?", to, id, from) == 1

    fun setReviewedSha(id: UUID, sha: String) =
        db.update("UPDATE runs SET reviewed_sha = ?, updated_at = now() WHERE id = ?", sha, id)

    /** A follow-up round starts: the run's round becomes [round], and the first one is remembered. */
    fun startFollowUp(id: UUID, round: Int) = db.update(
        "UPDATE runs SET round = ?, follow_up_from = COALESCE(follow_up_from, ?), updated_at = now() WHERE id = ?", round, round, id,
    )

    fun setError(id: UUID, error: String) = db.update("UPDATE runs SET error = ?, updated_at = now() WHERE id = ?", redact(error), id)

    /**
     * Records what run [id] was started with (docs/ARCHITECTURE.md §6 "Flow definitions"); [flowId] and [version] are both
     * null for `standard`. Written once: false when the run already has a snapshot, which then stays as it is.
     */
    fun setFlow(id: UUID, flowId: UUID?, version: Int?, snapshot: FlowSnapshot): Boolean = db.update(
        "UPDATE runs SET flow_id = ?, flow_version = ?, flow_snapshot = ?, updated_at = now() WHERE id = ? AND flow_snapshot IS NULL",
        flowId, version, JsonbParam(AppJson.encodeToString(FlowSnapshot.serializer(), snapshot)), id,
    ) == 1

    /** Not part of [RunRecord]: it holds the instructions of every role. */
    fun flowSnapshot(id: UUID): FlowSnapshot? =
        db.queryOne("SELECT flow_snapshot FROM runs WHERE id = ? AND flow_snapshot IS NOT NULL", id) {
            AppJson.decodeFromString(FlowSnapshot.serializer(), it.getString("flow_snapshot"))
        }

    fun createStage(runId: UUID, role: String, round: Int, model: String, stepId: String? = null): StageRecord {
        val id = UUID.randomUUID()
        db.update(
            "INSERT INTO stages(id, run_id, role, round, model, status, step_id) VALUES (?, ?, ?, ?, ?, 'pending', ?)", id, runId, role, round, model, stepId,
        )
        return stage(id)!!
    }

    fun stage(id: UUID) = db.queryOne("SELECT *, findings::text AS findings_text, details::text AS details_text FROM stages WHERE id = ?", id, map = ::mapStage)
    fun stages(runId: UUID) = db.query(
        """SELECT *, findings::text AS findings_text, details::text AS details_text FROM stages WHERE run_id = ?
           ORDER BY round, CASE role WHEN 'spec-writer' THEN 0 WHEN 'builder' THEN 1 WHEN 'security' THEN 2 WHEN 'ux' THEN 3
             WHEN 'ui-design' THEN 4 WHEN 'code' THEN 5 ELSE 6 END, ordinal""", runId, map = ::mapStage,
    )

    fun startStage(id: UUID, sessionId: UUID, model: String) = db.update(
        "UPDATE stages SET status = 'running', session_id = ?, model = ?, started_at = now() WHERE id = ?", sessionId, model, id,
    )

    fun finishStage(
        id: UUID, status: String, verdict: String?, summary: String?, findings: List<FindingDto>,
        details: dk.egernet.factory.StageDetailsDto? = null,
    ) = db.update(
        "UPDATE stages SET status = ?, verdict = ?, summary = ?, findings = ?, details = ?, ended_at = now() WHERE id = ?",
        status, verdict, summary, JsonbParam(AppJson.encodeToString(findingsSer, findings)),
        details?.let { JsonbParam(AppJson.encodeToString(dk.egernet.factory.StageDetailsDto.serializer(), it)) }, id,
    )

    /** Stores (or with null clears) run [id]'s escalation (docs/ARCHITECTURE.md §6 "Escalation blockers"). */
    fun setEscalation(id: UUID, escalation: dk.egernet.factory.RunEscalationDto?) = db.update(
        "UPDATE runs SET escalation = ?, updated_at = now() WHERE id = ?",
        escalation?.let { JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunEscalationDto.serializer(), it)) }, id,
    )

    /**
     * Changes run [id]'s escalation with [transform] under a row lock, so that a check's result and the owner's resolve
     * never overwrite each other. [transform] sees the stored escalation (null without one) and returns the new one, or
     * null to leave it unchanged. Returns the escalation as stored afterwards.
     */
    fun <T> updateEscalation(
        id: UUID, transform: (dk.egernet.factory.RunEscalationDto?) -> Pair<dk.egernet.factory.RunEscalationDto?, T>,
    ): T = db.tx { c ->
        val current = c.prepare("SELECT escalation::text AS e FROM runs WHERE id = ? FOR UPDATE", arrayOf<Any?>(id)).use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString("e")?.let { decodeEscalation(it) } else null }
        }
        val (next, result) = transform(current)
        if (next != null) {
            c.prepare(
                "UPDATE runs SET escalation = ?, updated_at = now() WHERE id = ?",
                arrayOf<Any?>(JsonbParam(AppJson.encodeToString(dk.egernet.factory.RunEscalationDto.serializer(), next)), id),
            ).use { it.executeUpdate() }
        }
        result
    }

    /** Records a warning on a stage (docs/ARCHITECTURE.md §6 "Screenshots"); it never changes the stage's status. */
    fun setStageWarning(id: UUID, warning: String?) = db.update("UPDATE stages SET warning = ? WHERE id = ?", warning, id)

    /** Pending → skipped, running → failed. Used when a run ends abnormally. */
    fun closeOpenStages(runId: UUID) {
        db.update("UPDATE stages SET status = 'skipped', ended_at = now() WHERE run_id = ? AND status = 'pending'", runId)
        db.update("UPDATE stages SET status = 'failed', ended_at = now() WHERE run_id = ? AND status = 'running'", runId)
    }

    /** Stage screenshots are read with one query per run, never one per stage. */
    fun toDto(r: RunRecord): RunDto {
        val shots = screenshots.forRun(r.id).groupBy({ it.stageId }, { it.toDto() })
        val imgs = images.forRun(r.id).groupBy({ it.sessionId }, { it.toDto() })
        val stageRows = stages(r.id)
        return RunDto(
            id = r.id.toString(), repo = r.repo, issueNumber = r.issueNumber, issueTitle = r.issueTitle, issueKind = r.issueKind,
            status = r.status, round = r.round, maxRounds = r.maxRounds, branch = r.branch, prNumber = r.prNumber, prUrl = r.prUrl,
            owner = OwnerDto(r.ownerUsername, r.ownerDisplayName), startedBySessionId = r.startedBySessionId?.toString(),
            error = r.error, createdAt = r.createdAt.iso(), updatedAt = r.updatedAt.iso(), endedAt = r.endedAt?.iso(),
            stages = stageRows.map { it.toDto(shots[it.id].orEmpty(), it.sessionId?.let { s -> imgs[s] }.orEmpty()) },
            sandbox = r.sandboxJson?.let { runCatching { AppJson.decodeFromString(dk.egernet.factory.RunSandboxDto.serializer(), it) }.getOrNull() },
            sandboxVm = r.sandboxVm,
            releaseId = r.releaseId?.toString(), baseBranch = r.baseBranch,
            conversation = dk.egernet.factory.RunConversationDto(r.advisorSessionId?.toString(), r.reviewState, r.followUpFrom),
            continuesRunId = r.continuesRunId?.toString(), continuedByRunId = continuedBy(r.id)?.toString(),
            failureKind = r.failureKind, failedStep = r.failedStep,
            targetRepo = r.targetRepo, targetDirectory = r.targetDir,
            mergePolicy = r.mergePolicy, mergedOnGitHub = r.mergedOnGitHub, mergedBy = r.mergedBy,
            checks = r.checks?.let { c ->
                // The watch belongs to the head it was started for: checks recorded for another head are not watched.
                val watch = r.checksWatchUntil?.takeIf { r.checksWatched(clock.instant()) && c.sha == r.checksWatchSha }?.iso()
                if (r.status == RunStatus.WAITING_FOR_CHECKS) c.copy(waitingSince = r.checksWaitingSince?.iso(), deadline = r.checksDeadline?.iso(), watchUntil = null)
                else c.copy(waitingSince = null, deadline = null, watchUntil = watch)
            },
            waiting = r.wait?.takeIf { r.status in WAITABLE_STATUSES }?.toDto(),
            warnings = stageRows.filter { it.warning != null }.groupBy { it.round }.toSortedMap()
                .map { (round, list) -> dk.egernet.factory.RunWarningDto(round, list.map { it.role }, list.first().warning!!) },
            kind = r.kind, syncPushedSha = r.syncPushedSha,
            updateRounds = r.updateRounds, maxUpdateRounds = r.maxUpdateRounds, updateAvailable = r.updateAvailable,
            updates = updates(r.id).map { it.toDto() },
            updateOnDemand = r.updateOnDemand, overlaps = r.overlaps,
            partial = r.partial, partialSetBy = r.partialSetBy, delivery = r.delivery,
            projectFiles = r.projectFiles, escalation = r.escalation, checkReruns = r.checkReruns,
            review = r.review?.toDto(), mergeTarget = r.mergeTarget,
            workflowReview = if (r.status != RunStatus.NEEDS_HUMAN) null else workflowReviews.get(r.id)?.takeIf { it.approvedBy == null }?.let { w ->
                dk.egernet.factory.RunWorkflowReviewDto(w.key, w.base, w.headSha, w.files.map { dk.egernet.factory.RunWorkflowFileDto(it.path, it.change) }, w.diff != null)
            },
        )
    }

    /**
     * v1: runs cannot survive a restart. needs_human runs have no process and stay as they are; runs waiting for checks
     * are resumed ([dk.egernet.factory.pipeline.Orchestrator.resumeChecksWaits]).
     */
    fun failUnfinishedAfterRestart(): List<UUID> {
        val ids = db.query("SELECT id, kind FROM runs WHERE status IN ('queued','spec','building','reviewing','approving')") {
            it.uuid("id") to it.getString("kind")
        }
        for ((id, kind) in ids) {
            closeOpenStages(id)
            // setStatus ends a network wait too: a waiting run is interrupted by a restart like any other.
            setStatus(
                id, RunStatus.FAILED,
                if (kind == dk.egernet.factory.RunKind.SYNC) SYNC_RESTART_ERROR
                else if (kind == dk.egernet.factory.RunKind.REVIEW) REVIEW_RESTART_ERROR
                else "Server restarted while the run was in progress; retry it to continue or start over.",
            )
            setFailure(id, dk.egernet.factory.FailureKind.RESTART, null)
        }
        // An update round is not resumed after a restart: its run failed above, and its row ends with it.
        db.update(
            "UPDATE run_updates SET status = 'failed', error = 'Interrupted by a server restart', ended_at = now() WHERE status = 'running'",
        )
        return ids.map { it.first }
    }

    /**
     * After a restart, for runs that survived it (`needs_human`): an interrupted follow-up review must be started again
     * (`running` → `required`), and no stage of theirs is left open. Returns the runs whose review was interrupted.
     */
    fun recoverConversationsAfterRestart(): List<UUID> {
        val ids = db.query("SELECT id FROM runs WHERE review_state = 'running'") { it.uuid("id") }
        db.update("UPDATE runs SET review_state = 'required', updated_at = now() WHERE review_state = 'running'")
        db.query("SELECT id FROM runs WHERE status = 'needs_human'") { it.uuid("id") }.forEach { closeOpenStages(it) }
        // Allowed, but the server stopped before the run went on: its owner is asked again.
        db.update(
            """UPDATE run_workflow_reviews SET approved_by = NULL, approved_at = NULL
               WHERE run_id IN (SELECT id FROM runs WHERE status = 'needs_human' AND failure_kind = 'workflows_unapproved')""",
        )
        stopRunningChecks("The server restarted")
        return ids
    }

    /**
     * Every blocker check still `running` (on any run) ends `stopped` with [message]: after a restart no check job exists.
     * Returns the runs changed.
     */
    fun stopRunningChecks(message: String): List<UUID> {
        val ids = db.query("SELECT id FROM runs WHERE escalation IS NOT NULL AND escalation::text LIKE '%\"running\"%'") { it.uuid("id") }
        val now = Instant.now().iso()
        return ids.filter { id ->
            updateEscalation(id) { e ->
                if (e == null || e.blockers.none { it.check?.state == dk.egernet.factory.BlockerCheckState.RUNNING }) null to false
                else e.copy(blockers = e.blockers.map { b ->
                    val c = b.check
                    if (c?.state == dk.egernet.factory.BlockerCheckState.RUNNING) {
                        b.copy(check = c.copy(state = dk.egernet.factory.BlockerCheckState.STOPPED, endedAt = now, message = message))
                    } else b
                }) to true
            }
        }
    }
}

// ---------------------------------------------------------------- settings

class SettingsStore(private val db: Db) {
    @Volatile private var cached: SettingsDto? = null

    fun get(): SettingsDto = cached ?: (
        db.queryOne("SELECT value::text AS v FROM settings WHERE id = 1") { AppJson.decodeFromString(SettingsDto.serializer(), it.getString("v")) }
            ?: SettingsDto()
        ).also { cached = it }

    fun put(s: SettingsDto): SettingsDto {
        db.update(
            "INSERT INTO settings(id, value) VALUES (1, ?) ON CONFLICT (id) DO UPDATE SET value = EXCLUDED.value",
            JsonbParam(AppJson.encodeToString(SettingsDto.serializer(), s)),
        )
        cached = s
        return s
    }
}

// ---------------------------------------------------------------- software requests

class SoftwareRequestStore(private val db: Db) {
    private fun map(rs: ResultSet) = SoftwareRequestDto(
        rs.uuid("id").toString(), rs.getString("name"), rs.getString("reason"), rs.getString("repo"), rs.getString("requested_by"),
        rs.uuidOrNull("session_id")?.toString(), rs.getString("status"), rs.getString("note"),
        rs.instant("created_at").iso(), rs.instantOrNull("resolved_at")?.iso(),
    )

    fun create(name: String, reason: String, repo: String, requestedBy: String, sessionId: UUID?): SoftwareRequestDto {
        val id = UUID.randomUUID()
        db.update(
            "INSERT INTO software_requests(id, name, reason, repo, requested_by, session_id) VALUES (?, ?, ?, ?, ?, ?)",
            id, name, reason, repo, requestedBy, sessionId,
        )
        return get(id)!!
    }

    fun get(id: UUID) = db.queryOne("SELECT * FROM software_requests WHERE id = ?", id, map = ::map)
    fun all() = db.query("SELECT * FROM software_requests ORDER BY created_at DESC", map = ::map)

    fun resolve(id: UUID, status: String, note: String?): SoftwareRequestDto? {
        db.update(
            "UPDATE software_requests SET status = ?, note = ?, resolved_at = CASE WHEN ? = 'pending' THEN NULL ELSE now() END WHERE id = ?",
            status, note, status, id,
        )
        return get(id)
    }
}
