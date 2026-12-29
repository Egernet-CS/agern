package dk.egernet.factory.runner

import org.slf4j.LoggerFactory
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Semaphore

/**
 * The one way from an agent container to the server: a Unix socket that forwards connections to [port], a listener of the
 * server's that answers `/mcp` and nothing else ([dk.egernet.factory.Main]). The socket's directory is mounted into the
 * containers; its parent keeps other users of the host out. What a caller may do is decided by its token, as before.
 */
class McpSocket(private val socket: Path, private val port: Int) : AutoCloseable {
    private val log = LoggerFactory.getLogger(McpSocket::class.java)
    private val slots = Semaphore(512)
    private val listener: ServerSocketChannel

    init {
        Files.deleteIfExists(socket)
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        // Users in the containers have ids that belong to nobody here.
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-rw-rw-"))
        Thread({ accept() }, "mcp-socket").apply { isDaemon = true; start() }
    }

    private fun accept() {
        while (listener.isOpen) {
            val ch = try { listener.accept() } catch (e: Exception) { if (listener.isOpen) log.warn("The MCP socket failed", e); return }
            if (!slots.tryAcquire()) { ch.close(); continue }
            Thread({ try { relay(ch) } finally { slots.release() } }, "mcp-relay").apply { isDaemon = true; start() }
        }
    }

    private fun relay(ch: SocketChannel) {
        try {
            ch.use {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 5000)
                    val up = Thread { copy(ch.input(), s.getOutputStream()); runCatching { s.shutdownOutput() } }.apply { isDaemon = true; start() }
                    copy(s.getInputStream(), ch.output())
                    runCatching { ch.shutdownOutput() }
                    up.join(1000)
                }
            }
        } catch (e: Exception) {
            log.debug("MCP connection ended", e)
        }
    }

    private fun copy(i: InputStream, o: OutputStream) {
        runCatching { val b = ByteArray(16384); while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); o.flush() } }
    }

    override fun close() { runCatching { listener.close() }; runCatching { Files.deleteIfExists(socket) } }
}
