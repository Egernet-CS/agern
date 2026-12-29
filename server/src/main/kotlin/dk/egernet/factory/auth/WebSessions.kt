package dk.egernet.factory.auth

import dk.egernet.factory.Config
import dk.egernet.factory.db.WebSession
import dk.egernet.factory.db.WebSessionStore
import dk.egernet.factory.security.Tokens
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The web sessions (docs/ARCHITECTURE.md §4 "Sessions") and the sockets opened in them. Every way a session ends goes
 * through here, so its sockets always end with it.
 */
class WebSessions(private val cfg: Config, private val store: WebSessionStore, private val clock: Clock) {
    private val sockets = ConcurrentHashMap<UUID, MutableSet<() -> Unit>>()

    private fun idleSince(now: Instant) = now.minus(Duration.ofMinutes(cfg.sessionIdleMinutes))

    /** A new session at [stage]; returns the cookie value, which is not kept. */
    fun create(userId: UUID, stage: String, remote: String?, userAgent: String?, secondFactor: Boolean = false): Pair<String, WebSession> {
        val now = clock.instant()
        val value = COOKIE_PREFIX + Tokens.random(32)
        val ends = if (stage == FULL) now.plus(Duration.ofHours(cfg.sessionMaxHours)) else now.plus(PENDING)
        val s = WebSession(UUID.randomUUID(), userId, stage, now, now, ends, remote, userAgent?.take(300), now.takeIf { secondFactor })
        store.create(value, s)
        return value to s
    }

    fun find(cookieValue: String): WebSession? = clock.instant().let { store.find(cookieValue, it, idleSince(it)) }

    /** Counts as use, written at most once a minute. */
    fun touch(s: WebSession, remote: String?) {
        val now = clock.instant()
        if (Duration.between(s.lastUsedAt, now) >= Duration.ofMinutes(1)) store.touch(s.id, now, remote)
    }

    fun list(userId: UUID): List<WebSession> = clock.instant().let { store.listFull(userId, it, idleSince(it)) }

    fun secondFactorProved(id: UUID): Instant = clock.instant().also { store.setSecondFactor(id, it) }

    /** Until when [s] needs no further second factor; null when it does now. */
    fun secondFactorUntil(s: WebSession): Instant? = s.secondFactorAt?.plus(FRESH)?.takeIf { it.isAfter(clock.instant()) }

    fun end(id: UUID): Boolean = store.delete(id).also { closeSockets(id) }

    fun endAll(userId: UUID, keep: UUID? = null): Int = store.deleteAllFor(userId, keep).onEach { closeSockets(it.id) }.size

    /** Ends what ran out; returns the full sessions among them. */
    fun endExpired(): List<WebSession> {
        val now = clock.instant()
        val ended = store.deleteExpired(now, idleSince(now)).onEach { closeSockets(it.id) }
        return ended.filter { it.stage == FULL }
    }

    /**
     * Calls [close] when session [id] ends, at once if it already has. Close the answer when the socket is gone.
     */
    fun onEnd(id: UUID, close: () -> Unit): AutoCloseable {
        sockets.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it += close } }
        // Ended between the check of the cookie and here: nobody else will call it.
        if (store.get(id) == null) closeSockets(id)
        return AutoCloseable { sockets.computeIfPresent(id) { _, set -> set.apply { remove(close) }.takeIf { it.isNotEmpty() } } }
    }

    private fun closeSockets(id: UUID) {
        sockets.remove(id)?.forEach { runCatching(it) }
    }

    companion object {
        const val FULL = "full"
        /** Makes a cookie value recognisable wherever it turns up ([dk.egernet.factory.security.Redactor]). */
        const val COOKIE_PREFIX = "agern_ses_"
        /** How long the second step of a login may take. */
        val PENDING: Duration = Duration.ofMinutes(10)
        /** How long a second factor counts as fresh in the session that proved it. */
        val FRESH: Duration = Duration.ofMinutes(10)
    }
}
