package dk.egernet.factory.api

import dk.egernet.factory.ApiException
import dk.egernet.factory.AppJson
import dk.egernet.factory.BlockedRepositoryDto
import dk.egernet.factory.BuildInfo
import dk.egernet.factory.RepositoryDecisionRequest
import dk.egernet.factory.Config
import dk.egernet.factory.ErrorBody
import dk.egernet.factory.ErrorDetail
import dk.egernet.factory.FactoryService
import dk.egernet.factory.FeedFrame
import dk.egernet.factory.LoginStepDto
import dk.egernet.factory.PIPELINE_ROLES
import dk.egernet.factory.ProjectIcons
import dk.egernet.factory.ProjectSettingsReq
import dk.egernet.factory.RunStatus
import dk.egernet.factory.Services
import dk.egernet.factory.SettingsDto
import dk.egernet.factory.SoftwareRequestDto
import dk.egernet.factory.SvgIcons
import dk.egernet.factory.Totals
import dk.egernet.factory.agent.EventBus
import dk.egernet.factory.agent.FeedItem
import dk.egernet.factory.agent.INLINE_IMAGE_TYPES
import io.ktor.utils.io.readAvailable
import dk.egernet.factory.agent.requireSafeSegment
import dk.egernet.factory.badRequest
import dk.egernet.factory.conflict
import dk.egernet.factory.db.SessionRecord
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.auth.AuditFrom
import dk.egernet.factory.auth.DeviceCookies
import dk.egernet.factory.auth.KnownDevices
import dk.egernet.factory.auth.WebSessions
import dk.egernet.factory.db.KnownDevice
import dk.egernet.factory.db.WebSession
import dk.egernet.factory.db.iso
import dk.egernet.factory.stepUpRequired
import dk.egernet.factory.forbidden
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.notFound
import dk.egernet.factory.security.Tokens
import dk.egernet.factory.unauthorized
import dk.egernet.factory.unknownDevice
import dk.egernet.factory.tooManyAttempts
import dk.egernet.factory.unprocessable
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.defaultForFilePath
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import dk.egernet.factory.mcp.McpAuth
import dk.egernet.factory.mcp.McpServer
import io.ktor.server.response.respondTextWriter
import io.ktor.server.response.respondOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The login cookie. Over HTTPS the `__Host-` prefix makes browsers refuse one that is not `Secure`, that another host set or
 * that covers only a path; on localhost (development) browsers would refuse that prefix itself.
 */
fun sessionCookie(cfg: Config) = if (cfg.secureCookies) "__Host-agern_session" else "agern_session"

/** Marks a browser that signed in before ([dk.egernet.factory.auth.DeviceCookies]); gives no access. */
fun deviceCookie(cfg: Config) = if (cfg.secureCookies) "__Host-agern_device" else "agern_device"
private val log = LoggerFactory.getLogger("dk.egernet.factory.api")

@Serializable data class LoginReq(val username: String, val password: String)
/** [deviceKey]: the browser's public key; with the second step of a login it makes the computer a known one. */
@Serializable data class CodeReq(val code: String, val deviceKey: String? = null)
@Serializable data class ClaudeCredReq(val kind: String, val value: String)
@Serializable data class GithubTokenReq(val token: String)
@Serializable data class ImageProviderReq(val provider: String, val model: String, val apiKey: String)
@Serializable data class ImageSelectionReq(val issueNumber: Int, val name: String)
@Serializable data class CreateIssueReq(val title: String, val body: String = "", val kind: String = "task")
@Serializable data class CreateRunReq(val issueNumber: Int)
@Serializable data class CreateReviewRunReq(val prNumber: Int)
@Serializable data class CreateReleaseReq(val name: String, val description: String = "", val mode: String? = null)
@Serializable data class ReleaseModeReq(val mode: String? = null)
@Serializable data class UpdateReleaseReq(val name: String, val description: String = "")
@Serializable data class ScheduleReq(val startAt: String)
/**
 * `POST /api/projects/{repo}/releases/assign`: [pullNumbers] are open pull requests against a started release's branch
 * (docs/ARCHITECTURE.md §6 "External pull requests"); either list may be empty, not both.
 */
@Serializable data class AssignReq(val issueNumbers: List<Int> = emptyList(), val releaseId: String? = null, val pullNumbers: List<Int> = emptyList())
@Serializable data class OrderReq(val issueNumbers: List<Int>)

/** The body of a retry request; an empty body (older clients) is `{}`, i.e. start over. */
private suspend fun ApplicationCall.retryReq(): dk.egernet.factory.RetryReq {
    val text = receiveText()
    if (text.isBlank()) return dk.egernet.factory.RetryReq()
    return try {
        AppJson.decodeFromString(dk.egernet.factory.RetryReq.serializer(), text)
    } catch (e: Exception) {
        throw badRequest("Invalid retry request: expected {\"mode\": \"update\" | \"step\" | \"continue\" | \"start_over\" | \"recommended\"}")
    }
}
/** The optional body of an approval; no body or an empty one is `{}`: merge as the run is marked. */
private suspend fun ApplicationCall.approveReq(): dk.egernet.factory.ApproveReq {
    val text = receiveText()
    if (text.isBlank()) return dk.egernet.factory.ApproveReq()
    return try {
        AppJson.decodeFromString(dk.egernet.factory.ApproveReq.serializer(), text)
    } catch (e: Exception) {
        throw badRequest("Invalid approval: expected {\"closeIssue\": true | false}")
    }
}
/** `POST /api/releases/{id}/approve`: [despiteChecks] releases over checks no GitHub rule requires (web only). */
@Serializable data class ApproveReleaseReq(
    val despiteChecks: Boolean = false,
    /** [dk.egernet.factory.ReleaseDto.approvalKey] as the owner saw it. */
    val approvalKey: String? = null,
)
private suspend fun ApplicationCall.approveReleaseReq(): ApproveReleaseReq {
    val text = receiveText()
    if (text.isBlank()) return ApproveReleaseReq()
    return try {
        AppJson.decodeFromString(ApproveReleaseReq.serializer(), text)
    } catch (e: Exception) {
        throw badRequest("Invalid approval: expected {\"despiteChecks\": true | false}")
    }
}
@Serializable data class CreateSessionReq(val model: String? = null)
@Serializable data class TalkReq(val text: String = "")
@Serializable data class MergeAnywayReq(val headSha: String = "")
@Serializable data class InputReq(val text: String = "", val attachmentIds: List<String> = emptyList())
@Serializable data class ResolveReq(val status: String, val note: String? = null)
@Serializable data class ApproveSandboxReq(val sha256: String)
@Serializable data class IconFromRepositoryReq(val path: String)
@Serializable data class HealthDto(val status: String, val version: String, val name: String)
@Serializable data class ActivityDto(val idle: Boolean, val activeRuns: Int, val busyAgents: Int, val version: String)
@Serializable data class ProvidersDto(
    val providers: List<String>, val org: String, val twoFactor: Boolean,
    /** Why nobody can log in over this connection, and what to do; null when it is secure. */
    val insecure: String? = null,
)
@Serializable data class RecoveryCodesDto(val recoveryCodes: List<String>)

private val AuthKey = AttributeKey<Pair<WebSession, UserRecord>>("agern.auth")

/** Resolves the cookie session (any stage); none on a connection that is not secure. Cached per call. */
private fun ApplicationCall.webSession(s: Services): Pair<WebSession, UserRecord>? {
    attributes.getOrNull(AuthKey)?.let { return it }
    if (!connection(s.cfg).secure) return null
    val cookie = request.cookies[sessionCookie(s.cfg)] ?: return null
    val ws = s.webSessions.find(cookie) ?: return null
    val u = s.users.byId(ws.userId)?.takeIf { it.active } ?: return null
    // The web UI says when a request came from a page nobody is using: a forgotten tab does not keep its session alive.
    if (ws.stage == WebSessions.FULL && request.header("X-Agern-Background") != "1") s.webSessions.touch(ws, remote(s))
    return (ws to u).also { attributes.put(AuthKey, it) }
}

/** The full session (password and second factor) of this request with its user; everything else is unauthenticated. */
private fun ApplicationCall.requireSession(s: Services): Pair<WebSession, UserRecord> {
    val (ws, u) = webSession(s) ?: throw unauthorized()
    if (ws.stage != WebSessions.FULL) throw unauthorized("Two-factor authentication required")
    // A session from while the second factor was off: they enrol at their next login.
    if (s.cfg.twoFactorRequired && !u.totpEnabled) throw unauthorized("Log in again to set up two-factor authentication")
    return ws to u
}

/**
 * The central auth check. Only a *full* session (password + second factor) gets a user;
 * pending sessions are unauthenticated everywhere except the two TOTP endpoints and logout.
 */
fun ApplicationCall.requireUser(s: Services): UserRecord = requireSession(s).second

/** Whether this session proved the second factor within the last minutes (docs/ARCHITECTURE.md §4 "Step-up"). */
private fun ApplicationCall.secondFactorFresh(s: Services): Boolean =
    !s.cfg.twoFactorRequired || s.webSessions.secondFactorUntil(requireSession(s).first) != null

/** [requireUser] for what a borrowed browser must not do: also asks for a fresh second factor. */
private fun ApplicationCall.requireStepUp(s: Services): UserRecord =
    requireUser(s).also { if (!secondFactorFresh(s)) throw stepUpRequired() }

private fun ApplicationCall.requirePending(s: Services, stage: String): UserRecord {
    val (ws, u) = webSession(s) ?: throw unauthorized()
    if (ws.stage != stage) throw conflict("This login step is not expected now (session is in '${ws.stage}')", "wrong_login_step")
    return u
}

private fun ApplicationCall.requireAdmin(s: Services): UserRecord =
    requireUser(s).also { if (!it.isAdmin) throw forbidden("Admins only") }

private fun ApplicationCall.requireAdminStepUp(s: Services): UserRecord =
    requireAdmin(s).also { if (!secondFactorFresh(s)) throw stepUpRequired() }

/** The client's address, as far as it can be trusted ([connection]). */
private fun ApplicationCall.remote(s: Services): String = connection(s.cfg).address

/** The known computer this request was signed by. */
private val DeviceOfCall = AttributeKey<KnownDevice>("agern.device")

/** Refuses a request that is not signed by a computer its user made known (docs/ARCHITECTURE.md §4 "Known computers"). */
private fun ApplicationCall.requireKnownDevice(s: Services, proof: String?) {
    // Without a second factor there is no code to type: development only.
    if (!s.cfg.twoFactorRequired) return
    val (ws, u) = requireSession(s)
    fun refuse(reason: String): ApiException {
        if (s.knownDevices.worthReporting(ws.id)) audit(s, u, "device_refused", "$reason: ${request.httpMethod.value} ${request.path().take(200)}")
        return unknownDevice()
    }
    when (val c = s.knownDevices.check(proof, request.httpMethod.value, request.uri, ws, remote(s))) {
        is KnownDevices.Refused -> throw refuse(c.reason)
        is KnownDevices.Proved -> {
            attributes.put(ProvedBodyKey, ProvedBody(c.bodySha256) { refuse("another body than was signed") })
            attributes.put(DeviceOfCall, c.device)
        }
    }
}

/** Makes the computer with [key] known to [user], who just proved the second factor. */
private fun ApplicationCall.rememberDevice(s: Services, user: UserRecord, key: KnownDevices.Key) {
    val agent = request.header(HttpHeaders.UserAgent)
    if (s.knownDevices.add(user.id, key, remote(s), agent)) audit(s, user, "device_added", agent?.take(200))
}

private fun ApplicationCall.auditFrom(s: Services) = AuditFrom(remote(s), attributes.getOrNull(AuthKey)?.first?.id)

private fun ApplicationCall.audit(s: Services, u: UserRecord, event: String, detail: String? = null) {
    val from = auditFrom(s)
    s.twoFactorStore.audit(u.id, u.username, event, detail, from.remote, from.session)
}

