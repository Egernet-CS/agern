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

private val SAFE_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

private fun ApplicationCall.changesState() = request.httpMethod !in SAFE_METHODS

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
