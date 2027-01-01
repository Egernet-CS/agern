package dk.egernet.factory.auth

import dk.egernet.factory.Config
import dk.egernet.factory.db.McpTokenStore
import dk.egernet.factory.db.UserStore
import dk.egernet.factory.db.WebSessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID

/**
 * Regular checks of who may still use Agern (docs/ARCHITECTURE.md §4 "Removed users"): ends sessions that ran out, and asks
 * the login provider about everyone with a session or an MCP token. [ended] stops what runs in a removed user's name.
 */
class Accounts(
    private val cfg: Config,
    private val auth: AuthService,
    private val users: UserStore,
    private val sessions: WebSessions,
    private val sessionStore: WebSessionStore,
    private val devices: KnownDevices,
    private val tokens: McpTokenStore,
    private val audit: AuditLog,
    private val clock: Clock,
    private val ended: (UUID) -> Unit,
) {
    private val log = LoggerFactory.getLogger(Accounts::class.java)
    /** Who the last look did not find: one miss may be a hiccup of the directory. */
    private var missedOnce = emptySet<UUID>()

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            var round = 0
            while (true) {
                delay(60_000)
                runCatching { endExpiredSessions() }.onFailure { log.warn("Ending expired sessions failed: {}", it.message) }
                if (++round % CHECK_EVERY_MINUTES == 0) runCatching { checkRemoved() }.onFailure { log.warn("Looking up accounts failed: {}", it.message) }
            }
        }
    }

    fun endExpiredSessions() {
        for (s in sessions.endExpired()) {
            audit.record(s.userId, users.byId(s.userId)?.username, "session_expired", null, s.remote, s.id)
        }
        for (d in devices.removeExpired()) {
            audit.record(d.userId, users.byId(d.userId)?.username, "device_removed", "expired: ${d.userAgent?.take(200)}", d.remote)
        }
    }

    /** Marks accounts the login provider twice in a row said it does not have; a later login opens them again. */
    fun checkRemoved() {
        val inUse = sessionStore.userIds() + tokens.listAll().map { it.userId }
        val missed = mutableSetOf<UUID>()
        for (u in inUse.mapNotNull { users.byId(it) }.filter { it.active }) {
            if (auth.exists(u.username) != false) continue
            missed += u.id
            if (u.id !in missedOnce || !users.setMissing(u.id, clock.instant())) continue
            log.warn("The login provider no longer knows {}: signed out, MCP tokens refused", u.username)
            audit.record(u.id, u.username, "user_missing", "no longer known to the login provider")
            ended(u.id)
        }
        missedOnce = missed
    }

    private companion object { const val CHECK_EVERY_MINUTES = 10 }
}
