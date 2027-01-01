package dk.egernet.factory.runner

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Path

/** A byte stream to the runner. Only [UnixRunnerTransport] knows that it is a socket on this host. */
class RunnerConnection(val input: InputStream, val output: OutputStream, private val onClose: () -> Unit) : Closeable {
    override fun close() = onClose()
}

fun interface RunnerTransport { fun open(): RunnerConnection }

class UnixRunnerTransport(private val socket: Path) : RunnerTransport {
    override fun open(): RunnerConnection {
        val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            ch.connect(UnixDomainSocketAddress.of(socket))
        } catch (e: IOException) {
            ch.close()
            throw e
        }
        return RunnerConnection(ch.input(), ch.output()) { ch.close() }
    }
}

/** The runner cannot be reached, or refused: nothing was started. There is no other way to run an agent. */
class RunnerUnavailable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The result of a streamed command. [exit] is null-safe: a lost connection is a failure, never a success. */
class RunnerOutput(val exit: ExitInfo, val out: ByteArray, val truncated: Boolean, private val err: ByteArray = ByteArray(0)) {
    fun text() = String(out, Charsets.UTF_8)
    /** The start of stderr, when it was asked for apart. */
    fun errors() = String(err, Charsets.UTF_8)
}

/** A streamed operation in progress. */
class RunnerStream(private val conn: RunnerConnection, private val reader: FrameReader, private val writer: FrameWriter) : Closeable {
    fun stdin(data: ByteArray, off: Int = 0, len: Int = data.size) {
        var o = off
        while (o < off + len) { val n = minOf(Frame.CHUNK, off + len - o); writer.write(Frame.STDIN, data, o, n); o += n }
    }
    /** An operation that needs no input may be over already and its connection closed; [pump] tells how it ended. */
    fun endStdin() { try { writer.write(Frame.STDIN_END) } catch (_: IOException) { } }
    fun kill() = writer.write(Frame.KILL)

    /** Delivers output until the operation ends. */
    fun pump(onOut: (ByteArray) -> Unit, onErr: (ByteArray) -> Unit = onOut): ExitInfo {
        while (true) {
            val f = try { reader.next() } catch (e: IOException) { null } ?: return ExitInfo(-1, reason = "the connection to the runner was lost")
            when (f.type) {
                Frame.STDOUT -> onOut(f.data)
                Frame.STDERR -> onErr(f.data)
                Frame.EXIT -> return RunnerJson.decodeFromString(ExitInfo.serializer(), String(f.data))
                else -> throw ProtocolException("unexpected frame ${f.type}")
            }
        }
    }

    override fun close() = conn.close()
}

class RunnerClient(private val transport: RunnerTransport) {
    private val log = LoggerFactory.getLogger(RunnerClient::class.java)

    private fun <T> open(r: Request, block: (RunnerConnection, FrameReader, FrameWriter, JsonElement?) -> T): T {
        val conn = try {
            transport.open()
        } catch (e: IOException) {
            throw RunnerUnavailable("The agent runner is not available (${e.message}). Nothing was started. An admin can check it with 'sudo agern doctor'.", e)
        }
        try {
            val reader = FrameReader(conn.input)
            val writer = FrameWriter(conn.output)
            writer.write(Frame.REQUEST, RunnerJson.encodeToString(Envelope.serializer(), Envelope(RUNNER_PROTOCOL, r)).toByteArray())
            val reply = RunnerJson.decodeFromString(Reply.serializer(), String(reader.expect(Frame.REPLY)))
            if (!reply.ok) throw RunnerException(reply.code ?: "failed", reply.message ?: "The runner refused the request")
            return block(conn, reader, writer, reply.value)
        } catch (e: IOException) {
            conn.close()
            throw RunnerUnavailable("The connection to the agent runner failed (${e.message})", e)
        } catch (e: Throwable) {
            conn.close()
            throw e
        }
    }

    fun call(r: Request): JsonElement? = open(r) { conn, _, _, v -> conn.close(); v }
    fun <T> call(r: Request, s: KSerializer<T>): T? = call(r)?.let { RunnerJson.decodeFromJsonElement(s, it) }

    /** Starts a streamed operation; the caller pumps and closes it. */
    fun stream(r: Request): RunnerStream = open(r) { conn, reader, writer, _ -> RunnerStream(conn, reader, writer) }

    /** Runs a streamed operation to its end with [stdin], keeping the last (or, with [head], the first) [limit] bytes. */
    fun run(r: Request, stdin: InputStream? = null, limit: Int = 64 shl 20, head: Boolean = false, splitErrors: Boolean = false): RunnerOutput = stream(r).use { s ->
        val writer = Thread {
            runCatching {
                stdin?.use { i -> val b = ByteArray(Frame.CHUNK); while (true) { val n = i.read(b); if (n < 0) break; s.stdin(b, 0, n) } }
                s.endStdin()
            }
        }.apply { isDaemon = true; start() }
        var out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        var truncated = false
        val onOut = { d: ByteArray ->
            if (head) {
                val n = minOf(d.size, limit - out.size())
                out.write(d, 0, n); if (n < d.size) truncated = true
            } else {
                out.write(d)
                if (out.size() > limit * 2L) { val all = out.toByteArray(); out = ByteArrayOutputStream(); out.write(all, all.size - limit, limit); truncated = true }
            }
        }
        // Apart only when asked: otherwise stderr is in the output, where it came.
        val exit = s.pump(onOut, if (splitErrors) { d -> err.write(d, 0, minOf(d.size, 16384 - err.size())) } else onOut)
        writer.join(1000)
        var bytes = out.toByteArray()
        if (bytes.size > limit) { bytes = bytes.copyOfRange(bytes.size - limit, bytes.size); truncated = true }
        RunnerOutput(exit, bytes, truncated, err.toByteArray())
    }

    /** Why agents cannot start, or null. Never throws. */
    fun problem(): String? = try {
        call(Hello, HelloInfo.serializer())!!.problem
    } catch (e: Exception) {
        log.debug("Runner check failed", e)
        e.message ?: "The agent runner is not available"
    }
}
