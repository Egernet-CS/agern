package dk.egernet.factory

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

fun main() {
    val log = LoggerFactory.getLogger("dk.egernet.factory")
    val cfg = try {
        Config.fromEnv()
    } catch (e: Exception) {
        System.err.println("Agern: configuration error: ${e.message}")
        exitProcess(2)
    }
    log.info("Agern — the software factory {} starting: {}", BuildInfo.version, cfg)
    if (!cfg.twoFactorRequired) log.warn("!!!!!!!! FACTORY_2FA=off: second factor disabled. Only for automated tests. !!!!!!!!")
    val services = Services.production(cfg)
    dk.egernet.factory.security.Redactor.forLogs = services.redactor
    services.start()
    // Agent containers reach `/mcp` through a Unix socket that leads to this listener, which answers nothing else.
    val mcpPort = if (cfg.devHostAgents) null else java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
    val server = embeddedServer(Netty, configure = {
        connector { host = cfg.host; port = cfg.port }
        // Agents reach MCP over loopback; make sure 127.0.0.1 is served even when bound to one LAN address.
        if (cfg.needsLoopbackListener) connector { host = "127.0.0.1"; port = cfg.port }
        mcpPort?.let { connector { host = "127.0.0.1"; port = it } }
    }) {
        mcpPort?.let { onlyMcpOn(it) }
        agernModule(services)
    }
    Runtime.getRuntime().addShutdownHook(Thread {
        log.info("Agern shutting down")
        services.stop()
        server.stop(1000, 5000)
    })
    log.info(
        "Agern listening on {}:{}{} (public URL {})", cfg.host, cfg.port,
        if (cfg.needsLoopbackListener) " and 127.0.0.1:${cfg.port} (for agents' MCP calls)" else "", cfg.publicUrl,
    )
    server.start(wait = false)
    val socket = mcpPort?.let { p ->
        runCatching { dk.egernet.factory.runner.McpSocket(cfg.mcpSocket, p) }
            .onFailure { log.error("Agents cannot reach Agern's tools: the socket {} could not be created ({})", cfg.mcpSocket, it.message) }.getOrNull()
    }
    Runtime.getRuntime().addShutdownHook(Thread { socket?.close() })
    Thread.currentThread().join()
}

/**
 * Refuses every path but `/mcp` on the listener [port]: a container must not reach the web interface or host-only endpoints.
 * What it sends in forwarded headers has no effect ([dk.egernet.factory.api.FromContainer]).
 */
fun Application.onlyMcpOn(port: Int) {
    intercept(ApplicationCallPipeline.Setup) {
        if (call.request.local.localPort != port) return@intercept
        call.attributes.put(dk.egernet.factory.api.FromContainer, Unit)
        if (call.request.path() != "/mcp") {
            call.respondText("Not found", status = HttpStatusCode.NotFound)
            finish()
        }
    }
}
