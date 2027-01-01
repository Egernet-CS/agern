package dk.egernet.factory.auth

import dk.egernet.factory.api.AddressRange
import java.net.InetAddress
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Limits guessing at the login (docs/ARCHITECTURE.md §4 "Too many attempts").
 *
 * - A try is counted before the password is checked ([begin]), so tries made at the same time cannot outnumber a limit.
 * - An unknown browser counts against three keys: the account from this client ([userMaxFailures]), the client
 *   ([addrMaxFailures]) and the account from anywhere ([accountMaxFailures], more than one client can reach within
 *   [window]). So one client locks out itself, never another.
 * - A browser that signed in to this account before ([knownDevice], [DeviceCookies]) counts only against its own key: guesses
 *   from elsewhere, however many, never keep an account's owner out of it.
 * - A lock doubles with each repetition (from [firstLock]) up to [maxLock]. While it lasts no password is checked.
 * - Each failure also earns a small, growing response delay ([stepDelay] per recent failure, capped).
 *
 * State is in memory: a restart forgets it.
 */
class LoginThrottle(
    val userMaxFailures: Int = 5,
    val addrMaxFailures: Int = 20,
    val accountMaxFailures: Int = 50,
    val window: Duration = Duration.ofMinutes(15),
    val firstLock: Duration = Duration.ofMinutes(1),
    val maxLock: Duration = Duration.ofMinutes(15),
    val stepDelay: Duration = Duration.ofMillis(250),
    val maxDelay: Duration = Duration.ofSeconds(2),
    private val clock: () -> Instant = Instant::now,
) {
    private class Counter(var windowStart: Instant) {
        var failures = 0
        /** Tries whose password is being checked now. */
        var pending = 0
        var lockedUntil: Instant? = null
        var locks = 0
    }

    /** A lock that was just imposed (for the audit log). */
    data class Lock(val key: String, val until: Instant)

    /** Either a try that may go on, or the moment to come back ([refusedUntil]). */
    inner class Attempt internal constructor(
        private val keys: List<Pair<String, Int>>, private val lock: Duration, val refusedUntil: Instant?,
    ) : AutoCloseable {
        private var open = refusedUntil == null

        /** The secret was wrong; returns the locks this caused. */
        fun failed(): List<Lock> = synchronized(counters) {
            if (!finish()) return emptyList()
            val now = clock()
            keys.mapNotNull { (key, max) ->
                val c = counters.getOrPut(key) { Counter(now) }
                c.failures++
                if (c.failures < max) return@mapNotNull null
                val d = lock.multipliedBy(1L shl c.locks.coerceAtMost(20)).coerceAtMost(maxLock)
                c.lockedUntil = now.plus(d)
                c.locks++
                c.failures = 0
                c.windowStart = now
                Lock(key, now.plus(d))
            }
        }

        /** The secret was right: forgets this browser's failures for this account, not those of the client or of others. */
        fun succeeded(): Unit = synchronized(counters) {
            if (finish()) counters.remove(keys.first().first)
        }

        /** Delay before answering a failed try: grows with the recent failures. */
        fun delay(): Duration = synchronized(counters) {
            stepDelay.multipliedBy((counters[keys.first().first]?.failures ?: 0).toLong().coerceAtLeast(1)).coerceAtMost(maxDelay)
        }

        /** A try that ended in neither (an error) counts as nothing. */
        override fun close() { synchronized(counters) { finish() } }

        private fun finish(): Boolean {
            if (!open) return false
            open = false
            for ((key, _) in keys) counters[key]?.let { it.pending = (it.pending - 1).coerceAtLeast(0) }
            return true
        }
    }

    private val counters = HashMap<String, Counter>()

    /** Starts a password check for [username] from address [client], or refuses it. */
    fun begin(username: String, client: String, knownDevice: String? = null): Attempt {
        val user = username.trim().lowercase().take(128)
        if (knownDevice != null) return begin(listOf("device:$user:$knownDevice" to userMaxFailures))
        val from = clientKey(client)
        return begin(listOf("user:$user@$from" to userMaxFailures, "addr:$from" to addrMaxFailures, "user:$user" to accountMaxFailures))
    }

    /** Starts checking a second factor for [bucket] (a known browser or a web session), or refuses it; locks for [maxLock] at once. */
    fun beginSecondFactor(bucket: String): Attempt = begin(listOf("second:$bucket" to userMaxFailures), maxLock)

    /** Ends the locks of every bucket that starts with [prefix]. */
    fun forgetSecondFactors(prefix: String): Unit = synchronized(counters) { counters.keys.removeIf { it.startsWith("second:$prefix") } }

    private fun begin(keys: List<Pair<String, Int>>, lock: Duration = firstLock): Attempt = synchronized(counters) {
        val now = clock()
        if (counters.size > 100_000) counters.keys.toList().forEach { fresh(it, now) }
        val until = keys.mapNotNull { (key, max) ->
            val c = fresh(key, now) ?: return@mapNotNull null
            // Enough tries are being checked to reach the limit: this one waits for their outcome.
            c.lockedUntil ?: now.plusSeconds(5).takeIf { c.failures + c.pending >= max }
        }.maxOrNull()
        if (until == null) for ((key, _) in keys) counters.getOrPut(key) { Counter(now) }.pending++
        Attempt(keys, lock, until)
    }

    /** Forgets stale failures; returns the counter only if it still matters. */
    private fun fresh(key: String, now: Instant): Counter? {
        val c = counters[key] ?: return null
        val lock = c.lockedUntil
        if (lock != null && !now.isBefore(lock)) c.lockedUntil = null
        if (c.lockedUntil == null && Duration.between(c.windowStart, now) > window) {
            c.failures = 0
            c.windowStart = now
            // The escalation is forgotten once a whole window has passed since the last lock ended.
            if (lock == null || Duration.between(lock, now) > window) c.locks = 0
        }
        if (c.failures == 0 && c.locks == 0 && c.pending == 0 && c.lockedUntil == null) {
            counters.remove(key)
            return null
        }
        return c
    }

    companion object {
        /** The client behind [address]: itself, or its /64 network for IPv6, where one client has that many addresses. */
        fun clientKey(address: String): String {
            val b = AddressRange.literal(address)?.takeIf { it.size == 16 } ?: return address.take(128)
            return InetAddress.getByAddress(b.copyOf(8) + ByteArray(8)).hostAddress + "/64"
        }
    }
}