/** The browser's id when it signed in to [user] before; null for an unknown one. */
private fun ApplicationCall.knownDevice(s: Services, user: UUID?): String? = s.deviceCookies.deviceOf(request.cookies[deviceCookie(s.cfg)], user)

private fun ApplicationCall.setCookie(cfg: Config, name: String, value: String, maxAge: Long) {
    // Strict: links to Agern from elsewhere still work, since the page itself needs no cookie and then asks as the same site.
    response.cookies.append(
        Cookie(
            name = name, value = value, httpOnly = true, secure = cfg.secureCookies, path = "/",
            maxAge = maxAge.toInt(), extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

/** Replaces the caller's session (if any) with a new one: the id is rotated on every stage change. */
private fun ApplicationCall.newSession(s: Services, user: UserRecord, stage: String, secondFactor: Boolean = false) {
    webSession(s)?.let { (old, _) -> s.webSessions.end(old.id) }
    val (value, ws) = s.webSessions.create(user.id, stage, remote(s), request.header(HttpHeaders.UserAgent), secondFactor)
    attributes.put(AuthKey, ws to user)
    if (stage == WebSessions.FULL) {
        setCookie(s.cfg, sessionCookie(s.cfg), value, s.cfg.sessionMaxHours * 3600)
        setCookie(s.cfg, deviceCookie(s.cfg), s.deviceCookies.issue(user.id), DeviceCookies.LIFETIME.toSeconds())
        audit(s, user, "login", request.header(HttpHeaders.UserAgent)?.take(200))
    } else {
        setCookie(s.cfg, sessionCookie(s.cfg), value, WebSessions.PENDING.toSeconds())
    }
}

private fun KnownDevice.toDto(s: Services, currentKey: String?) = dk.egernet.factory.KnownDeviceDto(
    id.toString(), createdAt.iso(), lastUsedAt.iso(), s.knownDevices.expiresAt(this).iso(), remote, userAgent, keyId == currentKey,
)

private fun WebSession.toDto(current: UUID) = dk.egernet.factory.WebSessionDto(
    id.toString(), createdAt.iso(), lastUsedAt.iso(), expiresAt.iso(), remote, userAgent, id == current,
)

fun Application.installApi(s: Services) {
    val cfg = s.cfg
    limitBodies { call -> runCatching { call.requireUser(s) }.isSuccess }
    install(ContentNegotiation) { json(AppJson) }
    install(WebSockets) {
        pingPeriod = 30.seconds
        maxFrameSize = 1L shl 20
    }
    install(StatusPages) {
        exception<ApiException> { call, e -> call.respond(e.status, ErrorBody(ErrorDetail(e.code, e.message, e.lockedUntil))) }
        exception<BadRequestException> { call, e ->
            // Ktor wraps what the body limit throws while a request object is read.
            val limit = generateSequence(e as Throwable?) { it.cause }.take(5).filterIsInstance<ApiException>().firstOrNull()
            if (limit != null) call.respond(limit.status, ErrorBody(ErrorDetail(limit.code, limit.message, limit.lockedUntil)))
            else call.respond(HttpStatusCode.BadRequest, ErrorBody(ErrorDetail("bad_request", "Malformed request body or parameters")))
        }
        exception<IllegalArgumentException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorBody(ErrorDetail("bad_request", e.message ?: "Bad request")))
        }
        exception<Throwable> { call, e ->
            log.error("Unhandled error on {} {}", call.request.httpMethod.value, call.request.path(), e)
            call.respond(HttpStatusCode.InternalServerError, ErrorBody(ErrorDetail("internal_error", "Internal server error")))
        }
    }
    install(SecurityHeaders) { config = cfg }
    install(OriginGuard) { config = cfg }

    routing {
        route("/api") {
            // On the route, not on the path as it was spelled: the router also accepts `//api/…` and `/%61pi/…`.
            install(CsrfGuard)
            install(DeviceGuard) { requireKnownDevice = { call, proof -> call.requireKnownDevice(s, proof) } }
            get("/health") { call.respond(HealthDto("ok", BuildInfo.version, "agern")) }
            // Host-local, unauthenticated: is a restart safe now? Read by `agern upgrade` / the upgrade timer
            // (docs/ARCHITECTURE.md §9). Anyone else gets the generic 404.
            get("/internal/activity") {
                if (!call.isDirectLocalCaller()) throw notFound("No such API endpoint")
                val runs = s.runs.countInProgress()
                val agents = s.sessions.countBusy()
                call.respond(ActivityDto(runs == 0 && agents == 0, runs, agents, BuildInfo.version))
            }
            // Host-local, unauthenticated: the upgrade service reports what it found and announces its install; the
            // server answers with what it waits for (docs/ARCHITECTURE.md §9 "Automatic upgrades"). Advisory only:
            // nothing sent here decides what is installed. Anyone else gets the generic 404.
            post("/internal/upgrade") {
                if (!call.isDirectLocalCaller()) throw notFound("No such API endpoint")
                val text = call.receiveText()
                val req = try {
                    AppJson.decodeFromString(dk.egernet.factory.UpgradeReportReq.serializer(), text)
                } catch (e: kotlinx.serialization.SerializationException) {
                    throw badRequest("The body must be a JSON object with event, version, channel and message")
                } catch (e: IllegalArgumentException) {
                    throw badRequest("The body must be a JSON object with event, version, channel and message")
                }
                call.respond(withContext(Dispatchers.IO) { s.upgradeGate.report(req) })
            }
            get("/internal/upgrade") {
                if (!call.isDirectLocalCaller()) throw notFound("No such API endpoint")
                call.respond(withContext(Dispatchers.IO) { s.upgradeGate.status() })
            }
            get("/auth/providers") { call.respond(ProvidersDto(s.auth.names, cfg.githubOrg, cfg.twoFactorRequired, if (call.connection(cfg).secure) null else httpsRequired(cfg).message)) }
            get("/config") {
                call.requireUser(s)
                call.respond(
                    dk.egernet.factory.ClientConfigDto(
                        dk.egernet.factory.AttachmentLimitsDto(cfg.attachmentMaxBytes, cfg.attachmentMaxMessageBytes, cfg.attachmentMaxCount, INLINE_IMAGE_TYPES),
                        // May run `codex --version` (at most once a minute): off the request thread.
                        withContext(Dispatchers.IO) { s.images.catalogue() },
                    ),
                )
            }
            // GitHub as Agern sees it (docs/ARCHITECTURE.md §6 "GitHub status"): any logged-in user, no token needed.
            // brief=1 (the shell's banner) skips the caller's rate-limit lookup and the per-kind table.
            get("/github/status") {
                val u = call.requireUser(s)
                val brief = call.request.queryParameters["brief"]?.trim()?.lowercase() in setOf("1", "true")
                call.respond(withContext(Dispatchers.IO) { s.githubStatus.status(u, brief) })
            }
            authRoutes(s)
            meRoutes(s)
            projectRoutes(s)
            runRoutes(s)
            releaseRoutes(s)
            sessionRoutes(s)
            confirmationRoutes(s)
            imageRoutes(s)
            adminRoutes(s)
            wsRoutes(s)
            route("{...}") {
                handle { throw notFound("No such API endpoint") }
            }
        }
        post("/mcp") {
            if (call.request.header(HttpHeaders.Origin) != null) {
                call.respond(HttpStatusCode.Forbidden, ErrorBody(ErrorDetail("bad_origin", "Browsers may not call the MCP endpoint")))
                return@post
            }
            val bearer = call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
            // Authentication (and the throttle for unknown bearers) completes before anything is answered or streamed; a
            // reverse proxy in front is fine (personal tokens arrive through FACTORY_PUBLIC_URL).
            if (bearer?.startsWith(dk.egernet.factory.mcp.McpAuthenticator.PREFIX) == true && !call.connection(cfg).secure) {
                // Sent in the clear, so it may have been read on the way; the next one must not be.
                call.respondText(
                    s.mcp.authError(McpAuth.Unauthorized(httpsRequired(cfg).message)), ContentType.Application.Json, HttpStatusCode.Forbidden,
                )
                return@post
            }
            val grant = when (val a = s.mcp.authenticate(bearer, call.remote(s))) {
                is McpAuth.Granted -> a.grant
                is McpAuth.Unauthorized -> {
                    call.respondText(s.mcp.authError(a), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                    return@post
                }
                is McpAuth.Throttled -> {
                    val wait = java.time.Duration.between(s.clock.instant(), a.until).toSeconds().coerceAtLeast(1)
                    call.response.header(HttpHeaders.RetryAfter, wait.toString())
                    call.respondText(s.mcp.authError(a), ContentType.Application.Json, HttpStatusCode.TooManyRequests)
                    return@post
                }
            }
            call.allowBody(MCP_BODY_MAX)
            val request = call.receiveText()
            val pending = call.async { s.mcp.handle(grant, request) }
            val early = withTimeoutOrNull(cfg.mcpStreamAfterMs) { pending.await() }
            val acceptsStream = call.request.header(HttpHeaders.Accept)?.contains("text/event-stream", ignoreCase = true) == true
            if (early != null || !acceptsStream) {
                val (status, body) = early ?: pending.await()
                if (body == null) call.respond(HttpStatusCode.fromValue(status), "")
                else call.respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(status))
                return@post
            }
            streamMcpAnswer(call, pending, McpServer.progressToken(request), cfg.mcpProgressEveryMs)
        }
        get("/mcp") { call.respond(HttpStatusCode.MethodNotAllowed, ErrorBody(ErrorDetail("method_not_allowed", "SSE streams are not supported"))) }
        delete("/mcp") { call.respond(HttpStatusCode.MethodNotAllowed, ErrorBody(ErrorDetail("method_not_allowed", "No MCP sessions to delete"))) }
        staticFrontend(cfg)
    }
}

/**
 * Answers a slow MCP call as an event stream (streamable HTTP transport): headers and a comment at once, so the client's
 * first-byte budget is met; every [everyMs] a `notifications/progress` for [token] (or a keep-alive comment without one),
 * which resets the client's idle timeout; finally the JSON-RPC response as one `message` event. A client that went away
 * only ends the writing: the call itself (and a sandbox command it started) is not affected.
 */
private suspend fun streamMcpAnswer(
    call: ApplicationCall, pending: kotlinx.coroutines.Deferred<Pair<Int, String?>>, token: JsonElement?, everyMs: Long,
) {
    call.response.header(HttpHeaders.CacheControl, "no-cache")
    call.respondTextWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
        try {
            write(": agern\n\n")
            flush()
            val started = System.nanoTime()
            var progress = 0L
            while (true) {
                val done = withTimeoutOrNull(everyMs) { pending.await() }
                if (done != null) {
                    done.second?.let { write("event: message\ndata: $it\n\n") }
                    flush()
                    break
                }
                if (token != null) {
                    progress = maxOf(progress + 1, (System.nanoTime() - started) / 1_000_000_000)
                    val note = buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "notifications/progress")
                        putJsonObject("params") {
                            put("progressToken", token)
                            put("progress", progress)
                            put("message", "Still running ($progress s)")
                        }
                    }
                    write("event: message\ndata: $note\n\n")
                } else {
                    write(": keep-alive\n\n")
                }
                flush()
            }
        } catch (e: java.io.IOException) {
            log.debug("MCP client went away during a streamed answer: {}", e.message)
        }
    }
}

// ------------------------------------------------------------------ auth

