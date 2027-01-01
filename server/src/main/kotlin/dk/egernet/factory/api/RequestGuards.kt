package dk.egernet.factory.api

import dk.egernet.factory.ApiException
import dk.egernet.factory.Config
import dk.egernet.factory.auth.KnownDevices
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.RoutingPipelineCall

private val SAFE_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

internal fun ApplicationCall.changesState() = request.httpMethod !in SAFE_METHODS

private fun ApplicationCall.isWebSocketUpgrade() =
    request.headers.getAll(HttpHeaders.Upgrade).orEmpty().any { it.contains("websocket", ignoreCase = true) }

private fun originAllowed(cfg: Config, origin: String?): Boolean {
    if (origin == null) return true
    val o = Config.originOf(origin)
    return o.isNotEmpty() && (o == cfg.publicOrigin || o in cfg.allowedOrigins)
}

class OriginGuardConfig { lateinit var config: Config }

/**
 * Refuses every state-changing request and every WebSocket upgrade a browser sends from another origin, whatever its path
 * is: nothing here reads the path, so no spelling of one gets around it.
 */
val OriginGuard = createApplicationPlugin("AgernOriginGuard", ::OriginGuardConfig) {
    val cfg = pluginConfig.config
    onCall { call ->
        if (!call.changesState() && !call.isWebSocketUpgrade()) return@onCall
        if (!originAllowed(cfg, call.request.header(HttpHeaders.Origin)) || call.request.header("Sec-Fetch-Site") == "cross-site") {
            throw ApiException(HttpStatusCode.Forbidden, "bad_origin", "Origin not allowed")
        }
    }
}

/**
 * Downloads the browser saves itself, sent as a form: no header of ours, so the proof is a field ([KnownDevices.FIELD]),
 * which no other site can make. A signed address instead would end up in the logs of proxies and in the browser's history.
 */
internal val FORM_ROUTES = setOf("/api/projects/{repo}/files/{id}/content")

/**
 * The API routes that answer without a proof of a known computer: is the server there, signing in and out, making the
 * computer known, and those for the host itself, which have no session. A new route is never exempt by itself.
 */
internal val UNPROVED_ROUTES = setOf(
    "/api/health", "/api/auth/providers",
    "/api/auth/login", "/api/auth/totp", "/api/auth/totp/enroll", "/api/auth/logout", "/api/auth/device",
    "/api/internal/activity", "/api/internal/upgrade",
)

/** The route that was matched, however its path was spelled. */
private fun ApplicationCall.matched() = (this as? RoutingPipelineCall)?.route?.parent.toString()

/** For the `/api` route: state-changing requests must carry a header no cross-site form or simple request can send. */
val CsrfGuard = createRouteScopedPlugin("AgernCsrfGuard") {
    onCall { call ->
        if (call.changesState() && call.request.header("X-Factory-Request") != "1" && call.matched() !in FORM_ROUTES) {
            throw ApiException(HttpStatusCode.Forbidden, "csrf", "Missing X-Factory-Request header")
        }
    }
}

class DeviceGuardConfig { lateinit var requireKnownDevice: (ApplicationCall, proof: String?) -> Unit }

/**
 * For the `/api` route: every other request, reads and WebSockets too, must prove it comes from a known computer
 * (docs/ARCHITECTURE.md §4 "Known computers").
 */
val DeviceGuard = createRouteScopedPlugin("AgernDeviceGuard", ::DeviceGuardConfig) {
    val requireKnownDevice = pluginConfig.requireKnownDevice
    onCall { call ->
        val route = call.matched()
        if (route in UNPROVED_ROUTES) return@onCall
        val proof = when {
            call.isWebSocketUpgrade() -> call.offeredProtocols().let { if (it.size == 2 && it[0] == KnownDevices.PROTOCOL) it[1] else null }
            route in FORM_ROUTES && call.request.contentType().match(ContentType.Application.FormUrlEncoded) -> call.receiveParameters()[KnownDevices.FIELD]
            else -> null
        }
        requireKnownDevice(call, proof ?: call.request.headers.getAll(KnownDevices.HEADER)?.singleOrNull())
    }
}

internal fun ApplicationCall.offeredProtocols() =
    request.headers.getAll(HttpHeaders.SecWebSocketProtocol).orEmpty().flatMap { it.split(',') }.map { it.trim() }
