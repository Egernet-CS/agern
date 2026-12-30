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

private val MaxBody = AttributeKey<Long>("agern.maxBody")

/** Lets this request, once the caller is known, carry up to [bytes]. */
internal fun ApplicationCall.allowBody(bytes: Long) = attributes.put(MaxBody, bytes)

private val Unbounded = AttributeKey<Unit>("agern.unboundedBody")

/** The body of an upload as it arrives. The caller must be checked first, and the reader must count what it takes. */
internal suspend fun ApplicationCall.receiveUpload(): ByteReadChannel {
    attributes.put(Unbounded, Unit)
    return receiveChannel()
}

/** Without a full session: enough for a login. */
private const val ANONYMOUS_MAX = 16L * 1024
private const val SIGNED_IN_MAX = 2L * 1024 * 1024

/**
 * Bounds every body the server reads into memory, before it is read, also when it comes without a length: [signedIn] tells
 * whether the call comes from somebody with a full session. Only [receiveUpload] is left out. Not a plugin's `onCallReceive`:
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
        proceedWith(ByteReadChannel(readLimited(body, max) ?: throw tooLarge()))
    }
}