private fun Route.authRoutes(s: Services) {
    post("/auth/login") {
        if (!call.connection(s.cfg).secure) throw httpsRequired(s.cfg)
        val req = call.receive<LoginReq>()
        val username = req.username.trim()
        val from = AuditFrom(call.remote(s))
        val known = withContext(Dispatchers.IO) { s.users.byUsernameAnyCase(username) }
        // Counted before any password is checked, so tries at the same time cannot outnumber the limits.
        val res = s.loginThrottle.begin(username, call.remote(s), call.knownDevice(s, known?.id)).use { attempt ->
            attempt.refusedUntil?.let { until -> throw tooManyAttempts("Too many failed sign-in attempts. Try again after $until.", until) }
            val res = withContext(Dispatchers.IO) { s.auth.authenticate(username, req.password) }
            if (res == null) {
                s.twoFactorStore.audit(known?.id, username.take(64), "login_failed", null, from.remote)
                for (lock in attempt.failed()) {
                    s.twoFactorStore.audit(known?.id, username.take(64), "login_locked", "${lock.key} until ${lock.until}", from.remote)
                }
                delay(attempt.delay().toMillis())
                throw ApiException(HttpStatusCode.Unauthorized, "invalid_credentials", "Wrong username or password")
            }
            attempt.succeeded()
            res
        }
        val user = withContext(Dispatchers.IO) {
            s.users.signIn(res) { name -> s.cfg.admins.any { it.equals(name, ignoreCase = res.anyCase) } }
        }
        if (user == null) {
            s.twoFactorStore.audit(null, res.username, "login_refused", "another account has this name in other letter case", from.remote)
            throw forbidden("Another account has this name in other letter case. Ask an administrator.")
        }
        if (user.disabledAt != null) {
            s.twoFactorStore.audit(user.id, user.username, "login_refused", "the account is closed", from.remote)
            throw forbidden("This account is closed. Ask an administrator.")
        }
        val step = when {
            !s.cfg.twoFactorRequired -> {
                call.newSession(s, user, WebSessions.FULL)
                LoginStepDto(next = "done", user = user.toDto())
            }
            user.totpEnabled -> {
                call.newSession(s, user, "totp")
                LoginStepDto(next = "totp")
            }
            else -> {
                call.newSession(s, user, "enroll")
                s.twoFactor.startEnrolment(user)
            }
        }
        call.respond(step)
    }
    post("/auth/totp") {
        val user = call.requirePending(s, "totp")
        val req = call.receive<CodeReq>()
        val key = req.deviceKey?.let(KnownDevices.Key::of)
        val bucket = call.knownDevice(s, user.id)?.let { "device:${user.id}:$it" }
        withContext(Dispatchers.IO) { s.twoFactor.verify(user, req.code, call.auditFrom(s), bucket) }
        call.newSession(s, user, WebSessions.FULL, secondFactor = true)
        key?.let { call.rememberDevice(s, user, it) }
        call.respond(LoginStepDto(next = "done", user = s.users.byId(user.id)!!.toDto()))
    }
    post("/auth/totp/enroll") {
        val user = call.requirePending(s, "enroll")
        val req = call.receive<CodeReq>()
        val key = req.deviceKey?.let(KnownDevices.Key::of)
        val codes = withContext(Dispatchers.IO) { s.twoFactor.confirmEnrolment(user, req.code, call.auditFrom(s)) }
        call.newSession(s, user, WebSessions.FULL, secondFactor = true)
        key?.let { call.rememberDevice(s, user, it) }
        call.respond(LoginStepDto(next = "done", user = s.users.byId(user.id)!!.toDto(), recoveryCodes = codes))
    }
    // Proves the second factor again in a full session (docs/ARCHITECTURE.md §4 "Step-up"); the session keeps its id.
    post("/auth/step-up") {
        val (ws, user) = call.requireSession(s)
        val req = call.receive<CodeReq>()
        if (s.cfg.twoFactorRequired) {
            withContext(Dispatchers.IO) { s.twoFactor.verify(user, req.code, call.auditFrom(s), "session:${ws.id}") }
            s.webSessions.secondFactorProved(ws.id)
            call.audit(s, user, "step_up")
        }
        call.respond(HttpStatusCode.NoContent)
    }
    // What a browser needs before it can sign its requests (docs/ARCHITECTURE.md §4 "Known computers").
    get("/auth/device") {
        val (ws, user) = call.requireSession(s)
        val known = !s.cfg.twoFactorRequired || s.knownDevices.find(user.id, call.request.queryParameters["key"]) != null
        call.respond(dk.egernet.factory.DeviceStateDto(ws.id.toString(), s.clock.instant().toEpochMilli(), known))
    }
    // Makes this computer known. The code also counts as a step-up: it was typed just now, in this session.
    post("/auth/device") {
        val (ws, user) = call.requireSession(s)
        val req = call.receive<CodeReq>()
        val key = KnownDevices.Key.of(req.deviceKey ?: throw badRequest("deviceKey is required"))
        if (s.cfg.twoFactorRequired) {
            withContext(Dispatchers.IO) { s.twoFactor.verify(user, req.code, call.auditFrom(s), "session:${ws.id}") }
            s.webSessions.secondFactorProved(ws.id)
            call.rememberDevice(s, user, key)
        }
        call.respond(HttpStatusCode.NoContent)
    }
    post("/auth/logout") {
        call.webSession(s)?.let { (ws, u) ->
            s.webSessions.end(ws.id)
            if (ws.stage == WebSessions.FULL) call.audit(s, u, "logout")
        }
        call.setCookie(s.cfg, sessionCookie(s.cfg), "", 0)
        call.respond(HttpStatusCode.NoContent)
    }
}

/** Ends the caller's other sessions and forgets their other computers after a change of how they sign in. */
private fun ApplicationCall.endOtherSessions(s: Services, why: String) {
    val (ws, u) = requireSession(s)
    val n = s.webSessions.endAll(u.id, keep = ws.id)
    if (n > 0) audit(s, u, "sessions_ended", "$n other(s): $why")
    forgetDevices(s, u, why, keep = attributes.getOrNull(DeviceOfCall)?.keyId)
}

private fun ApplicationCall.forgetDevices(s: Services, u: UserRecord, why: String, keep: String? = null) {
    val n = s.knownDevices.removeAll(u.id, keep)
    if (n > 0) audit(s, u, "device_removed", "$n: $why")
}

private fun Route.webSessionRoutes(s: Services) {
    get("/me/sessions") {
        val (ws, u) = call.requireSession(s)
        call.respond(s.webSessions.list(u.id).map { it.toDto(ws.id) })
    }
    delete("/me/sessions/{id}") {
        val (ws, u) = call.requireSession(s)
        val target = s.webSessions.list(u.id).firstOrNull { it.id == uuidParam("id") } ?: throw notFound("Session not found")
        s.webSessions.end(target.id)
        call.audit(s, u, "session_ended", "session ${target.id}")
        if (target.id == ws.id) call.setCookie(s.cfg, sessionCookie(s.cfg), "", 0)
        call.respond(HttpStatusCode.NoContent)
    }
    // Sign out everywhere, here too.
    delete("/me/sessions") {
        val (_, u) = call.requireSession(s)
        val n = s.webSessions.endAll(u.id)
        call.audit(s, u, "sessions_ended", "$n: signed out everywhere")
        call.forgetDevices(s, u, "signed out everywhere")
        call.setCookie(s.cfg, sessionCookie(s.cfg), "", 0)
        call.respond(HttpStatusCode.NoContent)
    }
    get("/me/devices") {
        val u = call.requireUser(s)
        val key = call.request.queryParameters["key"]
        call.respond(s.knownDevices.list(u.id).map { it.toDto(s, key) })
    }
    delete("/me/devices/{id}") {
        val u = call.requireUser(s)
        val d = s.knownDevices.remove(u.id, uuidParam("id")) ?: throw notFound("Computer not found")
        call.audit(s, u, "device_removed", d.userAgent?.take(200))
        call.respond(HttpStatusCode.NoContent)
    }
    // A new authenticator app: the old one works until the new one's code is confirmed.
    post("/me/two-factor") {
        val u = call.requireStepUp(s)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(withContext(Dispatchers.IO) { s.twoFactor.startEnrolment(u) })
    }
    post("/me/two-factor/confirm") {
        val u = call.requireStepUp(s)
        val req = call.receive<CodeReq>()
        val bucket = "session:${call.requireSession(s).first.id}"
        val codes = withContext(Dispatchers.IO) { s.twoFactor.confirmEnrolment(u, req.code, call.auditFrom(s), bucket) }
        call.endOtherSessions(s, "new second factor")
        call.respond(RecoveryCodesDto(codes))
    }
}

/** At most this many personal MCP tokens that are not revoked, per user. */
private const val MAX_MCP_TOKENS = 50

/** Rows per page of the audit log. */
private const val AUDIT_PAGE = 100

/** The largest `POST /mcp` body, read only after the token was accepted. */
private const val MCP_BODY_MAX = 8L * 1024 * 1024

