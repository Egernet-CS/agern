package dk.egernet.factory.api

import dk.egernet.factory.ApiException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

private val MaxBody = AttributeKey<Long>("agern.maxBody")

/** Lets this request, once the caller is known, carry up to [bytes]. */
internal fun ApplicationCall.allowBody(bytes: Long) = attributes.put(MaxBody, bytes)

/** What the body must hash to according to the request's proof ([DeviceGuard]), and what to throw when it does not. */
internal class ProvedBody(private val sha256: String, private val refuse: () -> ApiException) {
    fun check(actual: ByteArray) {
        if (!MessageDigest.isEqual(HexFormat.of().formatHex(actual).toByteArray(), sha256.toByteArray())) throw refuse()
    }
}
internal val ProvedBodyKey = AttributeKey<ProvedBody>("agern.provedBody")

private fun sha256() = MessageDigest.getInstance("SHA-256")

private val Unbounded = AttributeKey<Unit>("agern.unboundedBody")

/** The body of an upload as it arrives, not compared with the proof. */
private suspend fun ApplicationCall.receiveUpload(): ByteReadChannel {
    attributes.put(Unbounded, Unit)
    return receiveChannel()
}

/** The body of an upload, null when it is larger than [max]. The caller must be checked first. */
internal suspend fun ApplicationCall.receiveUploadBytes(max: Long): ByteArray? =
    readLimited(receiveUpload(), max)?.also { attributes.getOrNull(ProvedBodyKey)?.check(sha256().digest(it)) }

/**
 * The body of an upload as it arrives. The caller must be checked first, and the reader must count what it takes. At its
 * end it throws when it is not the body that was signed: the reader must then undo what it did with it.
 */
internal suspend fun ApplicationCall.receiveUploadStream(): InputStream {
    val input = receiveUpload().toInputStream()
    val proved = attributes.getOrNull(ProvedBodyKey) ?: return input
    return object : DigestInputStream(input, sha256()) {
        private var checked = false
        override fun read(): Int = super.read().also(::atEnd)
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::atEnd)
        private fun atEnd(n: Int) {
            if (n >= 0 || checked) return
            checked = true
            proved.check(messageDigest.digest())
        }
    }
}

/** Without a full session: enough for a login. */
private const val ANONYMOUS_MAX = 16L * 1024
private const val SIGNED_IN_MAX = 2L * 1024 * 1024

/**
 * Bounds every body the server reads into memory, before it is read, also when it comes without a length: [signedIn] tells
 * whether the call comes from somebody with a full session. Only uploads are left out. Not a plugin's `onCallReceive`:
 * `receiveText` reads the raw channel, which never gets that far.
 */
internal fun Application.limitBodies(signedIn: (ApplicationCall) -> Boolean) {
    receivePipeline.intercept(ApplicationReceivePipeline.Before) { body ->
        if (body !is ByteReadChannel || Unbounded in call.attributes) return@intercept
        // A WebSocket's frames are its request's body; they are bounded where sockets are installed. No GET route reads one.
        if (call.request.httpMethod == HttpMethod.Get && call.request.header(HttpHeaders.Upgrade) != null) return@intercept
        val max = call.attributes.getOrNull(MaxBody) ?: if (signedIn(call)) SIGNED_IN_MAX else ANONYMOUS_MAX
        fun tooLarge() = ApiException(HttpStatusCode.PayloadTooLarge, "body_too_large", "The request is larger than ${max / 1024} KB")
        if ((call.request.header(HttpHeaders.ContentLength)?.toLongOrNull() ?: 0) > max) throw tooLarge()
        val bytes = readLimited(body, max) ?: throw tooLarge()
        call.attributes.getOrNull(ProvedBodyKey)?.check(sha256().digest(bytes))
        proceedWith(ByteReadChannel(bytes))
    }
}