/**
 * Cookies that say "this browser completed a login to this account before" (docs/ARCHITECTURE.md §4 "Too many attempts").
 * One gives no access at all, only its own counter of failed tries. Signed with a key derived from the master key.
 */
class DeviceCookies(masterKey: ByteArray, private val clock: () -> Instant = Instant::now) {
    private val key = mac(masterKey, "agern device cookie v1".toByteArray())

    private fun mac(k: ByteArray, data: ByteArray): ByteArray =
        javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(k, "HmacSHA256")) }.doFinal(data)

    private fun sign(body: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mac(key, body.toByteArray()))

    fun issue(user: UUID): String {
        val body = "$user.${dk.egernet.factory.security.Tokens.random(12)}.${clock().plus(LIFETIME).epochSecond}"
        return "$body.${sign(body)}"
    }

    /** The browser's id when [cookie] was issued for [user] and is not too old; null otherwise. */
    fun deviceOf(cookie: String?, user: UUID?): String? {
        val parts = cookie?.take(300)?.split('.')?.takeIf { it.size == 4 } ?: return null
        val body = parts.take(3).joinToString(".")
        if (!dk.egernet.factory.security.Tokens.constantTimeEquals(sign(body), parts[3])) return null
        if (user == null || parts[0] != user.toString() || (parts[2].toLongOrNull() ?: 0) < clock().epochSecond) return null
        return parts[1]
    }

    companion object { val LIFETIME: Duration = Duration.ofDays(180) }
}