private fun Route.meRoutes(s: Services) {
    val cfg = s.cfg
    get("/me") { call.respond(call.requireUser(s).toDto()) }
    webSessionRoutes(s)
    put("/me/claude-credential") {
        val u = call.requireStepUp(s)
        val req = call.receive<ClaudeCredReq>()
        if (req.kind !in setOf("oauth_token", "api_key")) throw badRequest("kind must be oauth_token or api_key")
        val v = req.value.trim()
        if (v.isEmpty() || v.length > 4096 || v.any { it.isWhitespace() }) throw unprocessable("The credential looks malformed")
        s.users.setClaude(u.id, req.kind, s.box.encrypt(v, u.username))
        call.audit(s, u, "claude_credential_set", req.kind)
        s.bus.emitFeed(FeedItem.Usage(u.id))
        call.respond(s.users.byId(u.id)!!.toDto())
    }
    delete("/me/claude-credential") {
        val u = call.requireStepUp(s)
        s.users.setClaude(u.id, null, null)
        call.audit(s, u, "claude_credential_removed")
        s.bus.emitFeed(FeedItem.Usage(u.id))
        call.respond(s.users.byId(u.id)!!.toDto())
    }
    // The caller's own Claude usage; there is deliberately no way to name another user (also not for admins).
    get("/me/usage") { call.respond(s.usage.usage(call.requireUser(s))) }
    put("/me/github-token") {
        val u = call.requireStepUp(s)
        val token = call.receive<GithubTokenReq>().token.trim()
        if (token.isEmpty() || token.length > 1024 || token.any { it.isWhitespace() }) throw unprocessable("The token looks malformed", "github_token_invalid")
        val gh = try {
            withContext(Dispatchers.IO) { s.github.client(token).currentUser() }
        } catch (e: GitHubException) {
            throw unprocessable("GitHub rejected the token (${e.status})", "github_token_invalid")
        } catch (e: Exception) {
            throw unprocessable("Could not verify the token with GitHub: ${e.javaClass.simpleName}", "github_token_invalid")
        }
        s.users.setGithub(u.id, gh.login, s.box.encrypt(token, u.username), dk.egernet.factory.github.githubTokenKind(token, gh.scopes), gh.scopes)
        s.access.invalidate(u.id)
        call.audit(s, u, "github_token_set", "GitHub user ${gh.login}")
        call.respond(s.users.byId(u.id)!!.toDto())
    }
    delete("/me/github-token") {
        val u = call.requireStepUp(s)
        s.users.setGithub(u.id, null, null)
        call.audit(s, u, "github_token_removed")
        s.access.invalidate(u.id)
        call.respond(s.users.byId(u.id)!!.toDto())
    }
    // The image provider (docs/ARCHITECTURE.md §6 "Generated images"): validated with the provider before it is stored.
    put("/me/image-provider") {
        val u = call.requireUser(s)
        val req = call.receive<ImageProviderReq>()
        val saved = s.images.save(u, req.provider, req.model, req.apiKey)
        call.audit(s, u, "image_provider_set", req.provider.take(60))
        call.respond(saved.toDto())
    }
    delete("/me/image-provider") {
        val u = call.requireUser(s)
        val saved = s.images.remove(u)
        call.audit(s, u, "image_provider_removed")
        call.respond(saved.toDto())
    }
    // The Codex device login (docs/ARCHITECTURE.md §4 "Codex login"): the URL and code go only to their owner.
    post("/me/image-provider/codex/login") {
        val u = call.requireUser(s)
        val logins = s.codexLogins ?: throw conflict(dk.egernet.factory.images.CodexImageProvider.UNAVAILABLE, "image_provider_unavailable_here")
        call.respond(logins.start(u.id))
    }
    get("/me/image-provider/codex/login") {
        val u = call.requireUser(s)
        val logins = s.codexLogins ?: throw conflict(dk.egernet.factory.images.CodexImageProvider.UNAVAILABLE, "image_provider_unavailable_here")
        call.respond(logins.status(u.id))
    }
    delete("/me/image-provider/codex/login") {
        val u = call.requireUser(s)
        val logins = s.codexLogins ?: throw conflict(dk.egernet.factory.images.CodexImageProvider.UNAVAILABLE, "image_provider_unavailable_here")
        logins.cancel(u.id)
        call.respond(logins.status(u.id))
    }
    get("/me/preferences") { call.respond(s.preferences.dto(call.requireUser(s).id)) }
    put("/me/preferences") {
        val u = call.requireUser(s)
        call.respond(s.preferences.put(u.id, call.receive<dk.egernet.factory.PreferenceOverridesDto>()))
    }
    // Personal MCP tokens (docs/ARCHITECTURE.md §7 "Personal tokens"): the secret appears only in the create answer.
    get("/me/mcp-tokens") {
        val u = call.requireUser(s)
        call.respond(s.mcpTokens.listForUser(u.id).map { it.toDto(s.clock.instant()) })
    }
    post("/me/mcp-tokens") {
        val u = call.requireStepUp(s)
        val req = call.receive<dk.egernet.factory.CreateMcpTokenReq>()
        val name = req.name.trim()
        if (name.isEmpty() || name.length > 60 || name.any { it.isISOControl() }) {
            throw badRequest("name must be 1 to 60 characters without control characters")
        }
        val expiresInDays = req.expiresInDays?.takeIf { it in 1..366 } ?: throw badRequest("expiresInDays is required: between 1 and 366")
        val given = requireSafeSegment(req.repo.trim(), "repository name")
        val repo = withContext(Dispatchers.IO) { s.access.requireVisible(u, given); s.access.canonicalRepo(u, given) }
        if (s.mcpTokens.countActive(u.id) >= MAX_MCP_TOKENS) {
            throw conflict("You have $MAX_MCP_TOKENS tokens; revoke one first", "too_many_mcp_tokens")
        }
        if (s.mcpTokens.nameTaken(u.id, repo, name)) {
            throw conflict("You already have a token named \"$name\" for $repo", "mcp_token_name_taken")
        }
        val secret = dk.egernet.factory.mcp.McpAuthenticator.newToken()
        val now = s.clock.instant()
        val rec = s.mcpTokens.create(
            u.id, repo, name, Tokens.sha256Hex(secret), now, now.plus(java.time.Duration.ofDays(expiresInDays.toLong())), req.mayStartWork,
        )
        call.audit(s, u, "mcp_token_created", "\"$name\" for $repo, expires ${rec.expiresAt}${if (req.mayStartWork) ", may start work" else ""}")
        log.info("User {} created personal MCP token {} (\"{}\") for {}", u.username, rec.id, name, repo)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            dk.egernet.factory.CreatedMcpTokenDto(
                rec.toDto(now), secret, cfg.publicUrl.trimEnd('/') + "/mcp",
                dk.egernet.factory.mcp.McpIdentity.serverName(cfg.publicUrl, repo),
            ),
        )
    }
    delete("/me/mcp-tokens/{id}") {
        val u = call.requireUser(s)
        val rec = s.mcpTokens.revoke(uuidParam("id"), s.clock.instant(), userId = u.id) ?: throw notFound("Token not found")
        call.audit(s, u, "mcp_token_revoked", "\"${rec.name}\" for ${rec.repo}")
        log.info("User {} revoked personal MCP token {} (\"{}\")", u.username, rec.id, rec.name)
        call.respond(s.mcpTokens.listForUser(u.id).map { it.toDto(s.clock.instant()) })
    }
    post("/me/recovery-codes") {
        val u = call.requireUser(s)
        val req = call.receive<CodeReq>()
        val codes = withContext(Dispatchers.IO) { s.twoFactor.regenerateRecoveryCodes(u, req.code, call.auditFrom(s), "session:${call.requireSession(s).first.id}") }
        call.endOtherSessions(s, "new recovery codes")
        call.respond(RecoveryCodesDto(codes))
    }
}

// ------------------------------------------------------------------ projects, issues, runs

/** The project in the route as GitHub spells it ([dk.egernet.factory.github.Access.canonicalRepo]); for a full session only. */
private suspend fun RoutingContext.repoParam(s: Services): String {
    val user = call.requireUser(s)
    val given = requireSafeSegment(call.parameters["repo"] ?: "", "repository name")
    return withContext(Dispatchers.IO) { s.access.canonicalRepo(user, given) }
}
private fun RoutingContext.uuidParam(name: String): UUID =
    call.parameters[name]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw notFound("Not found")

/** A blocker's 1-based number in a route; 0 for anything else, which the orchestrator refuses as `blocker_not_found` in its turn. */
private fun RoutingContext.blockerParam(): Int = call.parameters["n"]?.toIntOrNull() ?: 0

private fun Route.projectRoutes(s: Services) {
    get("/projects") { call.respond(s.factory.listProjects(call.requireUser(s))) }
    // New project (docs/ARCHITECTURE.md §8 "New project"): not under /projects/, where it would shadow a repository's name.
    get("/project-options") { call.respond(s.factory.newProjectOptions(call.requireUser(s))) }
    post("/projects") {
        val u = call.requireUser(s)
        val req = call.receive<dk.egernet.factory.CreateProjectReq>()
        val created = s.factory.createProject(u, req)
        call.audit(s, u, "project_created", created.auditDetail)
        log.info("User {} created the repository {}", u.username, created.auditDetail)
        call.respond(HttpStatusCode.Created, created.project)
    }
    get("/projects/{repo}") { call.respond(s.factory.getProject(call.requireUser(s), repoParam(s))) }
    get("/projects/{repo}/issues") {
        val u = call.requireUser(s)
        call.respond(s.factory.listIssues(u, repoParam(s), call.request.queryParameters["state"] ?: "open"))
    }
    get("/projects/{repo}/issues/{number}") {
        val u = call.requireUser(s)
        val n = call.parameters["number"]?.toIntOrNull() ?: throw notFound("Issue not found")
        call.respond(s.factory.getIssue(u, repoParam(s), n))
    }
    post("/projects/{repo}/issues") {
        val u = call.requireUser(s)
        val req = call.receive<CreateIssueReq>()
        call.respond(HttpStatusCode.Created, s.factory.createIssue(u, repoParam(s), req.title, req.body, req.kind))
    }
    get("/projects/{repo}/runs") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        withContext(Dispatchers.IO) { s.access.requireVisible(u, repo) }
        call.respond(s.factory.listRuns(u, repo, activeOnly = false))
    }
    // Member labels of a workspace project (docs/ARCHITECTURE.md §5 "Member labels"), with the caller's own token.
    post("/projects/{repo}/workspace/labels") {
        call.respond(s.factory.createMemberLabels(call.requireUser(s), repoParam(s)))
    }
    post("/projects/{repo}/runs") {
        val u = call.requireUser(s)
        val req = call.receive<CreateRunReq>()
        call.respond(HttpStatusCode.Created, s.factory.startRun(u, repoParam(s), req.issueNumber, null))
    }
    // A review run of a pull request a person opened on GitHub (docs/ARCHITECTURE.md §6 "Review runs").
    post("/projects/{repo}/review-runs") {
        val u = call.requireUser(s)
        val req = call.receive<CreateReviewRunReq>()
        call.respond(HttpStatusCode.Created, s.factory.startReviewRun(u, repoParam(s), req.prNumber, null))
    }
    // Sandbox definition and its approval (docs/ARCHITECTURE.md §5 "Sandboxes", §8).
    get("/projects/{repo}/sandbox") { call.respond(s.sandboxes.status(call.requireUser(s), repoParam(s))) }
    post("/projects/{repo}/sandbox/approval") {
        val u = call.requireStepUp(s)
        val repo = repoParam(s)
        val req = call.receive<ApproveSandboxReq>()
        if (!Regex("^[0-9a-fA-F]{64}$").matches(req.sha256.trim())) throw badRequest("sha256 must be 64 hex digits")
        val status = s.sandboxes.approve(u, repo, req.sha256)
        call.audit(s, u, "sandbox_approved", "$repo, definition ${req.sha256.trim().take(64)}")
        call.respond(status)
    }
    delete("/projects/{repo}/sandbox/approval") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val status = s.sandboxes.revoke(u, repo)
        call.audit(s, u, "sandbox_revoked", repo)
        call.respond(status)
    }
    // Deploy targets, their approval and the project's key (docs/DEPLOY.md, docs/ARCHITECTURE.md §8).
    get("/projects/{repo}/deploy") { call.respond(s.deploys.status(call.requireUser(s), repoParam(s))) }
    post("/projects/{repo}/deploy/approval") {
        val u = call.requireStepUp(s)
        val repo = repoParam(s)
        val req = call.receive<ApproveSandboxReq>()
        if (!Regex("^[0-9a-fA-F]{64}$").matches(req.sha256.trim())) throw badRequest("sha256 must be 64 hex digits")
        val status = s.deploys.approve(u, repo, req.sha256)
        call.audit(s, u, "deploy_approved", "$repo, definition ${req.sha256.trim().take(64)}")
        call.respond(status)
    }
    delete("/projects/{repo}/deploy/approval") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val status = s.deploys.revoke(u, repo)
        call.audit(s, u, "deploy_revoked", repo)
        call.respond(status)
    }
    post("/projects/{repo}/deploy/key") {
        val u = call.requireStepUp(s)
        val repo = repoParam(s)
        val status = s.deploys.generateKey(u, repo)
        call.audit(s, u, "deploy_key_created", repo)
        call.respond(status)
    }
    post("/projects/{repo}/deploy/key/rotate") {
        val u = call.requireStepUp(s)
        val repo = repoParam(s)
        val status = s.deploys.rotateKey(u, repo)
        call.audit(s, u, "deploy_key_rotated", repo)
        call.respond(status)
    }
    post("/projects/{repo}/deploy/targets/{name}/check") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val name = call.parameters["name"].orEmpty()
        call.respond(s.deploys.check(u, repo, name))
    }
    // The sandbox VM, its approval, check and lease (docs/SANDBOX-VMS.md, docs/ARCHITECTURE.md §8).
    get("/projects/{repo}/sandbox-vm") { call.respond(s.sandboxVms.status(call.requireUser(s), repoParam(s))) }
    post("/projects/{repo}/sandbox-vm/approval") {
        val u = call.requireStepUp(s)
        val repo = repoParam(s)
        val req = call.receive<ApproveSandboxReq>()
        if (!Regex("^[0-9a-fA-F]{64}$").matches(req.sha256.trim())) throw badRequest("sha256 must be 64 hex digits")
        val status = s.sandboxVms.approve(u, repo, req.sha256)
        call.audit(s, u, "sandbox_vm_approved", "$repo, definition ${req.sha256.trim().take(64)}")
        call.respond(status)
    }
    delete("/projects/{repo}/sandbox-vm/approval") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val status = s.sandboxVms.revoke(u, repo)
        call.audit(s, u, "sandbox_vm_revoked", repo)
        call.respond(status)
    }
    post("/projects/{repo}/sandbox-vm/check") { call.respond(s.sandboxVms.check(call.requireUser(s), repoParam(s))) }
    delete("/projects/{repo}/sandbox-vm/lease") { call.respond(s.sandboxVms.forceRelease(call.requireUser(s), repoParam(s))) }
    projectFileRoutes(s)
    // Project icons (docs/ARCHITECTURE.md §8 "Project icons"): admins set them, everyone who sees the repo sees them.
    put("/projects/{repo}/icon") {
        val u = call.requireAdmin(s)
        val repo = repoParam(s)
        call.respond(
            s.factory.setProjectIcon(u, repo) {
                val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
                if (declared != null && declared > ProjectIcons.MAX_BYTES) throw ProjectIcons.tooLarge()
                // Enforced while streaming: never more than the limit is buffered.
                call.receiveUploadBytes(ProjectIcons.MAX_BYTES) ?: throw ProjectIcons.tooLarge()
            },
        )
    }
    // A one-time copy of an image file on the repository's default branch, read with the admin's own token.
    post("/projects/{repo}/icon/from-repository") {
        val u = call.requireAdmin(s)
        val repo = repoParam(s)
        val req = call.receive<IconFromRepositoryReq>()
        call.respond(s.factory.setProjectIconFromRepository(u, repo, req.path))
    }
    // Project settings (docs/ARCHITECTURE.md §6 "Merge policy"): admins set them, everyone who sees the repo sees them.
    put("/projects/{repo}/settings") {
        val u = call.requireAdminStepUp(s)
        val repo = repoParam(s)
        val req = call.receive<ProjectSettingsReq>()
        val saved = s.factory.setProjectSettings(u, repo, req)
        call.audit(s, u, "project_settings_changed", "$repo: ${AppJson.encodeToString(ProjectSettingsReq.serializer(), req)}")
        call.respond(saved)
    }
    delete("/projects/{repo}/icon") {
        val u = call.requireAdmin(s)
        call.respond(s.factory.deleteProjectIcon(u, repoParam(s)))
    }
    get("/projects/{repo}/icon") {
        val u = call.requireUser(s)
        val m = s.factory.visibleProjectIcon(u, repoParam(s))
        val bytes = s.factory.projectIconData(m.repo)
        // Only the four raster types and validated SVGs are ever served; an SVG gets a CSP without any network access.
        if (bytes == null || m.mediaType !in ProjectIcons.STORED_TYPES) throw notFound("Icon not found")
        call.respondStoredFile(
            bytes, m.mediaType, "inline", "${m.repo}-icon.${ProjectIcons.extension(m.mediaType)}",
            csp = if (m.mediaType == SvgIcons.MEDIA_TYPE) ProjectIcons.SVG_CSP else STORED_FILE_CSP,
        )
    }
}

