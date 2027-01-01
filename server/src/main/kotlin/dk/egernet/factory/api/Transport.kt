package dk.egernet.factory.api

import dk.egernet.factory.ApiException
import dk.egernet.factory.Config
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.response.header
import io.ktor.util.AttributeKey
import java.net.InetAddress
import java.security.MessageDigest

/** An address range: one IP address or CIDR (`10.0.0.0/24`). Never resolves host names. */
class AddressRange private constructor(private val network: ByteArray, private val bits: Int, private val text: String) {
    fun contains(address: String): Boolean {
        val a = literal(address) ?: return false
        if (a.size != network.size) return false
        for (i in 0 until bits) {
            val mask = 0x80 ushr (i % 8)
            if ((a[i / 8].toInt() and mask) != (network[i / 8].toInt() and mask)) return false
        }
        return true
    }

    override fun toString() = text

    companion object {
        /** The bytes of an IP literal (an IPv4-mapped IPv6 address as IPv4); null for anything else. */
        fun literal(address: String): ByteArray? {
            val h = address.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
            if (h.isEmpty() || !(h.contains(':') || h.count { it == '.' } == 3)) return null
            if (!h.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
            return runCatching { InetAddress.getByName(h).address }.getOrNull()
        }

        fun parse(s: String): AddressRange {
            val addr = literal(s.substringBefore('/')) ?: throw IllegalArgumentException("'$s' is not an IP address or CIDR range")
            val max = addr.size * 8
            val bits = if ('/' in s) s.substringAfter('/').toIntOrNull()?.takeIf { it in 1..max }
                ?: throw IllegalArgumentException("'$s' is not an IP address or CIDR range") else max
            return AddressRange(addr, bits, s.trim())
        }
    }
}

/**
 * How a request reached the server (docs/ARCHITECTURE.md §4 "HTTPS"). [address]: the client's IP address, as a trusted
 * proxy reports it, otherwise the TCP peer's. [secure]: logins and session cookies may be used on it.
 */
class Connection(val address: String, val secure: Boolean)

private val ConnectionKey = AttributeKey<Connection>("agern.connection")

/** Set on requests that came through the listener for agent containers ([dk.egernet.factory.onlyMcpOn]). */
internal val FromContainer = AttributeKey<Unit>("agern.fromContainer")

/** The header a reverse proxy proves itself with when FACTORY_PROXY_SECRET is set. */
internal const val PROXY_SECRET_HEADER = "X-Agern-Proxy"

/** Headers a reverse proxy adds: a request carrying one came from elsewhere, even when the proxy connects over loopback. */
private val PROXY_HEADERS = listOf(
    HttpHeaders.Forwarded, HttpHeaders.XForwardedFor, HttpHeaders.XForwardedHost, HttpHeaders.XForwardedProto, "X-Real-IP", HttpHeaders.Via, PROXY_SECRET_HEADER,
)

/** True for a loopback IP literal (127.0.0.0/8, ::1, ::ffff:127.x). Never resolves host names. */
internal fun isLoopbackAddress(address: String): Boolean {
    if (address.trim().equals("localhost", ignoreCase = true)) return true
    return AddressRange.literal(address)?.let { InetAddress.getByAddress(it).isLoopbackAddress } ?: false
}

/**
 * A caller on this host talking to the server directly: the TCP peer (not `X-Forwarded-For`) is a loopback address
 * and no proxy header is present. Used for host-local operations endpoints (the upgrade timer).
 */
internal fun ApplicationCall.isDirectLocalCaller(): Boolean =
    FromContainer !in attributes && isLoopbackAddress(request.local.remoteAddress) && PROXY_HEADERS.none { request.headers[it] != null }

/**
 * The connection this request came over. Forwarded headers count only when the TCP peer is a trusted proxy: one on this
 * host, or an address in FACTORY_TRUSTED_PROXIES, and with FACTORY_PROXY_SECRET only when it also sends that secret: every
 * local user can connect over loopback. Nothing an agent container says about itself counts. With an `https://` public URL a request is secure when such a proxy says
 * the client used HTTPS. With an `http://` one it is secure only on this very machine (development).
 */
internal fun ApplicationCall.connection(cfg: Config): Connection = attributes.computeIfAbsent(ConnectionKey) {
    if (FromContainer in attributes) return@computeIfAbsent Connection("agent-container", secure = false)
    val peer = request.local.remoteAddress
    val fromProxy = (isLoopbackAddress(peer) || cfg.trustedProxies.any { it.contains(peer) }) && provesProxy(cfg)
    val secure = if (cfg.secureCookies) {
        fromProxy && request.headers.getAll(HttpHeaders.XForwardedProto).orEmpty().flatMap { it.split(',') }.map { it.trim().lowercase() }
            .let { p -> p.isNotEmpty() && p.all { it == "https" } }
    } else {
        // The host name too: a page of another site may have its name point here. Browsers always send one.
        cfg.localOnly && isDirectLocalCaller() && request.headers[HttpHeaders.Host].let { it == null || Config.isLoopbackName(it) }
    }
    Connection(if (fromProxy) forwardedFor(cfg) ?: peer else peer, secure)
}

private fun ApplicationCall.provesProxy(cfg: Config): Boolean {
    val secret = cfg.proxySecret ?: return true
    val sent = request.headers.getAll(PROXY_SECRET_HEADER)?.singleOrNull() ?: return false
    return MessageDigest.isEqual(sent.toByteArray(), secret.toByteArray())
}

/** The rightmost address in `X-Forwarded-For` that is not a trusted proxy itself: what the client claims before it is ignored. */
private fun ApplicationCall.forwardedFor(cfg: Config): String? {
    val hops = request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
    var client: String? = null
    for (hop in hops.asReversed()) {
        val bytes = AddressRange.literal(hop) ?: break
        client = InetAddress.getByAddress(bytes).hostAddress
        if (!isLoopbackAddress(hop) && cfg.trustedProxies.none { it.contains(hop) }) break
    }
    return client
}

internal fun httpsRequired(cfg: Config) = ApiException(
    HttpStatusCode.Forbidden, "https_required",
    if (cfg.secureCookies) "Agern can only be used over HTTPS. Open ${cfg.publicUrl.trimEnd('/')}."
    else "Agern can only be used over HTTPS. An administrator must put it behind a reverse proxy with a certificate and set FACTORY_PUBLIC_URL to the https:// address.",
)

class SecurityHeadersConfig { lateinit var config: Config }

/** The content security policy of the web UI: everything from this server, no inline script, no framing. */
internal fun contentSecurityPolicy(cfg: Config): String {
    // Older browsers do not count WebSockets as 'self'.
    val sockets = cfg.publicOrigin.takeIf { it.isNotEmpty() }?.let { " " + it.replaceFirst("http", "ws") }.orEmpty()
    return "default-src 'none'; script-src 'self'; style-src 'self'; font-src 'self' data:; img-src 'self' data: blob:; connect-src 'self'$sockets; " +
        "manifest-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"
}

/** Security headers on every answer; a route that sets a stricter one itself keeps it. */
val SecurityHeaders = createApplicationPlugin("AgernSecurityHeaders", ::SecurityHeadersConfig) {
    val cfg = pluginConfig.config
    val csp = contentSecurityPolicy(cfg)
    onCallRespond { call ->
        fun default(name: String, value: String) { if (call.response.headers[name] == null) call.response.header(name, value) }
        default("Content-Security-Policy", csp)
        default("X-Content-Type-Options", "nosniff")
        default("X-Frame-Options", "DENY")
        default("Referrer-Policy", "same-origin")
        default("Cross-Origin-Opener-Policy", "same-origin")
        // No cache keeps an answer: a shared one could give it to others, the browser's own to a computer no longer known.
        default(HttpHeaders.CacheControl, "private, no-store")
        default("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
        if (cfg.secureCookies && call.connection(cfg).secure) default(HttpHeaders.StrictTransportSecurity, "max-age=31536000")
    }
}
