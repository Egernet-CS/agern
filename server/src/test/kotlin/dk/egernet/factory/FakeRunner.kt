package dk.egernet.factory

import dk.egernet.factory.runner.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** A runner without Podman: speaks the real protocol over a real socket, holds files in memory and has scripted agents. */
class FakeRunner : AutoCloseable {
    /** One agent container. */
    class Agent(val start: AgentStart, private val writer: FrameWriter) {
        val input = CopyOnWriteArrayList<String>()
        @Volatile var killed = false
        @Volatile private var ended = false
        fun out(text: String) = out(text.toByteArray())
        fun out(data: ByteArray) = writer.write(Frame.STDOUT, data)
        fun err(text: String) = writer.write(Frame.STDERR, text.toByteArray())
        @Synchronized fun lost() { if (!ended) { ended = true; killed = true } }
        @Synchronized fun exit(code: Int, reason: String? = null) {
            if (ended) return
            ended = true
            writer.write(Frame.EXIT, RunnerJson.encodeToString(ExitInfo.serializer(), ExitInfo(code, reason = reason)).toByteArray())
        }
    }

    // A socket path must be short.
    private val socket: Path = Files.createTempDirectory(Path.of("/tmp"), "agern").resolve("r.sock")
    private val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
    val client = RunnerClient(UnixRunnerTransport(socket))
    val agents = CopyOnWriteArrayList<Agent>()
    val works: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Files by `<work>/<path>`. */
    val files = ConcurrentHashMap<String, ByteArray>()
    /** Every file read, by the same name. */
    val reads = CopyOnWriteArrayList<String>()
    /** Refuses to start agents, with this message. */
    @Volatile var refuse: String? = null

    init {
        thread(isDaemon = true) {
            while (true) {
                val ch = try { listener.accept() } catch (_: Exception) { return@thread }
                thread(isDaemon = true) { runCatching { ch.use(::serve) } }
            }
        }
    }

    private fun serve(ch: SocketChannel) {
        val reader = FrameReader(ch.input())
        val writer = FrameWriter(ch.output())
        val r = RunnerJson.decodeFromString(Envelope.serializer(), String(reader.expect(Frame.REQUEST))).request
        fun reply(v: Reply) = writer.write(Frame.REPLY, RunnerJson.encodeToString(Reply.serializer(), v).toByteArray())
        fun ok(v: JsonElement? = null) = reply(Reply(true, v))
        when (r) {
            Hello -> ok(RunnerJson.encodeToJsonElement(HelloInfo.serializer(), HelloInfo(RUNNER_PROTOCOL, "test", "agent-test")))
            is WorkCreate -> { works += r.work; ok() }
            is WorkRemove -> { works -= r.work; ok() }
            is WorkRename -> { works -= r.from; works += r.to; ok() }
            WorkList -> ok(RunnerJson.encodeToJsonElement(ListSerializer(WorkInfo.serializer()), works.sorted().mapIndexed { i, w -> WorkInfo(w, i) }))
            is FileStatOp -> {
                val data = files["${r.work}/${r.path}"]
                ok(when {
                    data != null -> RunnerJson.encodeToJsonElement(FileStat.serializer(), FileStat("file", data.size.toLong(), 0b110_100_100, r.path))
                    r.path.isEmpty() && r.work in works -> RunnerJson.encodeToJsonElement(FileStat.serializer(), FileStat("dir", 0, 0b111_101_101, ""))
                    else -> null
                })
            }
            is FileRead -> {
                reads += "${r.work}/${r.path}"
                val data = files["${r.work}/${r.path}"]
                ok()
                data?.toList()?.chunked(5)?.forEach { writer.write(Frame.STDOUT, it.toByteArray()) }
                writer.write(Frame.EXIT, RunnerJson.encodeToString(ExitInfo.serializer(), ExitInfo(if (data == null) 44 else 0)).toByteArray())
            }
            is AgentStart -> {
                refuse?.let { reply(Reply(false, null, "failed", it)); return }
                val a = Agent(r, writer)
                ok()
                agents += a
                while (true) {
                    // Like the runner: an agent ends with its connection.
                    val f = try { reader.next() } catch (_: java.io.IOException) { null }
                    if (f == null) { a.lost(); break }
                    if (f.type == Frame.STDIN) a.input += String(f.data)
                    if (f.type == Frame.KILL) { a.killed = true; a.exit(137, "stopped") }
                }
            }
            else -> ok()
        }
    }

    override fun close() { listener.close(); Files.deleteIfExists(socket) }
}