// ------------------------------------------------------------------ project files (docs/ARCHITECTURE.md §5 "Project files", §8)

private fun Route.projectFileRoutes(s: Services) {
    val pf = s.projectFiles
    get("/projects/{repo}/files") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        call.respond(withContext(Dispatchers.IO) { pf.list(u, repo) })
    }
    post("/projects/{repo}/file-uploads") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        // Visibility and rights before the body is read.
        withContext(Dispatchers.IO) { pf.requireManager(u, repo) }
        val req = call.receive<dk.egernet.factory.CreateProjectFileUploadReq>()
        val (dto, created) = withContext(Dispatchers.IO) { pf.createUpload(u, repo, req.name, req.size, req.sha256, req.note) }
        call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, dto)
    }
    get("/projects/{repo}/file-uploads/{id}") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        call.respond(withContext(Dispatchers.IO) { pf.upload(u, repo, id) })
    }
    put("/projects/{repo}/file-uploads/{id}") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        val offset = call.request.queryParameters["offset"]?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw badRequest("offset must be the number of bytes the upload has received")
        withContext(Dispatchers.IO) { pf.requireManager(u, repo) }
        // Streamed straight to the part file through a fixed buffer; never the whole body in memory.
        val body = call.receiveUploadStream()
        call.respond(withContext(Dispatchers.IO) { body.use { pf.append(u, repo, id, offset, it) } })
    }
    post("/projects/{repo}/file-uploads/{id}/complete") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        call.respond(withContext(Dispatchers.IO) { pf.complete(u, repo, id, call.remote(s)) })
    }
    delete("/projects/{repo}/file-uploads/{id}") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        withContext(Dispatchers.IO) { pf.discard(u, repo, id) }
        call.respond(HttpStatusCode.NoContent)
    }
    put("/projects/{repo}/files/{id}") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        withContext(Dispatchers.IO) { pf.requireManager(u, repo) }
        val req = call.receive<dk.egernet.factory.UpdateProjectFileReq>()
        call.respond(withContext(Dispatchers.IO) { pf.update(u, repo, id, req.note, req.downloadable, call.remote(s)) })
    }
    delete("/projects/{repo}/files/{id}") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        withContext(Dispatchers.IO) { pf.delete(u, repo, id, call.remote(s)) }
        call.respond(HttpStatusCode.NoContent)
    }
    // The only route that returns a project file's bytes: an opaque download, streamed from disk. The web UI sends a form.
    suspend fun RoutingContext.download() {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val id = uuidParam("id")
        val (f, input) = withContext(Dispatchers.IO) { pf.openForDownload(u, repo, id, call.remote(s)) }
        input.use { ins ->
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.response.header("Content-Security-Policy", STORED_FILE_CSP)
            call.response.header(HttpHeaders.ContentDisposition, contentDisposition("attachment", f.name.substringAfterLast('/')))
            call.respondOutputStream(ContentType.Application.OctetStream, HttpStatusCode.OK, f.size) {
                dk.egernet.factory.files.ProjectFiles.copy(ins, this)
            }
        }
    }
    get("/projects/{repo}/files/{id}/content") { download() }
    post("/projects/{repo}/files/{id}/content") { download() }
    put("/projects/{repo}/file-managers") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        withContext(Dispatchers.IO) { pf.requireVisible(u, repo) }
        if (!u.isAdmin) throw forbidden("Only admins can choose who manages a project's files")
        val req = call.receive<dk.egernet.factory.ProjectFileManagersReq>()
        call.respond(withContext(Dispatchers.IO) { pf.setManagers(u, repo, req.usernames, call.remote(s)) })
    }
}

private fun Route.runRoutes(s: Services) {
    get("/runs") {
        val u = call.requireUser(s)
        val q = call.request.queryParameters
        val statuses = q.getAll("status")?.flatMap { it.split(',') }?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        statuses?.firstOrNull { it !in RunStatus.ALL }?.let { throw badRequest("Unknown run status '$it'") }
        call.respond(s.factory.listRuns(u, null, q["active"] == "true", statuses?.takeIf { it.isNotEmpty() }))
    }
    // Checks the run's pull request on GitHub first (throttled), so an outside merge or close shows at once.
    get("/runs/{id}") {
        val u = call.requireUser(s)
        call.respond(s.factory.getRun(u, uuidParam("id")))
    }
    // Time and cost of the run (docs/ARCHITECTURE.md §6 "Time and cost"): visible to whoever may see the run.
    get("/runs/{id}/totals") {
        val u = call.requireUser(s)
        val run = s.factory.visibleRun(u, uuidParam("id"))
        val totals = withContext(Dispatchers.IO) {
            val rows = s.totals.run(run.id)
            val r = rows.runs.firstOrNull() ?: throw notFound("Run not found")
            Totals.forRun(r, rows.sessions, s.clock.instant())
        }
        call.respond(totals)
    }
    // A stage screenshot (docs/ARCHITECTURE.md §6 "Screenshots"): visible to whoever may see the run.
    get("/runs/{id}/screenshots/{sid}") {
        val u = call.requireUser(s)
        val run = s.factory.visibleRun(u, uuidParam("id"))
        val sid = uuidParam("sid")
        val m = withContext(Dispatchers.IO) { s.screenshotStore.get(sid) }?.takeIf { it.runId == run.id }
            ?: throw notFound("Screenshot not found")
        val (bytes, role) = withContext(Dispatchers.IO) { s.screenshotStore.data(m.id) to s.runs.stage(m.stageId)?.role }
        if (bytes == null || m.mediaType !in INLINE_IMAGE_TYPES) throw notFound("Screenshot not found")
        val name = "screenshot-${role ?: "stage"}-${m.id.toString().take(8)}.${dk.egernet.factory.agent.Screenshots.extension(m.mediaType)}"
        call.respondStoredFile(bytes, m.mediaType, "inline", name)
    }
    // Owner only; the optional body chooses the issue's fate (docs/ARCHITECTURE.md §6 "Partial delivery").
    post("/runs/{id}/approve") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.approveReq()
        val run = s.factory.approveRun(u, id, req.closeIssue, req.headSha, req.base, fresh = call.secondFactorFresh(s))
        call.audit(s, u, "run_approved", "run $id in ${run.repo}: ${run.status}")
        call.respond(run)
    }
    // The owner marks a run that needs a human as a partial delivery (the issue stays open) or a complete one.
    put("/runs/{id}/partial") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<dk.egernet.factory.PartialReq>()
        call.respond(s.factory.setRunPartial(u, id, req.partial))
    }
    // Escalation blockers (docs/ARCHITECTURE.md §6 "Escalation blockers"): owner only, while the run needs a human.
    put("/runs/{id}/blockers/{n}") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val n = blockerParam()
        val req = call.receive<dk.egernet.factory.BlockerReq>()
        call.respond(s.factory.setRunBlocker(u, id, n, req.state, req.note))
    }
    post("/runs/{id}/blockers/{n}/check") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val n = blockerParam()
        call.respond(HttpStatusCode.Accepted, s.factory.startRunBlockerCheck(u, id, n))
    }
    delete("/runs/{id}/blockers/{n}/check") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val n = blockerParam()
        call.respond(s.factory.stopRunBlockerCheck(u, id, n))
    }
    // "Update from base branch" (docs/ARCHITECTURE.md §6 "Retrying a run", "Update and merge"): owner only.
    post("/runs/{id}/update") { call.respond(s.factory.updateRun(call.requireUser(s), uuidParam("id"))) }
    // "Try it on the sandbox VM" (docs/SANDBOX-VMS.md "Preview"): the run's owner or an admin.
    post("/runs/{id}/sandbox-vm/preview") { call.respond(s.runs.toDto(s.sandboxVms.startPreview(call.requireUser(s), uuidParam("id")))) }
    delete("/runs/{id}/sandbox-vm/preview") { call.respond(s.runs.toDto(s.sandboxVms.releasePreview(call.requireUser(s), uuidParam("id")))) }
    // "Merge anyway" despite checks that have not passed (docs/ARCHITECTURE.md §6 "Checks before a merge"): owner only.
    post("/runs/{id}/merge-anyway") {
        val u = call.requireStepUp(s)
        val id = uuidParam("id")
        val req = call.receive<MergeAnywayReq>()
        val run = s.factory.mergeAnywayRun(u, id, req.headSha)
        call.audit(s, u, "run_merged_anyway", "run $id in ${run.repo}, commit ${req.headSha.take(64)}")
        call.respond(run)
    }
    // Workflow files a push waits for (docs/ARCHITECTURE.md §6 "Workflow files"): owner only; allowing them asks for the second factor.
    get("/runs/{id}/workflow-review") { call.respond(s.factory.workflowReview(call.requireUser(s), uuidParam("id"))) }
    post("/runs/{id}/workflow-review/approve") {
        val u = call.requireStepUp(s)
        val id = uuidParam("id")
        val req = call.receive<dk.egernet.factory.RunWorkflowReviewReq>()
        val run = s.factory.decideWorkflows(u, id, req.key, allow = true)
        call.audit(s, u, "run_workflows_allowed", "run $id in ${run.repo}, files ${req.key.take(64)}")
        call.respond(run)
    }
    post("/runs/{id}/workflow-review/reject") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<dk.egernet.factory.RunWorkflowReviewReq>()
        val run = s.factory.decideWorkflows(u, id, req.key, allow = false)
        call.audit(s, u, "run_workflows_rejected", "run $id in ${run.repo}, files ${req.key.take(64)}")
        call.respond(run)
    }
    post("/runs/{id}/cancel") { call.respond(s.factory.cancelRun(call.requireUser(s), uuidParam("id"))) }
    // A run waiting for the network (docs/ARCHITECTURE.md §6 "Transient failures").
    post("/runs/{id}/network/retry") { call.respond(s.factory.retryRunNow(call.requireUser(s), uuidParam("id"))) }
    post("/runs/{id}/network/give-up") { call.respond(s.factory.giveUpRun(call.requireUser(s), uuidParam("id"))) }
    // The conversation while a run needs a human (docs/ARCHITECTURE.md §6 "Conversation at needs human").
    post("/runs/{id}/conversation") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<TalkReq>()
        call.respond(HttpStatusCode.Accepted, s.factory.talkToRun(u, id, req.text))
    }
    post("/runs/{id}/review") { call.respond(s.factory.reviewRun(call.requireUser(s), uuidParam("id"))) }
    // Retrying a failed run (docs/ARCHITECTURE.md §6 "Retrying a run"): options for anyone who can see it, retry owner only.
    get("/runs/{id}/retry") { call.respond(s.factory.retryOptions(call.requireUser(s), uuidParam("id"))) }
    post("/runs/{id}/retry") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val mode = call.retryReq().mode
        val run = s.factory.retryRun(u, id, mode, fresh = call.secondFactorFresh(s))
        if (FactoryService.mayMerge(mode)) call.audit(s, u, "run_updated_and_merged", "run $id in ${run.repo}: ${run.status}")
        call.respond(run)
    }
}

