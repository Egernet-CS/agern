package dk.egernet.factory

import dk.egernet.factory.auth.KnownDevices
import dk.egernet.factory.security.Tokens
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.cookies.cookies
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import io.ktor.http.isWebsocket
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID

/** The key a browser keeps, and the proofs it signs with it (as web/src/lib/device.ts does). */
class ComputerKey {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val spki: String = Base64.getEncoder().encodeToString(pair.public.encoded)
    val id: String = Tokens.sha256Hex(pair.public.encoded)

    fun proof(method: String, uri: String, body: String, session: UUID, atMillis: Long = System.currentTimeMillis(), nonce: String = Tokens.random(16)): String {
        val hash = Tokens.sha256Hex(body)
        val signed = "agern-request-v1\n$method\n$uri\n$hash\n$atMillis\n$nonce\n$session"
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run { initSign(pair.private); update(signed.toByteArray()); sign() }
        return "$id.$atMillis.$nonce.$hash.${Base64.getUrlEncoder().withoutPadding().encodeToString(signature)}"
    }
}

/** This client is a computer its user made known: everything it sends in a full session is signed. */
fun HttpClient.known(s: Services, key: ComputerKey = ComputerKey()): HttpClient = apply {
    plugin(HttpSend).intercept { r ->
        val value = r.headers["Cookie"]?.substringAfter("agern_session=", "")?.substringBefore(';')?.ifEmpty { null }
            ?: pluginOrNull(HttpCookies)?.let { cookies("http://localhost/").firstOrNull { it.name == "agern_session" }?.value }
        val session = value?.let { s.webSessions.find(it) }?.takeIf { it.stage == "full" }
        if (session != null) {
            if (s.knownDevices.find(session.userId, key.id) == null) s.knownDevices.add(session.userId, KnownDevices.Key.of(key.spki), null, null)
            val socket = r.url.protocol.isWebsocket()
            val body = if (socket) "" else when (val b = r.body) {
                is OutgoingContent.ByteArrayContent -> b.bytes().decodeToString()
                is OutgoingContent.NoContent -> ""
                else -> error("cannot sign a ${b::class}")
            }
            val query = r.url.encodedParameters.build().let { p -> p.entries().joinToString("&") { (k, v) -> "$k=${v.first()}" } }
            val proof = key.proof(r.method.value, r.url.encodedPath + if (query.isEmpty()) "" else "?$query", body, session.id, s.clock.millis())
            if (socket) r.headers.append("Sec-WebSocket-Protocol", "agern, $proof") else r.headers.append(KnownDevices.HEADER, proof)
        }
        execute(r)
    }
}
