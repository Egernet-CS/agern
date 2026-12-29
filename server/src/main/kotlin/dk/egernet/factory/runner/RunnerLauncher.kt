package dk.egernet.factory.runner

import dk.egernet.factory.agent.AgentCommand
import dk.egernet.factory.agent.AgentLauncher
import dk.egernet.factory.agent.AgentProcess
import dk.egernet.factory.agent.LaunchSpec
import dk.egernet.factory.agent.StreamAgentProcess
import dk.egernet.factory.files.ProjectFiles
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A streamed operation at the runner as a [Process], so that code written for a child process can use it. */
class RunnerProcess(private val stream: RunnerStream, name: String) : Process() {
    // The reader of the process's output is always a thread of its own, so a full pipe only slows the agent down.
    private val out = PipedInputStream(1 shl 20)
    private val err = PipedInputStream(256 * 1024)
    private val done = CompletableFuture<Process>()
    @Volatile private var exit: ExitInfo? = null
    /** Why the runner ended the container, when it did. */
    val stopReason: String? get() = exit?.reason

    init {
        val o = PipedOutputStream(out)
        val e = PipedOutputStream(err)
        Thread({
            val x = try {
                stream.pump({ d -> runCatching { o.write(d); o.flush() } }, { d -> runCatching { e.write(d); e.flush() } })
            } catch (t: Throwable) {
                ExitInfo(-1, reason = t.message)
            }
            x.reason?.takeIf { it != "stopped" }?.let { why -> runCatching { e.write("Agern stopped the agent: $why\n".toByteArray()) } }
            exit = x
            runCatching { o.close() }
            runCatching { e.close() }
            stream.close()
            done.complete(this)
        }, "runner-$name").apply { isDaemon = true; start() }
    }

    private val stdin = object : OutputStream() {
        private var closed = false
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed || exit != null) throw IOException("the agent has ended")
            stream.stdin(b, off, len)
        }
        override fun close() { if (!closed) { closed = true; runCatching { stream.endStdin() } } }
    }

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = out
    override fun getErrorStream(): InputStream = err
    override fun waitFor(): Int { done.get(); return exitValue() }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = try { done.get(timeout, unit); true } catch (_: java.util.concurrent.TimeoutException) { false }
    override fun exitValue(): Int = exit?.code ?: throw IllegalThreadStateException("still running")
    override fun isAlive(): Boolean = exit == null
    /** The runner removes the container; processes in it end with it. */
    override fun destroy() { if (isAlive) runCatching { stream.kill() } }
    override fun destroyForcibly(): Process { destroy(); return this }
    override fun onExit(): CompletableFuture<Process> = done
    override fun descendants(): java.util.stream.Stream<ProcessHandle> = java.util.stream.Stream.empty()
    override fun pid(): Long = -1
}

/** A process that never started: its conversation is gone, which callers treat like a failed `--resume`. */
private class EndedProcess(private val message: String) : Process() {
    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream(): InputStream = ByteArrayInputStream(message.toByteArray())
    override fun waitFor(): Int = 1
    override fun waitFor(timeout: Long, unit: TimeUnit) = true
    override fun exitValue(): Int = 1
    override fun isAlive() = false
    override fun destroy() {}
    override fun onExit(): CompletableFuture<Process> = CompletableFuture.completedFuture(this)
    override fun descendants(): java.util.stream.Stream<ProcessHandle> = java.util.stream.Stream.empty()
    override fun pid(): Long = -1
}

/**
 * Starts agents at the runner, each in a container of its own. There is no fallback: when the runner is unavailable or
 * refuses, [launch] throws and the session shows why.
 */
class RunnerLauncher(private val client: RunnerClient, private val files: RunnerFiles) : AgentLauncher {
    private val log = LoggerFactory.getLogger(RunnerLauncher::class.java)

    override fun launch(spec: LaunchSpec): AgentProcess {
        val (seen, dir) = WorkPaths.split(spec.workDir)
        val work = spec.tree?.let(WorkPaths::work) ?: seen
        val set = spec.extraEnv[ProjectFiles.ENV]?.let { files.publish(Path.of(it)) }
        val env = AgentCommand.environment(spec, PATH) - "PATH" - "HOME" +
            (set?.let { mapOf(ProjectFiles.ENV to "${WorkPaths.FILES}/$it") } ?: emptyMap())
        val request = AgentStart(
            session = spec.sessionId.toString(), role = spec.kind, work = work, dir = dir,
            home = (spec.homeSession ?: spec.sessionId).toString(), resume = spec.resumeClaudeSessionId != null,
            tool = "claude", args = AgentCommand.args("claude", spec, "/home/agent/$MCP_FILE").drop(1),
            // Names come from user profiles; a line break there must not end the variable.
            env = env.mapValues { (_, v) -> v.replace(Regex("[\\r\\n\\u0000]"), " ") },
            homeFiles = mapOf(MCP_FILE to spec.mcpConfigJson), files = set, reviewOf = seen.takeIf { it != work },
        )
        log.info("Launching agent session={} kind={} model={} resume={} work={}", spec.sessionId, spec.kind, spec.model, spec.resumeClaudeSessionId != null, work)
        val proc = try {
            RunnerProcess(client.stream(request), spec.sessionId.toString())
        } catch (e: RunnerException) {
            if (e.code != "no_home") throw e
            EndedProcess("No conversation found: ${e.message}")
        }
        return StreamAgentProcess(proc, spec.prompt.takeUnless { spec.interactive || spec.steerable }) {}
    }

    private companion object {
        const val PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        const val MCP_FILE = ".agern/mcp.json"
    }
}