// ------------------------------------------------------------------ releases (docs/ARCHITECTURE.md §6 "Releases")

/**
 * A release as [u] may see it (docs/ARCHITECTURE.md §6 "Several repositories"): the pull request details of a member
 * repository [u] cannot read are left out.
 */
private suspend fun Services.releaseDto(u: dk.egernet.factory.db.UserRecord, r: dk.egernet.factory.db.ReleaseRecord): dk.egernet.factory.ReleaseDto =
    withPolicy(r.toDto()).let { d -> if (d.repositories.isEmpty()) d else withContext(Dispatchers.IO) { d.forViewer { access.canSee(u, it) } } }

/**
 * [d] with its project's current merge policy (docs/ARCHITECTURE.md §6 "Merge policy"), the tag's web page and, for a
 * release that is neither released nor cancelled, the tag the current settings would create (§6 "Tag and GitHub release").
 */
private suspend fun Services.withPolicy(d: dk.egernet.factory.ReleaseDto): dk.egernet.factory.ReleaseDto {
    val settings = withContext(Dispatchers.IO) { projectSettings.get(d.repo) }
    val finished = d.status == dk.egernet.factory.ReleaseStatus.RELEASED || d.status == dk.egernet.factory.ReleaseStatus.CANCELLED
    return d.copy(
        mergePolicy = settings.mergePolicy,
        plannedTag = if (finished) null else dk.egernet.factory.FactoryService.plannedTag(settings, d.name),
        tag = d.tag?.copy(url = github.tagUrl(cfg.githubOrg, d.repo, d.tag.name)),
    )
}

private fun Route.releaseRoutes(s: Services) {
    get("/projects/{repo}/releases") {
        val u = call.requireUser(s)
        call.respond(s.releases.list(u, repoParam(s)).map { s.releaseDto(u, it) })
    }
    post("/projects/{repo}/releases") {
        val u = call.requireUser(s)
        val req = call.receive<CreateReleaseReq>()
        call.respond(HttpStatusCode.Created, s.releaseDto(u, s.releases.create(u, repoParam(s), req.name, req.description, req.mode)))
    }
    post("/projects/{repo}/releases/assign") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val req = call.receive<AssignReq>()
        val releaseId = req.releaseId?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: throw badRequest("releaseId is not a valid id") }
        s.releases.assign(u, repo, req.issueNumbers, releaseId, req.pullNumbers)
        call.respond(s.releases.list(u, repo).map { s.releaseDto(u, it) })
    }
    get("/releases/{id}") {
        val u = call.requireUser(s)
        val r = s.releases.visible(u, uuidParam("id"))
        // Its external pull requests are refreshed in the background (throttled); a change arrives as a feed frame.
        s.releasePulls.refreshLater(r.id)
        call.respond(s.releaseDto(u, r))
    }
    // Time and cost of the release, in total and per issue (docs/ARCHITECTURE.md §6 "Time and cost"): visible to whoever
    // may see the release; an aggregate of numbers only, so member repositories are not filtered out.
    get("/releases/{id}/totals") {
        val u = call.requireUser(s)
        val release = s.releases.visible(u, uuidParam("id"))
        val totals = withContext(Dispatchers.IO) {
            val rows = s.totals.release(release.id)
            Totals.forRelease(release, rows.runs, rows.sessions, s.clock.instant())
        }
        call.respond(totals)
    }
    get("/releases/{id}/building") {
        val u = call.requireUser(s)
        call.respond(s.releases.building(u, uuidParam("id")))
    }
    put("/releases/{id}") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<UpdateReleaseReq>()
        call.respond(s.releaseDto(u, s.releases.update(u, id, req.name, req.description)))
    }
    delete("/releases/{id}") {
        val u = call.requireUser(s)
        s.releases.delete(u, uuidParam("id"))
        call.respond(HttpStatusCode.NoContent)
    }
    put("/releases/{id}/schedule") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<ScheduleReq>()
        call.respond(s.releaseDto(u, s.releases.schedule(u, id, req.startAt)))
    }
    delete("/releases/{id}/schedule") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.cancelSchedule(u, uuidParam("id"))))
    }
    // Building (docs/ARCHITECTURE.md §6 "Releases"): each answers the release after the change.
    post("/releases/{id}/start") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.start(u, uuidParam("id"))))
    }
    post("/releases/{id}/pause") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.pause(u, uuidParam("id"))))
    }
    post("/releases/{id}/resume") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.resume(u, uuidParam("id"))))
    }
    post("/releases/{id}/network/give-up") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.giveUpNetwork(u, uuidParam("id"))))
    }
    post("/releases/{id}/cancel") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.cancel(u, uuidParam("id"))))
    }
    // Releasing (docs/ARCHITECTURE.md §6 "Releasing"): owner only; each answers the release after the change.
    post("/releases/{id}/approve") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.approveReleaseReq()
        val release = s.releases.approve(u, id, req.despiteChecks, req.approvalKey, fresh = call.secondFactorFresh(s))
        call.audit(s, u, "release_approved", "\"${release.name}\" in ${release.repo}: ${release.status}" + if (req.despiteChecks) ", despite its checks" else "")
        call.respond(s.releaseDto(u, release))
    }
    // Withdraws an approval that waits for checks (docs/ARCHITECTURE.md §6 "Approved, waiting for checks"): owner or admin.
    delete("/releases/{id}/approval") {
        val u = call.requireUser(s)
        val release = s.releases.withdrawApproval(u, uuidParam("id"))
        call.audit(s, u, "release_approval_withdrawn", "\"${release.name}\" in ${release.repo}")
        call.respond(s.releaseDto(u, release))
    }
    // Release mode (docs/ARCHITECTURE.md §6 "Release mode"): manual or automatic, until the release is finished.
    put("/releases/{id}/mode") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<ReleaseModeReq>()
        call.respond(s.releaseDto(u, s.releases.setMode(u, id, req.mode)))
    }
    post("/releases/{id}/check") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.check(u, uuidParam("id"))))
    }
    // "Try again" on the tag and GitHub release of a released release (docs/ARCHITECTURE.md §6 "Tag and GitHub release").
    post("/releases/{id}/tag") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.retryTag(u, uuidParam("id"))))
    }
    post("/releases/{id}/sync") {
        val u = call.requireUser(s)
        call.respond(s.releaseDto(u, s.releases.sync(u, uuidParam("id")).release))
    }
    get("/releases/{id}/issues/{number}/retry") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val number = call.parameters["number"]?.toIntOrNull()?.takeIf { it > 0 } ?: throw badRequest("Issue number must be a positive integer")
        call.respond(s.releases.retryOptions(u, id, number))
    }
    post("/releases/{id}/issues/{number}/retry") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val number = call.parameters["number"]?.toIntOrNull()?.takeIf { it > 0 } ?: throw badRequest("Issue number must be a positive integer")
        // No body (older clients) = start over, as before retry modes existed.
        val mode = call.retryReq().mode
        if (FactoryService.mayMerge(mode) && !call.secondFactorFresh(s) && s.releases.retryTouchesProtected(u, id, number)) throw stepUpRequired()
        call.respond(s.releaseDto(u, s.releases.retry(u, id, number, mode)))
    }
    put("/releases/{id}/issues/order") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<OrderReq>()
        call.respond(s.releaseDto(u, s.releases.reorder(u, id, req.issueNumbers)))
    }
}

// ------------------------------------------------------------------ agent sessions

private suspend fun visibleSession(s: Services, u: UserRecord, id: UUID): SessionRecord {
    val rec = s.sessions.get(id) ?: throw notFound("Session not found")
    if (!withContext(Dispatchers.IO) { s.access.canSee(u, rec.repo, rec.contextRepos) }) throw notFound("Session not found")
    return rec
}

