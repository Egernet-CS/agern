package dk.egernet.factory.api

import dk.egernet.factory.ApiException
import dk.egernet.factory.Config
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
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

/** For the `/api` route: state-changing requests must carry a header no cross-site form or simple request can send. */
val CsrfGuard = createRouteScopedPlugin("AgernCsrfGuard") {
    onCall { call ->
        if (call.changesState() && call.request.header("X-Factory-Request") != "1") {
            throw ApiException(HttpStatusCode.Forbidden, "csrf", "Missing X-Factory-Request header")
        }
    }
}

/**
 * The API routes that may change something without a proof of a known computer: signing in and out, making the computer
 * known, and the host's upgrade service, which has no session. A new route is never exempt by itself.
 */
internal val UNPROVED_ROUTES = setOf(
    "/api/auth/login", "/api/auth/totp", "/api/auth/totp/enroll", "/api/auth/logout", "/api/auth/device", "/api/internal/upgrade",
)

class DeviceGuardConfig { lateinit var requireKnownDevice: (ApplicationCall) -> Unit }

/**
 * For the `/api` route: every other state-changing request must prove it comes from a known computer
 * (docs/ARCHITECTURE.md §4 "Known computers"). Goes by the route that was matched, not by how its path was spelled.
 */
val DeviceGuard = createRouteScopedPlugin("AgernDeviceGuard", ::DeviceGuardConfig) {
    val requireKnownDevice = pluginConfig.requireKnownDevice
    onCall { call ->
        if (call.changesState() && (call as? RoutingPipelineCall)?.route?.parent.toString() !in UNPROVED_ROUTES) requireKnownDevice(call)
    }
}
