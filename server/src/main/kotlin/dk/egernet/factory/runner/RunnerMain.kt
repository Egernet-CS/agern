package dk.egernet.factory.runner

import jdk.net.ExtendedSocketOptions
import org.slf4j.LoggerFactory
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Semaphore
import kotlin.system.exitProcess

/**
 * The runner process. systemd passes the listening socket as standard input (`agern-runner.socket`), so the runner never
 * decides who may open it. `--listen PATH` creates one instead, for tests.
 */
object RunnerMain {
    private val log = LoggerFactory.getLogger("dk.egernet.factory.runner")

    @JvmStatic
    fun main(args: Array<String>) {
        dk.egernet.factory.security.Redactor.forLogs = dk.egernet.factory.security.Redactor()
        val cfg = try {
            RunnerConfig.fromEnv()
        } catch (e: Exception) {
            System.err.println("agern-runner: configuration error: ${e.message}")
            exitProcess(2)
        }
        val listener = if (args.size == 2 && args[0] == "--listen") {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(args[1]))
        } else {
            System.inheritedChannel() as? ServerSocketChannel ?: run {
                System.err.println("agern-runner: no listening socket on standard input (start it through agern-runner.socket)")
                exitProcess(2)
            }
        }
        val runner = Runner(cfg)
        runner.start()
        log.info("Runner ready, client user {}", cfg.clientUser)
        listen(listener, cfg.clientUser, runner)
    }

    fun listen(listener: ServerSocketChannel, clientUser: String, runner: Runner) {
        val slots = Semaphore(256)
        while (true) {
            val ch = listener.accept()
            // The file mode keeps others out; this also holds if the mode is ever wrong.
            val peer = runCatching { ch.getOption(ExtendedSocketOptions.SO_PEERCRED).user().name }.getOrNull()
            if (peer != clientUser) {
                log.warn("Refused a connection from user {}", peer)
                ch.close()
                continue
            }
            if (!slots.tryAcquire()) { ch.close(); continue }
            Thread({ serve(ch, runner, slots) }, "runner-op").apply { isDaemon = true; start() }
        }
    }

    private fun serve(ch: SocketChannel, runner: Runner, slots: Semaphore) {
        try {
            ch.use { runner.serve(it.input(), it.output()) }
        } catch (e: Throwable) {
            log.warn("An operation failed", e)
        } finally {
            slots.release()
        }
    }
}