private fun Route.sessionRoutes(s: Services) {
    val cfg = s.cfg
    get("/projects/{repo}/sessions") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        withContext(Dispatchers.IO) { s.access.requireVisible(u, repo) }
        val list = s.sessions.list(repo, call.request.queryParameters["kind"], activeOnly = false)
        val visible = withContext(Dispatchers.IO) { list.filter { s.access.canSee(u, it.repo, it.contextRepos) } }
        call.respond(visible.map { s.agents.dto(it) })
    }
    post("/projects/{repo}/sessions") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val req = runCatching { call.receive<CreateSessionReq>() }.getOrDefault(CreateSessionReq())
        withContext(Dispatchers.IO) { s.access.requireVisible(u, repo) }
        call.respond(HttpStatusCode.Created, s.agents.dto(s.agents.createChat(u, repo, req.model)))
    }
    get("/agents") {
        val u = call.requireUser(s)
        val active = call.request.queryParameters["active"] == "true"
        val list = s.sessions.list(null, null, active).let { l -> if (active) l.filter { s.agents.isActive(it) } else l }
        val visible = withContext(Dispatchers.IO) { list.filter { s.access.canSee(u, it.repo, it.contextRepos) } }
        call.respond(visible.map { s.agents.dto(it) })
    }
    get("/sessions/{id}") {
        val u = call.requireUser(s)
        call.respond(s.agents.dto(visibleSession(s, u, uuidParam("id"))))
    }
    get("/sessions/{id}/events") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        val after = call.request.queryParameters["after"]?.toLongOrNull() ?: 0
        val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 500).coerceIn(1, 5000)
        call.respond(s.events.list(rec.id, after, limit))
    }
    post("/sessions/{id}/input") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        val req = call.receive<InputReq>()
        val ids = req.attachmentIds.map { runCatching { UUID.fromString(it) }.getOrNull() ?: throw badRequest("Invalid attachment id") }
        if (rec.kind == dk.egernet.factory.ADVISOR_KIND) {
            // The run's conversation, exactly as POST /runs/{id}/conversation (text only).
            val runId = rec.runId ?: throw notFound("Run not found")
            s.factory.visibleRun(u, runId)
            if (rec.ownerId == u.id && ids.isNotEmpty()) throw unprocessable("Messages to the agent are text only", "attachments_not_allowed")
            call.respond(HttpStatusCode.Accepted, s.factory.talkToRun(u, runId, req.text))
            return@post
        }
        if (rec.kind != "chat") {
            // A message for a running pipeline agent (spec-writer / builder), from its owner directly.
            if (rec.ownerId == u.id && ids.isNotEmpty()) throw unprocessable("Messages to pipeline agents are text only", "attachments_not_allowed")
            call.respond(HttpStatusCode.Accepted, s.agents.sendToStageAgent(u, rec, req.text))
            return@post
        }
        // A typed command that merges is an approval like the button; it runs after this answer, so it is asked for here.
        if (rec.ownerId == u.id && FactoryService.commandMayMerge(req.text)) {
            if (!call.secondFactorFresh(s)) throw stepUpRequired()
            call.audit(s, u, "command_approved", "${rec.repo}: ${req.text.trim().take(300)}")
        }
        s.agents.sendInput(u, rec, req.text, ids)
        call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
    }
    // ---- attachments (docs/ARCHITECTURE.md §8 "Attachments")
    post("/sessions/{id}/attachments") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        if (rec.ownerId != u.id) throw forbidden("Only the owner of this session can attach files")
        if (rec.kind != "chat") throw conflict("Only chat sessions take attachments")
        val att = s.attachments
        // Cheap early refusals before reading the body; the store checks again under a lock.
        val unsent = withContext(Dispatchers.IO) { att.store.forSession(rec.id, sentOnly = false) }.filter { it.sentAt == null && it.uploaderId == u.id }
        if (unsent.size >= cfg.attachmentMaxCount) throw att.tooMany()
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (declared != null && declared > cfg.attachmentMaxBytes) throw att.fileTooLarge()
        if (declared != null && declared + unsent.sumOf { it.size } > cfg.attachmentMaxMessageBytes) throw att.messageTooLarge()
        // Enforced while streaming: never more than the limit is buffered.
        val bytes = call.receiveUploadBytes(cfg.attachmentMaxBytes) ?: throw att.fileTooLarge()
        val meta = withContext(Dispatchers.IO) { att.upload(rec.id, u.id, call.request.queryParameters["name"], bytes) }
        call.respond(HttpStatusCode.Created, meta.toDto())
    }
    get("/sessions/{id}/attachments/{aid}") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        val aid = uuidParam("aid")
        // Unsent uploads are the owner's draft: nobody else sees them.
        val m = withContext(Dispatchers.IO) { s.attachments.store.get(aid) }
            ?.takeIf { it.sessionId == rec.id && (it.sentAt != null || it.uploaderId == u.id) } ?: throw notFound("Attachment not found")
        val preview = call.request.queryParameters["preview"] == "1" && m.inlineMode == "downscaled"
        val bytes = withContext(Dispatchers.IO) { if (preview) s.attachments.store.inlineData(m.id) else s.attachments.store.data(m.id) }
            ?: throw notFound("Attachment not found")
        // Only the four raster types are ever served as what they are, and inline; everything else (SVG, HTML, …)
        // is an opaque download, so an attachment can never run script in our origin.
        val image = m.kind == "image" && m.mediaType in INLINE_IMAGE_TYPES
        val type = if (!image) "application/octet-stream" else if (preview) m.inlineMediaType ?: m.mediaType else m.mediaType
        call.respondStoredFile(bytes, type, if (image) "inline" else "attachment", m.name)
    }
    delete("/sessions/{id}/attachments/{aid}") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        if (rec.ownerId != u.id) throw forbidden("Only the owner of this session can remove attachments")
        val aid = uuidParam("aid")
        val removed = withContext(Dispatchers.IO) { s.attachments.store.deleteUnsent(rec.id, u.id, aid) }
        if (!removed) {
            val m = withContext(Dispatchers.IO) { s.attachments.store.get(aid) }
            if (m != null && m.sessionId == rec.id && m.sentAt != null) throw conflict("The attachment was already sent", "attachment_sent")
            throw notFound("Attachment not found")
        }
        call.respond(HttpStatusCode.NoContent)
    }
    post("/sessions/{id}/interrupt") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        s.agents.interrupt(u, rec)
        call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
    }
    post("/sessions/{id}/stop") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        call.respond(s.agents.dto(s.agents.stop(u, rec)))
    }
    // Close a chat: stop its agent and delete it permanently (docs/ARCHITECTURE.md §8).
    delete("/sessions/{id}") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        s.agents.closeChat(u, rec)
        call.respond(HttpStatusCode.NoContent)
    }
}

/** Reads a request body, giving up (null) as soon as it exceeds [max] bytes. */
internal suspend fun readLimited(ch: io.ktor.utils.io.ByteReadChannel, max: Long): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = ch.readAvailable(buf, 0, buf.size)
        if (n == -1) break
        out.write(buf, 0, n)
        if (out.size() > max) {
            ch.cancel(null)
            return null
        }
    }
    return out.toByteArray()
}

/** The CSP of stored files: no script, nothing loaded except images from our origin, sandboxed. */
private const val STORED_FILE_CSP = "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; sandbox"

/**
 * Sends stored bytes (attachments, screenshots, generated images) with the headers that keep them inert in our origin:
 * no sniffing, a CSP without script, same-origin only, kept in no cache.
 */
private suspend fun ApplicationCall.respondStoredFile(
    bytes: ByteArray, mediaType: String, disposition: String, name: String, csp: String = STORED_FILE_CSP,
) {
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", csp)
    response.header("Cross-Origin-Resource-Policy", "same-origin")
    response.header(HttpHeaders.CacheControl, "private, no-store")
    response.header(HttpHeaders.ContentDisposition, contentDisposition(disposition, name))
    respondBytes(bytes, ContentType.parse(mediaType))
}

// ------------------------------------------------------------------ generated images (docs/ARCHITECTURE.md §6 "Generated images")

private fun Route.imageRoutes(s: Services) {
    get("/images/{id}") {
        val u = call.requireUser(s)
        val m = s.images.visible(u, uuidParam("id"))
        val bytes = withContext(Dispatchers.IO) { s.images.store.data(m.id) }
        if (bytes == null || m.mediaType !in dk.egernet.factory.images.ImageService.STORED_TYPES) throw notFound("Image not found")
        val name = "${dk.egernet.factory.images.ImageService.slug(m.name ?: m.purpose)}-${m.id.toString().take(8)}." +
            dk.egernet.factory.agent.Screenshots.extension(m.mediaType)
        call.respondStoredFile(bytes, m.mediaType, "inline", name)
    }
    put("/images/{id}/selection") {
        val u = call.requireUser(s)
        val id = uuidParam("id")
        val req = call.receive<ImageSelectionReq>()
        call.respond(s.images.select(u, id, req.issueNumber, req.name))
    }
    delete("/images/{id}/selection") { call.respond(s.images.unselect(call.requireUser(s), uuidParam("id"))) }
    delete("/images/{id}") {
        s.images.discard(call.requireUser(s), uuidParam("id"))
        call.respond(HttpStatusCode.NoContent)
    }
    get("/sessions/{id}/images") {
        val u = call.requireUser(s)
        val rec = visibleSession(s, u, uuidParam("id"))
        call.respond(s.images.forSession(rec.id))
    }
    get("/projects/{repo}/issues/{number}/images") {
        val u = call.requireUser(s)
        val repo = repoParam(s)
        val n = call.parameters["number"]?.toIntOrNull() ?: throw notFound("Issue not found")
        withContext(Dispatchers.IO) { s.access.requireVisible(u, repo) }
        call.respond(s.images.forIssue(u, repo, n))
    }
}

/** `inline|attachment; filename="ascii"; filename*=UTF-8''…` (RFC 6266 / 5987). */
private fun contentDisposition(kind: String, name: String): String {
    val ascii = name.map { if (it.code in 0x20..0x7e && it != '"' && it != '\\') it else '_' }.joinToString("")
    val encoded = java.net.URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
    return "$kind; filename=\"$ascii\"; filename*=UTF-8''$encoded"
}

// ------------------------------------------------------------------ admin

private fun Route.adminRoutes(s: Services) {
    get("/admin/settings") { call.requireAdmin(s); call.respond(s.settings.get()) }
    // The upgrade waiting to be installed, and what it waits for (docs/ARCHITECTURE.md §9 "Automatic upgrades").
    get("/admin/upgrade") { call.requireAdmin(s); call.respond(withContext(Dispatchers.IO) { s.upgradeGate.status() }) }
    put("/admin/settings") {
        val admin = call.requireAdmin(s)
        val req = call.receive<SettingsDto>()
        val modelRe = dk.egernet.factory.db.MODEL_RE
        if (!modelRe.matches(req.chatModel)) throw badRequest("Invalid chatModel")
        val unknown = req.pipelineModels.keys - PIPELINE_ROLES.toSet()
        if (unknown.isNotEmpty()) throw badRequest("Unknown roles in pipelineModels: $unknown")
        req.pipelineModels.values.forEach { if (!modelRe.matches(it)) throw badRequest("Invalid model '$it'") }
        if (req.maxFixRounds !in 0..10) throw badRequest("maxFixRounds must be between 0 and 10")
        val merged = req.copy(pipelineModels = dk.egernet.factory.DEFAULT_PIPELINE_MODELS + req.pipelineModels)
        val saved = s.settings.put(merged)
        call.audit(s, admin, "settings_changed", AppJson.encodeToString(SettingsDto.serializer(), saved))
        call.respond(saved)
    }
    get("/admin/users") { call.requireAdmin(s); call.respond(s.users.all().map { it.toDto() }) }
    get("/admin/mcp-tokens") {
        call.requireAdmin(s)
        call.respond(s.mcpTokens.listAll().map { it.toDto(s.clock.instant()) })
    }
    delete("/admin/mcp-tokens/{id}") {
        val admin = call.requireAdmin(s)
        val rec = s.mcpTokens.revoke(uuidParam("id"), s.clock.instant()) ?: throw notFound("Token not found")
        val by = if (rec.userId != admin.id) " by admin ${admin.username}" else ""
        s.twoFactorStore.audit(rec.userId, rec.ownerUsername, "mcp_token_revoked", "\"${rec.name}\" for ${rec.repo}$by", call.remote(s), call.auditFrom(s).session)
        log.info("Admin {} revoked personal MCP token {} (\"{}\") of {}", admin.username, rec.id, rec.name, rec.ownerUsername)
        call.respond(s.mcpTokens.listAll().map { it.toDto(s.clock.instant()) })
    }
    post("/admin/users/{id}/reset-2fa") {
        val admin = call.requireAdminStepUp(s)
        val target = s.users.byId(uuidParam("id")) ?: throw notFound("User not found")
        s.twoFactor.reset(admin, target, call.auditFrom(s))
        s.webSessions.endAll(target.id)
        val computers = s.knownDevices.removeAll(target.id)
        if (computers > 0) call.audit(s, target, "device_removed", "$computers: second factor reset by ${admin.username}")
        call.respond(s.users.byId(target.id)!!.toDto())
    }
    // Closing an account ends its sessions and stops its agents; its tokens stop working (docs/ARCHITECTURE.md §4 "Removed users").
    post("/admin/users/{id}/disable") {
        val admin = call.requireAdminStepUp(s)
        val target = s.users.byId(uuidParam("id")) ?: throw notFound("User not found")
        if (target.id == admin.id) throw conflict("You cannot close your own account")
        s.users.setDisabled(target.id, s.clock.instant())
        call.audit(s, admin, "user_closed", target.username)
        s.accountEnded(target.id)
        call.respond(s.users.byId(target.id)!!.toDto())
    }
    post("/admin/users/{id}/enable") {
        val admin = call.requireAdminStepUp(s)
        val target = s.users.byId(uuidParam("id")) ?: throw notFound("User not found")
        s.users.setDisabled(target.id, null)
        call.audit(s, admin, "user_opened", target.username)
        call.respond(s.users.byId(target.id)!!.toDto())
    }
    get("/admin/audit") {
        call.requireAdmin(s)
        fun text(name: String) = call.request.queryParameters[name]?.trim()?.takeIf { it.isNotEmpty() }
        val before = text("before")?.let { it.toLongOrNull() ?: throw badRequest("before must be a number") }
        val rows = withContext(Dispatchers.IO) { s.auditLog.list(before, AUDIT_PAGE, text("user"), text("event")) }
        call.respond(rows)
    }
    // Names that now belong to another repository (docs/ARCHITECTURE.md §4 "Repository identity").
    suspend fun blockedRepositories() = withContext(Dispatchers.IO) {
        s.repositories.blocked().map { BlockedRepositoryDto(it.name, it.githubId, it.blockedId!!, it.blockedSince!!.iso(), s.repositoryStore.data(it.name)) }
    }
    get("/admin/repositories") {
        call.requireAdmin(s)
        call.respond(blockedRepositories())
    }
    post("/admin/repositories/{name}") {
        val admin = call.requireAdminStepUp(s)
        val name = call.parameters["name"]!!
        val req = call.receive<RepositoryDecisionRequest>()
        val same = when (req.decision) { "same" -> true; "different" -> false; else -> throw badRequest("decision must be same or different") }
        withContext(Dispatchers.IO) { s.decideRepository(name, req.githubId, same) }
        call.audit(s, admin, "repository_decided", "$name: ${req.decision} (GitHub id ${req.githubId})")
        call.respond(blockedRepositories())
    }
    // Sandboxes (docs/ARCHITECTURE.md §5 "Sandboxes", §8).
    get("/admin/sandboxes") { call.respond(s.sandboxes.overview(call.requireAdmin(s))) }
    get("/admin/sandboxes/pending") { call.respond(s.sandboxes.pending(call.requireAdmin(s))) }
    // A constant segment: never taken for a run id (Ktor prefers it over the `{runId}` parameter below).
    delete("/admin/sandboxes/prepared") {
        val admin = call.requireAdmin(s)
        call.respond(s.sandboxes.removePrepared(admin))
    }
    delete("/admin/sandboxes/{runId}") {
        val admin = call.requireAdmin(s)
        val runId = uuidParam("runId")
        s.sandboxes.stop(admin, runId)
        call.respond(s.sandboxes.overview(admin))
    }
    // Project files (docs/ARCHITECTURE.md §5 "Project files"): counts per repository and the explicit clean-up.
    get("/admin/project-files") {
        call.requireAdmin(s)
        call.respond(withContext(Dispatchers.IO) { s.projectFiles.overview() })
    }
    delete("/admin/project-files/{repo}") {
        val admin = call.requireAdmin(s)
        val repo = repoParam(s)
        withContext(Dispatchers.IO) { s.projectFiles.purge(admin, repo, call.remote(s)) }
        call.respond(HttpStatusCode.NoContent)
    }
    get("/admin/software-requests") { call.requireAdmin(s); call.respond(s.softwareRequests.all()) }
    post("/admin/software-requests/{id}") {
        call.requireAdmin(s)
        val req = call.receive<ResolveReq>()
        if (req.status !in setOf("pending", "installed", "denied")) throw badRequest("status must be pending, installed or denied")
        val r: SoftwareRequestDto = s.softwareRequests.resolve(uuidParam("id"), req.status, req.note?.take(4000)) ?: throw notFound("Request not found")
        call.respond(r)
    }
}

