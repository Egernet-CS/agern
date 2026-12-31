package dk.egernet.factory.auth

import dk.egernet.factory.badRequest
import dk.egernet.factory.db.KnownDevice
import dk.egernet.factory.db.KnownDeviceStore
import dk.egernet.factory.db.WebSession
import dk.egernet.factory.security.Tokens
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * The computers Agern knows (docs/ARCHITECTURE.md §4 "Known computers"). A browser keeps a private key it cannot hand out;
 * its public half is stored here together with a second factor, and every request is signed with it. So a copied session
 * cookie can neither read nor act.
 */
class KnownDevices(private val store: KnownDeviceStore, private val clock: Clock) {
    /** A proof from before this start is refused: [seen] did not survive it. */
    private val started = clock.instant().toEpochMilli()
    /** The nonces of accepted proofs, oldest first, for as long as their proofs could be accepted again: of reads and of changes. */
    private val seenReads = LinkedHashMap<String, Instant>()
    private val seen = LinkedHashMap<String, Instant>()
    private val sockets = EndCalls()
    private val reported = LinkedHashMap<UUID, Instant>()

    sealed interface Check
    /** [bodySha256]: what the request's body must hash to; the body itself is checked when it is read. */
    data class Proved(val device: KnownDevice, val bodySha256: String) : Check
    data class Refused(val reason: String) : Check

    /** Remembers the browser behind [key], whose user just proved the second factor; true when it was not known before. */
    fun add(userId: UUID, key: Key, remote: String?, userAgent: String?): Boolean {
        val now = clock.instant()
        removeExpired()
        return store.put(KnownDevice(UUID.randomUUID(), userId, key.id, key.encoded, userAgent?.take(300), remote, now, now, now))
    }

    fun find(userId: UUID, keyId: String?): KnownDevice? = keyId?.let { store.find(userId, it) }?.takeIf { expiresAt(it).isAfter(clock.instant()) }

    fun list(userId: UUID): List<KnownDevice> = clock.instant().let { now -> store.list(userId).filter { expiresAt(it).isAfter(now) } }

    fun expiresAt(d: KnownDevice): Instant = minOf(d.lastUsedAt.plus(IDLE), d.provedAt.plus(MAX_AGE))

    fun remove(userId: UUID, id: UUID): KnownDevice? = store.delete(userId, id)?.also { sockets.ended(it.id) }

    /** Forgets every computer of [userId] except the one with key [keep]; returns how many. */
    fun removeAll(userId: UUID, keep: String? = null): Int = store.deleteAllFor(userId, keep).onEach { sockets.ended(it.id) }.size

    /** Forgets and returns those that ran out. */
    fun removeExpired(): List<KnownDevice> =
        clock.instant().let { store.deleteExpired(it.minus(IDLE), it.minus(MAX_AGE)) }.onEach { sockets.ended(it.id) }

    /** Calls [close] when [device] is forgotten, at once if it already is. Close the answer when the socket is gone. */
    fun onForget(device: KnownDevice, close: () -> Unit): AutoCloseable =
        sockets.add(device.id, { store.find(device.userId, device.keyId)?.id == device.id }, close)

    /** Checks [proof], sent with a request [method] [uri] made in [session]. */
    fun check(proof: String?, method: String, uri: String, session: WebSession, remote: String?): Check {
        val parts = proof?.take(1000)?.split('.') ?: return Refused("no proof")
        if (parts.size != 5) return Refused("malformed proof")
        val (keyId, time, nonce, body, signature) = parts
        val at = time.toLongOrNull() ?: return Refused("malformed proof")
        if (nonce.length !in 16..64) return Refused("malformed proof")
        val now = clock.instant()
        val read = method == "GET"
        val valid = if (read) VALID_READ else VALID
        val device = find(session.userId, keyId) ?: return Refused("unknown computer")
        if (at < maxOf(now.minus(valid).toEpochMilli(), started) || at > now.plus(AHEAD).toEpochMilli()) return Refused("proof out of date")
        val signed = listOf(CONTEXT, method, uri, body, time, nonce, session.id.toString()).joinToString("\n")
        val good = runCatching {
            Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(Key.parse(device.publicKey))
                update(signed.toByteArray())
                verify(Base64.getUrlDecoder().decode(signature))
            }
        }.getOrDefault(false)
        if (!good) return Refused("wrong signature")
        // Last, so only a holder of a known key can fill the memory.
        if (!firstUse(if (read) seenReads else seen, "$nonce.$keyId", now, valid)) return Refused("proof used before")
        if (Duration.between(device.lastUsedAt, now) >= Duration.ofMinutes(1)) store.touch(device.id, now, remote)
        return Proved(device, body)
    }

    private fun firstUse(seen: LinkedHashMap<String, Instant>, nonce: String, now: Instant, valid: Duration): Boolean = synchronized(seen) {
        forget(seen, now.minus(valid).minus(AHEAD))
        seen.putIfAbsent(nonce, now) == null
    }

    /** Whether a refusal in [session] goes into the audit log: at most one a minute, so nobody floods it. */
    fun worthReporting(session: UUID): Boolean = synchronized(reported) {
        val now = clock.instant()
        forget(reported, now.minus(Duration.ofMinutes(1)))
        reported.putIfAbsent(session, now) == null
    }

    private fun forget(m: LinkedHashMap<*, Instant>, before: Instant) {
        val i = m.values.iterator()
        while (i.hasNext() && i.next().isBefore(before)) i.remove()
    }

    /** An ECDSA P-256 public key as browsers export it (SPKI). */
    class Key private constructor(val encoded: ByteArray) {
        val id: String = Tokens.sha256Hex(encoded)

        companion object {
            /** What precedes the 64 bytes of the point in the SPKI form of every uncompressed P-256 key. */
            private val PREFIX = Base64.getDecoder().decode("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE")

            fun of(base64: String): Key {
                val bytes = runCatching { Base64.getDecoder().decode(base64.take(200)) }.getOrNull()
                    ?.takeIf { it.size == PREFIX.size + 64 && it.copyOf(PREFIX.size).contentEquals(PREFIX) && runCatching { parse(it) }.isSuccess }
                    ?: throw badRequest("The computer's key must be a P-256 public key")
                return Key(bytes)
            }

            fun parse(encoded: ByteArray): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
        }
    }

    companion object {
        const val HEADER = "X-Agern-Proof"
        /** A browser can send no header of its own with a WebSocket: the proof is the second protocol it offers after this one. */
        const val PROTOCOL = "agern"
        /** The field of a form that carries the proof: a download the browser saves itself. */
        const val FIELD = "proof"
        /** The first line of what is signed (web/src/lib/device.ts): the key signs nothing else. */
        const val CONTEXT = "agern-request-v1"
        /** Forgotten after this long without use, and this long after its code in any case. */
        val IDLE: Duration = Duration.ofDays(30)
        val MAX_AGE: Duration = Duration.ofDays(90)
        /** How old a proof may be: a proxy may hold an upload back until it has all of it. */
        val VALID: Duration = Duration.ofMinutes(5)
        /** The same for a read, which has no body to wait for. */
        val VALID_READ: Duration = Duration.ofMinutes(1)
        /** How far a proof may be ahead: the browser counts from the server's time. */
        val AHEAD: Duration = Duration.ofSeconds(10)
    }
}
