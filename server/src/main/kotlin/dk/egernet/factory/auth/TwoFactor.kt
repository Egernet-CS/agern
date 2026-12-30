package dk.egernet.factory.auth

import dk.egernet.factory.LoginStepDto
import dk.egernet.factory.db.TwoFactorStore
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.db.UserStore
import dk.egernet.factory.locked
import dk.egernet.factory.security.Base32
import dk.egernet.factory.security.RecoveryCodes
import dk.egernet.factory.security.SecretBox
import dk.egernet.factory.security.Totp
import dk.egernet.factory.unprocessable
import java.time.Instant

/**
 * TOTP second factor: enrolment, verification with replay protection and lockout, recovery codes.
 * Secrets are encrypted with the master key (associated data `totp:<username>`); recovery codes are hashed.
 */
class TwoFactorService(
    private val users: UserStore,
    private val store: TwoFactorStore,
    private val box: SecretBox,
    private val throttle: LoginThrottle = LoginThrottle(),
    private val nowSeconds: () -> Long = { Instant.now().epochSecond },
) {
    companion object {
        const val MAX_FAILURES = 5
        const val LOCK_MINUTES = 15L
        const val ISSUER = "Agern"
    }

    private fun ad(u: UserRecord) = "totp:${u.username}"

    fun startEnrolment(u: UserRecord): LoginStepDto {
        val secret = Totp.newSecret()
        val b32 = Base32.encode(secret)
        users.setTotpPending(u.id, box.encrypt(b32, ad(u)))
        return LoginStepDto(next = "enroll", secret = b32, otpauthUri = Totp.otpauthUri(ISSUER, u.username, b32))
    }

    private fun ensureNotLocked(u: UserRecord) {
        val until = u.totpLockedUntil
        if (until != null && until.isAfter(Instant.now())) {
            throw locked("Too many wrong codes. Two-factor sign-in is locked until $until.", until)
        }
    }

    /**
     * Runs [check] as one counted try, null meaning a wrong code. With a [bucket] (a browser that signed in before, or a
     * web session) only that one is counted and locked; otherwise the account is, in the database.
     */
    private fun <T : Any> attempt(u: UserRecord, from: AuditFrom, bucket: String?, reason: String, check: () -> T?): T {
        val since = Instant.now()
        fun fail(lock: () -> Instant?): Nothing {
            store.audit(u.id, u.username, "totp_failed", reason, from.remote, from.session)
            val until = lock() ?: throw unprocessable("Invalid code", "invalid_code")
            store.audit(u.id, u.username, "totp_locked", "until $until", from.remote, from.session)
            throw locked("Too many wrong codes. The second factor is locked until $until.", until)
        }
        if (bucket != null) {
            throttle.beginSecondFactor(bucket).use { a ->
                a.refusedUntil?.let { throw locked("Too many wrong codes. Try again after $it.", it) }
                return check()?.also { a.succeeded() } ?: fail { a.failed().maxOfOrNull { it.until } }
            }
        }
        ensureNotLocked(u)
        if (!users.beginTotpAttempt(u.id, MAX_FAILURES, since)) {
            // Locked meanwhile, or as many tries as allowed are being checked right now.
            val until = users.lockTotp(u.id, MAX_FAILURES, LOCK_MINUTES, since) ?: users.byId(u.id)?.totpLockedUntil ?: since.plusSeconds(60)
            throw locked("Too many wrong codes. The second factor is locked until $until.", until)
        }
        return check()?.also { users.resetTotpFailures(u.id) } ?: fail { users.lockTotp(u.id, MAX_FAILURES, LOCK_MINUTES, since) }
    }

    /** Accepts a TOTP [code] of [u]'s secret at most once; null when it is wrong or was used before. */
    private fun acceptCode(u: UserRecord, secretEnc: ByteArray, code: String): Long? =
        Totp.verify(Base32.decode(box.decrypt(secretEnc, ad(u))), code, nowSeconds(), u.totpLastStep)?.takeIf { users.acceptTotpStep(u.id, it) }

    /** Proves the second factor, at login and for a step-up. [code] is a TOTP code or a recovery code; each works once. */
    fun verify(u: UserRecord, code: String, from: AuditFrom, bucket: String?) {
        val secretEnc = u.totpSecretEnc
        if (!u.totpEnabled || secretEnc == null) throw unprocessable("Two-factor authentication is not set up", "not_enrolled")
        if (RecoveryCodes.looksLikeRecoveryCode(code)) {
            attempt(u, from, bucket, "bad recovery code") { true.takeIf { store.consumeRecoveryCode(u.id, RecoveryCodes.hash(code)) } }
            store.audit(u.id, u.username, "recovery_used", null, from.remote, from.session)
        } else {
            attempt(u, from, bucket, "bad totp code") { acceptCode(u, secretEnc, code) }
        }
    }

    /** Confirms the pending secret, which replaces the one in use; returns the fresh recovery codes (shown once). */
    fun confirmEnrolment(u: UserRecord, code: String, from: AuditFrom, bucket: String? = null): List<String> {
        val pending = u.totpPendingEnc ?: throw unprocessable("No enrolment in progress; log in again", "no_enrolment")
        val b32 = box.decrypt(pending, ad(u))
        val step = attempt(u, from, bucket, "bad enrolment code") { Totp.verify(Base32.decode(b32), code, nowSeconds(), null) }
        users.confirmTotp(u.id, box.encrypt(b32, ad(u)), step)
        val codes = newRecoveryCodes(u)
        store.audit(u.id, u.username, if (u.totpEnabled) "totp_replaced" else "totp_enrolled", null, from.remote, from.session)
        return codes
    }

    fun regenerateRecoveryCodes(u: UserRecord, code: String, from: AuditFrom, bucket: String?): List<String> {
        val secretEnc = u.totpSecretEnc ?: throw unprocessable("Two-factor authentication is not set up", "not_enrolled")
        attempt(u, from, bucket, "bad totp code (recovery regeneration)") { acceptCode(u, secretEnc, code) }
        val codes = newRecoveryCodes(u)
        store.audit(u.id, u.username, "recovery_regenerated", null, from.remote, from.session)
        return codes
    }

    private fun newRecoveryCodes(u: UserRecord): List<String> {
        val codes = RecoveryCodes.generate(10)
        store.replaceRecoveryCodes(u.id, codes.map { RecoveryCodes.hash(it) })
        return codes
    }

    fun reset(admin: UserRecord, target: UserRecord, from: AuditFrom) {
        users.resetTotp(target.id)
        store.deleteRecoveryCodes(target.id)
        throttle.forgetSecondFactors("device:${target.id}:")
        store.audit(target.id, target.username, "totp_reset", "by ${admin.username}", from.remote, from.session)
    }
}