// ------------------------------------------------------------------ confirmations

/**
 * Deciding what an agent asked for (docs/ARCHITECTURE.md §7 "Confirmations"). Like every route here only for a full web
 * session (the login cookie); a request that carries a bearer is refused even with one, so no MCP credential ever decides.
 */
private fun Route.confirmationRoutes(s: Services) {
    fun ApplicationCall.person(): UserRecord {
        if (request.headers[HttpHeaders.Authorization] != null) throw unauthorized("Confirmations are decided in the web UI only")
        return requireUser(s)
    }
    get("/confirmations") { call.respond(s.confirmations.list(call.person())) }
    get("/confirmations/{id}/diff") { call.respond(s.confirmations.diff(call.person(), uuidParam("id"))) }
    fun ApplicationCall.auditDecision(u: UserRecord, event: String, c: dk.egernet.factory.ConfirmationDto) =
        audit(s, u, event, "${c.kind} in ${c.repo}: ${c.title} (${c.id}, ${c.status})")
    post("/confirmations/{id}/confirm") {
        val u = call.person()
        if (!call.secondFactorFresh(s)) throw stepUpRequired()
        val c = s.confirmations.confirm(u, uuidParam("id"))
        call.auditDecision(u, "confirmed", c)
        call.respond(c)
    }
    post("/confirmations/{id}/decline") {
        val u = call.person()
        val c = s.confirmations.decline(u, uuidParam("id"))
        call.auditDecision(u, "declined", c)
        call.respond(c)
    }
}

// ------------------------------------------------------------------ websockets

/** WebSocket close code for a session socket whose chat was closed (deleted). */
private const val SESSION_CLOSED: Short = 4404

/** WebSocket close code when the login the socket was opened with ended. */
private const val SIGNED_OUT: Short = 4401

/** WebSocket close code when the computer the socket was opened from was forgotten. */
private const val UNKNOWN_DEVICE: Short = 4403

/** Closes this socket the moment the web session or the known computer it was opened with ends, however that happens. */
private fun io.ktor.server.websocket.DefaultWebSocketServerSession.endWithSession(s: Services) {
    fun end(code: Short, why: String) {
        s.scope.launch {
            withTimeoutOrNull(2_000) { close(CloseReason(code, why)) }
            // A client that does not answer the close gets nothing more either.
            this@endWithSession.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
    val registrations = listOfNotNull(
        s.webSessions.onEnd(call.requireSession(s).first.id) { end(SIGNED_OUT, "signed out") },
        call.attributes.getOrNull(DeviceOfCall)?.let { d -> s.knownDevices.onForget(d) { end(UNKNOWN_DEVICE, "unknown computer") } },
    )
    coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { registrations.forEach { it.close() } }
}

private fun Route.wsRoutes(s: Services) {
    route("/ws") {
        // Authenticate before the upgrade so pending/anonymous callers get a plain 401.
        install(io.ktor.server.application.createRouteScopedPlugin("AgernWsAuth") {
            onCall { call ->
                try {
                    call.requireUser(s)
                    // A browser that offers protocols gives up unless one of them is accepted.
                    if (KnownDevices.PROTOCOL in call.offeredProtocols()) call.response.header(HttpHeaders.SecWebSocketProtocol, KnownDevices.PROTOCOL)
                } catch (e: ApiException) {
                    call.respond(e.status, ErrorBody(ErrorDetail(e.code, e.message, e.lockedUntil)))
                }
            }
        })
        webSocket("/sessions/{id}") {
            val u = call.requireUser(s)
            endWithSession(s)
            val id = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val rec = id?.let { s.sessions.get(it) }
            if (rec == null || !withContext(Dispatchers.IO) { s.access.canSee(u, rec.repo, rec.contextRepos) }) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "not found"))
                return@webSocket
            }
            var last = call.request.queryParameters["after"]?.toLongOrNull() ?: 0
            val live = Channel<dk.egernet.factory.EventDto>(Channel.UNLIMITED)
            // Subscribe before reading history so nothing falls in between; duplicates are dropped by seq.
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { s.bus.session(rec.id).collect { live.send(it) } }
            try {
                // Closed between the check above and the subscription: its sentinel was missed.
                if (withContext(Dispatchers.IO) { s.sessions.get(rec.id) } == null) {
                    close(CloseReason(SESSION_CLOSED, "session closed"))
                    return@webSocket
                }
                while (true) {
                    val page = withContext(Dispatchers.IO) { s.events.list(rec.id, last, 1000) }
                    for (e in page) {
                        send(Frame.Text(AppJson.encodeToString(dk.egernet.factory.EventDto.serializer(), e)))
                        last = e.seq
                    }
                    if (page.size < 1000) break
                }
                for (e in live) {
                    if (e.type == EventBus.CLOSED) {
                        close(CloseReason(SESSION_CLOSED, "session closed"))
                        break
                    }
                    if (e.seq != -1L && e.seq <= last) continue
                    send(Frame.Text(AppJson.encodeToString(dk.egernet.factory.EventDto.serializer(), e)))
                    if (e.seq != -1L) last = e.seq
                }
            } finally {
                collector.cancel()
            }
        }
        webSocket("/feed") {
            val u = call.requireUser(s)
            endWithSession(s)
            s.bus.feed.collect { item ->
                if (item is FeedItem.Usage) {
                    // Private: only the user whose usage changed hears about it, and the frame says nothing more.
                    if (item.userId == u.id) send(Frame.Text(AppJson.encodeToString(FeedFrame.serializer(), FeedFrame(type = "usage"))))
                    return@collect
                }
                if (item is FeedItem.Sandboxes) {
                    // Admins see every sandbox in the overview, also of projects they cannot see; others get nothing.
                    if (u.isAdmin) send(Frame.Text(AppJson.encodeToString(FeedFrame.serializer(), FeedFrame(type = "sandboxes", runId = item.runId, change = item.change))))
                    return@collect
                }
                val visible = withContext(Dispatchers.IO) { s.access.canSee(u, item.repo, item.alsoRepos) }
                if (!visible) return@collect
                val frame = when (item) {
                    is FeedItem.Session -> FeedFrame(type = "session", session = item.session)
                    is FeedItem.Run -> FeedFrame(type = "run", run = item.run)
                    is FeedItem.Issue -> FeedFrame(type = "issue", repo = item.repo, issue = item.issue)
                    is FeedItem.Project -> FeedFrame(type = "project", repo = item.repo, project = item.project)
                    is FeedItem.SessionClosed -> FeedFrame(type = "session_closed", repo = item.repo, sessionId = item.sessionId)
                    // Per subscriber: a member repository they cannot read keeps its pull request details to itself.
                    is FeedItem.Release -> FeedFrame(
                        type = "release", repo = item.repo,
                        release = s.withPolicy(item.release).let { d ->
                            if (d.repositories.isEmpty()) d else withContext(Dispatchers.IO) { d.forViewer { s.access.canSee(u, it) } }
                        },
                    )
                    is FeedItem.ReleaseDeleted -> FeedFrame(type = "release_deleted", repo = item.repo, releaseId = item.releaseId)
                    is FeedItem.SandboxApproval -> FeedFrame(type = "sandbox_approval", repo = item.repo, approval = item.approval)
                    is FeedItem.Sandboxes, is FeedItem.Usage -> return@collect
                }
                send(Frame.Text(AppJson.encodeToString(FeedFrame.serializer(), frame)))
            }
        }
    }
}

// ------------------------------------------------------------------ frontend

/**
 * Serves the built frontend with SPA fallback: from FACTORY_WEB_DIR when set, otherwise from classpath
 * resources under `web/` (embedded in the release jar). With neither, non-API paths answer 404.
 */
private fun Route.staticFrontend(cfg: Config) {
    get("{path...}") {
        val segments = call.parameters.getAll("path") ?: emptyList()
        if (segments.any { it == ".." || it == "." || it.contains('\\') || it.contains('\u0000') }) throw notFound("Not found")
        val rel = segments.joinToString("/")
        val dir = cfg.webDir
        if (dir != null) {
            val file = dir.resolve(rel).normalize()
            val target = when {
                file.startsWith(dir) && rel.isNotEmpty() && Files.isRegularFile(file) -> file
                Files.isRegularFile(dir.resolve("index.html")) && !looksLikeAsset(rel) -> dir.resolve("index.html")
                else -> null
            }
            if (target == null) {
                call.respondText("Not found", status = HttpStatusCode.NotFound)
                return@get
            }
            cacheHeaders(call, target.fileName.toString() == "index.html", rel)
            call.respondFile(target.toFile())
            return@get
        }
        val loader = Services::class.java.classLoader
        val (path, bytes) = (if (rel.isNotEmpty()) loader.getResource("web/$rel")?.takeIf { it.protocol != "file" || !java.io.File(it.toURI()).isDirectory }
            ?.let { rel to it.readBytes() } else null)
            ?: (if (!looksLikeAsset(rel)) loader.getResource("web/index.html")?.let { "index.html" to it.readBytes() } else null)
            ?: run {
                call.respondText("Not found", status = HttpStatusCode.NotFound)
                return@get
            }
        cacheHeaders(call, path == "index.html", rel)
        call.respondBytes(bytes, ContentType.defaultForFilePath(path))
    }
}

private fun looksLikeAsset(rel: String) = rel.startsWith("assets/") || rel.substringAfterLast('/').contains('.')

private fun cacheHeaders(call: ApplicationCall, isIndex: Boolean, rel: String) {
    when {
        isIndex -> call.response.header(HttpHeaders.CacheControl, "no-cache")
        rel.startsWith("assets/") -> call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
        else -> call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
    }
}
