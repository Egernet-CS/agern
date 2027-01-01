package dk.egernet.factory.runner

import dk.egernet.factory.BuildInfo
import dk.egernet.factory.SandboxConfig
import dk.egernet.factory.sandbox.ContainerSpec
import dk.egernet.factory.sandbox.ExecUser
import dk.egernet.factory.sandbox.LocalImage
import dk.egernet.factory.sandbox.PodmanRuntime
import dk.egernet.factory.sandbox.SandboxMount
import dk.egernet.factory.sandbox.SandboxRuntimeException
import dk.egernet.factory.security.Redactor
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The runner (docs/ARCHITECTURE.md §9 "Isolation"): carries out one [Request] per connection. It decides every path and
 * every Podman option itself; a request only names things.
 */
class Runner(private val cfg: RunnerConfig) {
    private val log = LoggerFactory.getLogger(Runner::class.java)
    private val store = RunnerStore(cfg) { args -> local(listOf(cfg.podman, "unshare") + args) }
    /** The build sandboxes' Podman calls: the same command lines as before, run here by the containers' owner. */
    private val podman = PodmanRuntime(SandboxConfig(mode = "podman", podmanBin = cfg.podman, cgroupParent = cfg.cgroupParent))
    private val envDir = cfg.runtimeDir.resolve("env")

    /** A container in progress. [stopped]: why the runner ended it. */
    private class Active(val name: String, val slot: Int?, val session: String?) { @Volatile var stopped: String? = null }
    private val active = ConcurrentHashMap<String, Active>()
    /** Running build sandboxes and their slots, for the disk watchdog. */
    private val boxes = ConcurrentHashMap<String, Int>()

    /** Before the first connection: nothing of an earlier runner is left running, and the user namespace works. */
    fun start() {
        dir700(envDir)
        // Without it no container starts: Podman is told to use the file.
        Files.writeString(PodmanArgs.seccomp(cfg), Seccomp.withoutNamespaces(Files.readString(cfg.seccompProfile)))
        Files.list(envDir).use { it.toList() }.forEach { Files.deleteIfExists(it) }
        val left = local(listOf(cfg.podman, "ps", "--all", "--quiet", "--filter", "label=${PodmanArgs.LABEL_TOOL}")).lines().filter { it.isNotBlank() }
        if (left.isNotEmpty()) local(listOf(cfg.podman, "rm", "--force", "--time", "0", "--ignore") + left)
        store.emptyTrash()
        Thread({ watchDisk() }, "disk-watch").apply { isDaemon = true; start() }
        problem()?.let { log.warn("Agents cannot start: {}", it) }
    }

    /** Why no agent can start, or null. */
    fun problem(): String? = when {
        cfg.cgroupParent == null -> "the runner has no cgroup to put limits on (AGERN_RUNNER_CGROUP_PARENT)"
        rootfs() == null -> "there is no agent image; build it with 'sudo agern agent-image build'"
        store.freeSpace() < cfg.minFreeBytes -> "the runner's disk is almost full"
        cfg.checkFirewall && !firewalled() -> "the firewall rules that keep containers from this host and from private addresses are missing; 'sudo systemctl restart agern-runner' sets it again"
        else -> null
    }

    /**
     * The rules refuse this user every connection to this host, so one to a port of our own must fail, and every one to a
     * special address, so one to an address nobody has (RFC 5737) must be refused at once, not go out and wait. Checked
     * before every agent and sandbox, and while they run: reloading the host's firewall can remove the rules.
     */
    private fun firewalled(): Boolean = hostClosed() && try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("192.0.2.1", 9), 1000) }
        false
    } catch (_: java.net.SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private fun hostClosed(): Boolean = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { s ->
        try {
            java.net.Socket().use { it.connect(s.localSocketAddress, 1000) }
            false
        } catch (_: IOException) {
            true
        }
    }

    private fun needFirewall() { if (cfg.checkFirewall && !firewalled()) ready() }
    private fun ready() { problem()?.let { throw RunnerException("unavailable", "Agents cannot start: $it") } }

    /** `images/agent` is a link the installer sets to the unpacked root file system of the current agent image. */
    private fun rootfs(): Path? = runCatching { store.images.resolve("agent").toRealPath() }.getOrNull()
        ?.takeIf { it.startsWith(store.images.toRealPath()) && Files.isDirectory(it) }

    fun serve(input: InputStream, output: OutputStream) {
        val reader = FrameReader(input)
        val writer = FrameWriter(output)
        val session = Conn(reader, writer)
        try {
            val env = RunnerJson.decodeFromString(Envelope.serializer(), String(reader.expect(Frame.REQUEST), Charsets.UTF_8))
            if (env.v != RUNNER_PROTOCOL) throw RunnerException("version", "The runner speaks protocol $RUNNER_PROTOCOL, not ${env.v}")
            handle(env.request, session)
        } catch (e: RunnerException) {
            session.fail(e.code, e.message ?: e.code)
        } catch (e: ProtocolException) {
            session.fail("invalid", e.message ?: "invalid request")
        } catch (e: kotlinx.serialization.SerializationException) {
            session.fail("invalid", "The request was not understood")
        } catch (e: SandboxRuntimeException) {
            session.fail("podman", e.message ?: "podman failed")
        } catch (e: IOException) {
            session.fail("io", e.message ?: "I/O error")
        } catch (e: IllegalArgumentException) {
            session.fail("invalid", e.message ?: "invalid request")
        }
    }

    /** One connection: exactly one reply, then streams. */
    private class Conn(val reader: FrameReader, val writer: FrameWriter) {
        private var replied = false
        fun ok(v: JsonElement? = null) { replied = true; writer.write(Frame.REPLY, RunnerJson.encodeToString(Reply.serializer(), Reply(true, v)).toByteArray()) }
        fun fail(code: String, message: String) {
            runCatching {
                if (!replied) writer.write(Frame.REPLY, RunnerJson.encodeToString(Reply.serializer(), Reply(false, null, code, message)).toByteArray())
                else exit(ExitInfo(-1, reason = message))
            }
        }
        fun exit(i: ExitInfo) = writer.write(Frame.EXIT, RunnerJson.encodeToString(ExitInfo.serializer(), i).toByteArray())
        /** The client's stdin as a stream into [out]; returns at its end. */
        fun stdinTo(out: OutputStream) {
            while (true) {
                val f = reader.next() ?: throw IOException("the connection was closed")
                when (f.type) {
                    Frame.STDIN -> out.write(f.data)
                    Frame.STDIN_END -> return
                    else -> throw ProtocolException("unexpected frame ${f.type}")
                }
            }
        }
    }

    private fun <T> json(s: kotlinx.serialization.KSerializer<T>, v: T): JsonElement = RunnerJson.encodeToJsonElement(s, v)

    private fun handle(r: Request, c: Conn) {
        // Credentials that pass through here never reach this process's log; what people see is redacted by the server.
        Redactor.forLogs?.let { secretsIn(r).forEach(it::register) }
        when (r) {
            Hello -> c.ok(json(HelloInfo.serializer(), HelloInfo(RUNNER_PROTOCOL, BuildInfo.version, rootfs()?.fileName?.toString(), problem())))

            is WorkCreate -> { space(); store.create(r.work); c.ok() }
            is WorkRemove -> { stopWork(r.work); store.remove(r.work); c.ok() }
            is WorkRename -> {
                val slot = store.slot(r.from)
                if (active.values.any { it.slot == slot } || slot in boxes.values) throw RunnerException("busy", "The work tree is still in use")
                store.rename(r.from, r.to); c.ok()
            }
            WorkList -> c.ok(json(ListSerializer(WorkInfo.serializer()), store.list()))
            is WorkTransfer -> { transfer(r); c.ok() }
            is WorkExport -> { export(r); c.ok() }
            is GitRun -> git(r, c)
            is BrokerGit -> broker(r, c)
            is BrokerGive -> { give(r); c.ok() }
            is BrokerTake -> { take(r); c.ok() }

            is FileStatOp -> {
                val out = script(r.work, STAT, listOf(Names.relative(r.path), if (r.follow) "1" else "0"), area = r.area, readOnly = true)
                if (out == null) c.ok() else {
                    val p = out.split('\u0000')
                    val type = when { p[0] == "regular file" || p[0] == "regular empty file" -> "file"; p[0] == "directory" -> "dir"; else -> "other" }
                    c.ok(json(FileStat.serializer(), FileStat(type, p[1].toLong(), p[2].toInt(8), p[3])))
                }
            }
            is FileRead -> tool(r.work, listOf("sh", "-c", READ, "sh", Names.relative(r.path, false), "${r.maxBytes.coerceIn(0, 1L shl 40)}"), c, area = r.area, readOnly = true)
            is FileWrite -> { space(); tool(r.work, listOf("sh", "-c", WRITE, "sh", Names.relative(r.path, false)), c) }
            is FileAppend -> { space(); tool(r.work, listOf("sh", "-c", APPEND, "sh", Names.relative(r.path, false)), c) }
            is FileMkdir -> { script(r.work, "mkdir -p -- \"\$1\"", listOf(Names.relative(r.path, false)), r.area); c.ok() }
            is FileDelete -> { script(r.work, EMPTY_OR_DELETE, listOf(Names.relative(r.path, r.area == "out")), r.area); c.ok() }
            is FileList -> c.ok(json(ListSerializer(String.serializer()),
                script(r.work, LIST, listOf(Names.relative(r.path)), area = r.area, readOnly = true).orEmpty().split('\u0000').filter { it.isNotEmpty() }))

            is DropPut -> { space(); c.ok(); received(c) { store.putDrop(r.session, r.area, r.name) { p -> receive(c, p) } } }
            is DropRemove -> { store.removeDrop(r.session, r.area); c.ok() }
            is BlobMissing -> c.ok(json(ListSerializer(String.serializer()), store.missing(r.repo, r.sha256)))
            is BlobPut -> { space(); c.ok(); received(c) { store.putBlob(r.repo, r.sha256) { p -> receive(c, p) } } }
            is SetCreate -> { store.createSet(r.repo, r.set, r.entries); c.ok() }
            is SetRemove -> { store.removeSet(r.repo, r.set); c.ok() }

            is AgentStart -> agent(r, c)
            is AgentStop -> { Names.id(r.session); active.values.filter { it.session == r.session }.forEach { stop(it, "stopped") }; c.ok() }
            AgentList -> c.ok(json(ListSerializer(String.serializer()), active.values.mapNotNull { it.session }))
            is HomeRemove -> { store.find(r.work)?.let { store.removeHome(it, r.home) }; c.ok() }
            is HomeRead -> homeTool(r.work, r.home, listOf("sh", "-c", READ, "sh", Names.relative(r.path, false), "${r.maxBytes.coerceIn(0, 1L shl 30)}"), c)
            is HomeList -> homeTool(r.work, r.home, listOf("sh", "-c", FIND, "sh", Names.relative(r.path, false)), c)

            else -> sandbox(r, c)
        }
    }

    // ---------------------------------------------------------------- the scripts of file operations

    /*
     * They run in a container that sees one tree and nothing else, so a link can only lead to the tree or to the
     * read-only image. Paths are arguments, never part of the script. Exit 44: no such file, 45: outside the tree.
     */
    private companion object {
        const val INSIDE = "r=\$(realpath -e -- \"./\$1\" 2>/dev/null) || exit 44; t=\$(pwd -P); case \$r in \"\$t\"|\"\$t\"/*) ;; *) exit 45 ;; esac; "
        const val STAT = "p=\"./\$1\"; if [ \"\$2\" = 1 ]; then $INSIDE p=\$r; rel=\${r#\"\$t\"}; rel=\${rel#/}; else [ -e \"\$p\" ] || [ -L \"\$p\" ] || exit 44; rel=\$1; fi; " +
            "stat -c '%F' -- \"\$p\" | tr '\\n' '\\0'; stat -c '%s' -- \"\$p\" | tr '\\n' '\\0'; stat -c '%a' -- \"\$p\" | tr '\\n' '\\0'; printf '%s' \"\$rel\""
        const val READ = INSIDE + "[ -f \"\$r\" ] || exit 44; exec head -c \"\$2\" -- \"\$r\""
        const val WRITE = "set -e; d=\$(dirname -- \"./\$1\"); mkdir -p -- \"\$d\"; t=\$(mktemp \"\$d/.agern-in.XXXXXX\"); cat >\"\$t\"; chmod 0644 \"\$t\"; mv -fT -- \"\$t\" \"./\$1\""
        const val APPEND = "set -e; d=\$(dirname -- \"./\$1\"); mkdir -p -- \"\$d\"; cat >>\"./\$1\""
        const val LIST = "[ -d \"./\$1\" ] && [ ! -L \"./\$1\" ] || exit 44; exec find \"./\$1\" -mindepth 1 -maxdepth 1 -printf '%f\\0'"
        const val FIND = "[ -d \"./\$1\" ] && [ ! -L \"./\$1\" ] || exit 44; exec find \"./\$1\" -type f -printf '%T@ %P\\0'"
        const val FETCH_BUNDLE = "set -e; [ -e .git ] || git init -q -b agern-empty .; cat >.git/agern-in.bundle; " +
            "git fetch -q --no-write-fetch-head --update-head-ok .git/agern-in.bundle \"\$@\"; rm -f .git/agern-in.bundle"
        /** The review output itself stays (it is a mount point); only what is in it goes. */
        const val EMPTY_OR_DELETE = "if [ -n \"\$1\" ]; then exec rm -rf --one-file-system -- \"./\$1\"; else exec find . -mindepth 1 -delete; fi"
        const val COPY = 64 * 1024
        const val WHOLE_TREE = "/agern-work"
    }

    private fun space() {
        if (store.freeSpace() < cfg.minFreeBytes) throw RunnerException("disk_full", "The runner's disk is almost full; nothing is started or written")
    }

    private fun receive(c: Conn, p: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        java.security.DigestOutputStream(Files.newOutputStream(p), md).use { c.stdinTo(it) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun received(c: Conn, block: () -> Unit) { block(); c.exit(ExitInfo(0)) }

    // ---------------------------------------------------------------- containers on the agent image

    private fun workdir(work: String, dir: String) = "/agern/workspaces/$work" + if (dir.isEmpty()) "" else "/${Names.relative(dir)}"

    private fun envFile(env: Map<String, String>): Path {
        val f = Files.createTempFile(envDir, "e-", ".env", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(f, env.entries.joinToString("") { (k, v) -> "$k=$v\n" })
        return f
    }

    private fun requireRootfs() = rootfs() ?: throw RunnerException("no_image", "Agents cannot start: ${problem() ?: "there is no agent image"}")
    private fun requireLimits() { if (cfg.cgroupParent == null) throw RunnerException("no_limits", "Agents cannot start: ${problem()}") }

    /** The `podman run` of a short-lived tool container that sees one area of [work]. */
    private fun toolArgs(
        name: String, slot: Int, binds: List<Bind>, workdir: String, command: List<String>, env: Path?, network: Boolean, work: String,
    ): List<String> {
        requireLimits()
        return PodmanArgs.run(
            cfg, name, slot, requireRootfs(), mapOf(PodmanArgs.LABEL_TOOL to "tool", PodmanArgs.LABEL_WORK to work), binds, workdir,
            env, network, minOf(cfg.agentMemoryBytes, 2L shl 30), cfg.agentCpus, 256, command,
        )
    }

    private fun toolName() = "agern-tool-${UUID.randomUUID()}"

    private fun area(slot: Int, work: String, area: String, readOnly: Boolean): Bind = when (area) {
        "tree" -> Bind(store.tree(slot), workdir(work, ""), readOnly)
        "out" -> Bind(store.out(slot), workdir(work, ""), readOnly)
        else -> throw ProtocolException("invalid area")
    }

    /** A streamed tool command in the tree (or review output) of [work]. */
    private fun tool(work: String, command: List<String>, c: Conn, area: String = "tree", readOnly: Boolean = false) {
        val slot = store.slot(work)
        val name = toolName()
        stream(toolArgs(name, slot, listOf(area(slot, work, area, readOnly)), workdir(work, ""), command, null, false, work), Active(name, slot, null), c, false, 600_000)
    }

    private fun homeTool(work: String, home: String, command: List<String>, c: Conn) {
        val slot = store.slot(work)
        val dir = store.home(slot, home)
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw RunnerException("no_home", "There is no such home")
        val name = toolName()
        stream(toolArgs(name, slot, listOf(Bind(dir, "/home/agent", true)), "/home/agent", command, null, false, work), Active(name, slot, null), c, false, 60_000)
    }

    /** Runs [script] with [args] in the tree; null for exit 44 (no such file). */
    private fun script(work: String, script: String, args: List<String>, area: String = "tree", readOnly: Boolean = false): String? {
        val slot = store.slot(work)
        val p = start(toolArgs(toolName(), slot, listOf(area(slot, work, area, readOnly)), workdir(work, ""), listOf("sh", "-c", script, "sh") + args, null, false, work))
        p.outputStream.close()
        val err = drain(p.errorStream)
        val out = p.inputStream.readNBytes(32 shl 20)
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroyForcibly(); throw RunnerException("timeout", "A file operation did not finish") }
        return when (p.exitValue()) {
            0 -> String(out, Charsets.UTF_8)
            44 -> null
            45 -> throw RunnerException("outside", "The path leads out of the work tree")
            else -> throw RunnerException("failed", "A file operation failed: ${err().takeLast(500).trim()}")
        }
    }

    private fun gitArgs(args: List<String>) =
        // Settings in the tree still apply, inside the container; the two that run programs on every command are off.
        listOf("git", "-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null") + args

    private fun git(r: GitRun, c: Conn) {
        val slot = store.slot(r.work)
        val env = envFile(BrokerScripts.withoutCredential(Names.env(r.env)) + mapOf("HOME" to "/tmp", "GIT_NO_REPLACE_OBJECTS" to "1", "GIT_GRAFT_FILE" to "/nonexistent/grafts"))
        try {
            val name = toolName()
            val argv = toolArgs(name, slot, listOf(area(slot, r.work, "tree", false)), workdir(r.work, r.dir), gitArgs(Names.args(r.args)), env, false, r.work)
            stream(argv, Active(name, slot, null), c, r.merge, r.timeoutMs.coerceIn(1000, 3_600_000))
        } finally {
            Files.deleteIfExists(env)
        }
    }

    // ---------------------------------------------------------------- the server's repositories

    /** The `podman run` of a command in the server's repository [repo]: that directory is all it sees. */
    private fun brokerArgs(name: String, repo: String, slot: Int, script: String, args: List<String>, env: Path? = null, network: Boolean = false): List<String> =
        toolArgs(name, slot, listOf(Bind(store.tree(slot), workdir(repo, ""))), workdir(repo, ""), listOf("sh", "-c", script, "sh") + args, env, network, repo)

    private fun broker(r: BrokerGit, c: Conn) {
        val args = Names.args(r.args)
        if (args.firstOrNull() !in BrokerScripts.COMMANDS) throw ProtocolException("invalid git command")
        if (r.remote != null && r.remote.url !in args) throw ProtocolException("the command is not about this address")
        if (r.remote != null) { space(); needFirewall() }
        val env = envFile(BrokerScripts.env(r.remote))
        try {
            val slot = store.createBroker(r.work)
            val name = toolName()
            stream(brokerArgs(name, r.work, slot, BrokerScripts.GIT, args, env, r.remote != null), Active(name, slot, null), c, true, r.timeoutMs.coerceIn(1000, 3_600_000))
        } finally {
            Files.deleteIfExists(env)
        }
    }

    /** Runs a tool container to its end with [input]; its stdout. */
    private fun output(argv: List<String>, what: String, input: String = ""): String {
        val p = start(argv)
        val err = drain(p.errorStream)
        val writer = Thread { runCatching { p.outputStream.use { it.write(input.toByteArray()) } } }.apply { isDaemon = true; start() }
        val out = p.inputStream.readNBytes(64 shl 20)
        if (!p.waitFor(10, TimeUnit.MINUTES)) { p.destroyForcibly(); throw RunnerException("timeout", "$what did not finish") }
        writer.join(1000)
        if (p.exitValue() != 0) throw RunnerException("failed", "$what failed: ${err().takeLast(800).trim()}")
        return String(out, Charsets.UTF_8)
    }

    /** `<object> <ref>` lines. What a tree answers is an agent's to choose, so anything else is dropped. */
    private fun refs(out: String): Map<String, String> = out.lineSequence().mapNotNull { l ->
        val sha = l.substringBefore(' ')
        if (SHA.matches(sha) && ' ' in l) l.substringAfter(' ') to sha else null
    }.toMap()
    private val SHA = Regex("^([0-9a-f]{40}|[0-9a-f]{64})$")

    private fun give(r: BrokerGive) {
        space()
        val from = store.brokerSlot(r.work)
        val to = store.create(Names.work(r.to))
        val what = "Bringing the repository into the work tree"
        for (m in r.refs) { Names.ref(m.src); Names.ref(m.dst) }
        fun tree(script: String) = toolArgs(toolName(), to, listOf(area(to, r.to, "tree", false)), workdir(r.to, ""),
            listOf("sh", "-c", script, "sh", Names.relative(r.toDir), if (r.gitDir) "git" else ""), null, false, r.to)
        val ours = refs(output(brokerArgs(toolName(), r.work, from, BrokerScripts.BROKER_REFS, emptyList()), what))
        val theirs = refs(output(tree(BrokerScripts.TREE_REFS), what))
        val changed = r.refs.filter { m ->
            val sha = ours[m.src] ?: throw RunnerException("no_ref", "The repository has no ${m.src}")
            if (m.dst.startsWith("refs/tags/")) m.dst !in theirs else theirs[m.dst] != sha
        }
        val wanted = r.refs.mapTo(HashSet()) { it.dst }
        val gone = if (!r.prune) emptyList() else theirs.keys.filter { it.startsWith("refs/remotes/origin/") && it != "refs/remotes/origin/HEAD" && it !in wanted }
        if (changed.isNotEmpty()) {
            val revs = changed.map { it.src }.distinct() + theirs.values.distinct().map { "^$it" }
            pipe(brokerArgs(toolName(), r.work, from, BrokerScripts.GIVE, emptyList()), tree(BrokerScripts.TREE_BUNDLE), what, revs.joinToString("\n", postfix = "\n"))
        }
        // First what is gone: its name may be in the way of a new one.
        if (gone.isNotEmpty()) output(tree(BrokerScripts.TREE_UPDATE), what, gone.joinToString("") { "delete $it\n" })
        if (changed.isNotEmpty()) output(tree(BrokerScripts.TREE_UPDATE), what, changed.joinToString("") { "update ${it.dst} ${ours[it.src]}\n" })
    }

    private fun take(r: BrokerTake) {
        space()
        val from = store.slot(r.from)
        val commit = Names.commit(r.commit)
        val to = store.createBroker(r.work)
        val what = "Taking the commits from the work tree"
        val ours = refs(output(brokerArgs(toolName(), r.work, to, BrokerScripts.TAKE_REFS, listOf(commit)), what))
        if (ours["refs/agern/in/$commit"] == commit) return
        val revs = listOf("HEAD") + ours.values.distinct().filter { it != commit }.map { "^$it" }
        val env = envFile(mapOf("HOME" to "/tmp", "GIT_NO_REPLACE_OBJECTS" to "1", "GIT_GRAFT_FILE" to "/nonexistent/grafts"))
        try {
            pipe(
                toolArgs(toolName(), from, listOf(area(from, r.from, "tree", false)), workdir(r.from, r.fromDir),
                    gitArgs(listOf("bundle", "create", "-q", "-", "--ignore-missing", "--stdin")), env, false, r.from),
                brokerArgs(toolName(), r.work, to, BrokerScripts.TAKE, listOf(commit, "${cfg.pushMaxBytes}")), what, revs.joinToString("\n", postfix = "\n"),
            )
        } finally {
            Files.deleteIfExists(env)
        }
    }

    /** Runs [producer] with its stdout as the stdin of [consumer]: two containers, neither of which sees the other's tree. */
    private fun pipe(producer: List<String>, consumer: List<String>, what: String, input: String = "") {
        val a = start(producer)
        Thread { runCatching { a.outputStream.use { it.write(input.toByteArray()) } } }.apply { isDaemon = true; start() }
        val aErr = drain(a.errorStream)
        val b = start(consumer)
        val bErr = drain(b.errorStream)
        drain(b.inputStream)
        try {
            runCatching { a.inputStream.use { i -> b.outputStream.use { o -> i.copyTo(o, COPY) } } }
            if (!a.waitFor(30, TimeUnit.MINUTES) || !b.waitFor(30, TimeUnit.MINUTES)) throw RunnerException("timeout", "$what did not finish")
            // Said by the side that checks: the other one only sees that nobody reads any more.
            when (b.exitValue()) {
                46 -> throw RunnerException("too_large", "The new commits are larger than the limit of ${cfg.pushMaxBytes shr 20} MB (AGERN_RUNNER_PUSH_MAX_MB)")
                47 -> if (a.exitValue() == 0) throw RunnerException("unexpected", "The work tree is not at the expected commit any more")
            }
            if (a.exitValue() != 0) throw RunnerException("failed", "$what failed: ${aErr().takeLast(800).trim()}")
            if (b.exitValue() != 0) throw RunnerException("failed", "$what failed: ${bErr().takeLast(800).trim()}")
        } finally {
            a.destroyForcibly(); b.destroyForcibly()
        }
    }

    private fun transfer(r: WorkTransfer) {
        space()
        val from = store.slot(r.from)
        val to = store.create(r.to)
        if (r.toDir.isNotEmpty()) script(r.to, "mkdir -p -- \"\$1\"", listOf(Names.relative(r.toDir)))
        val branch = r.branch?.let(Names::branch)
        val what = branch?.let { listOf("refs/heads/$it") } ?: listOf("--branches", "--remotes", "--tags", "HEAD")
        val specs = branch?.let { listOf("+refs/heads/$it:refs/heads/$it") } ?: listOf("+refs/heads/*:refs/heads/*", "+refs/remotes/*:refs/remotes/*", "+refs/tags/*:refs/tags/*")
        pipe(
            toolArgs(toolName(), from, listOf(area(from, r.from, "tree", false)), workdir(r.from, r.fromDir), gitArgs(listOf("bundle", "create", "-q", "-") + what), null, false, r.from),
            toolArgs(toolName(), to, listOf(area(to, r.to, "tree", false)), workdir(r.to, r.toDir), listOf("sh", "-c", FETCH_BUNDLE, "sh") + specs, null, false, r.to),
            "Copying the repository",
        )
    }

    private fun export(r: WorkExport) {
        space()
        val ours = r.from == Names.place(r.from) && runCatching { Names.broker(r.from) }.isSuccess
        val from = if (ours) store.brokerSlot(r.from) else store.slot(r.from)
        if (store.find(r.to) != null) throw RunnerException("exists", "The work tree ${r.to} exists already")
        val to = store.create(r.to)
        pipe(
            toolArgs(toolName(), from, listOf(area(from, r.from, "tree", true)), workdir(r.from, r.fromDir),
                gitArgs(listOf("--no-replace-objects", "archive", "--format=tar", Names.commit(r.commit))), null, false, r.from),
            toolArgs(toolName(), to, listOf(area(to, r.to, "tree", false)), workdir(r.to, ""), listOf("tar", "-x", "--no-same-owner", "-f", "-"), null, false, r.to),
            "Exporting the commit",
        )
    }

    private fun agent(r: AgentStart, c: Conn) {
        ready()
        val image = requireRootfs()
        val session = Names.id(r.session)
        if (active.values.any { it.session == session }) throw RunnerException("running", "This session has a running agent already")
        if (r.tool !in setOf("claude", "codex")) throw ProtocolException("invalid tool")
        // Everything is checked before anything is made.
        val vars = BrokerScripts.withoutCredential(Names.env(r.env))
        val args = Names.args(r.args)
        r.homeFiles.keys.forEach { Names.relative(it, false) }
        val slot = store.slot(r.work)
        if (r.resume && !Files.isDirectory(store.home(slot, r.home), LinkOption.NOFOLLOW_LINKS)) {
            throw RunnerException("no_home", "the files of this conversation are gone")
        }
        val home = store.homeFor(slot, r.home, Names.role(r.role))
        val seen = Names.work(r.reviewOf ?: r.work)
        val cwd = workdir(seen, r.dir)
        for ((path, text) in r.homeFiles) writeHome(slot, r.work, home, Names.relative(path, false), text)

        val binds = mutableListOf(Bind(store.tree(slot), workdir(seen, "")), Bind(home, "/home/agent"))
        if (r.tool == "claude" && Files.isDirectory(cfg.mcpDir)) binds += Bind(cfg.mcpDir, "/agern/mcp", readOnly = true)
        for (a in listOf("attachments", "images")) {
            val d = store.dropDir(a, session)
            Files.createDirectories(d)
            binds += Bind(d, "/agern/drops/$a/$session", readOnly = true)
        }
        r.files?.let { f ->
            val (repo, set) = f.split('/').takeIf { it.size == 2 } ?: throw ProtocolException("invalid file set")
            val d = store.setDir(repo, set)
            if (!Files.isDirectory(d)) throw RunnerException("no_files", "The project files are missing at the runner")
            binds += Bind(d, "/agern/files/$repo/$set", readOnly = true)
        }
        r.reviewOf?.let { run ->
            // The mount point is made by the tree's owner: made by the runtime, it would belong to nobody in the container.
            script(r.work, "mkdir -p -- \"\$1\"", listOf(".agern-run/review"))
            binds += Bind(store.out(store.slot(run)), workdir(seen, ".agern-run/review"), readOnly = true)
        }

        val env = envFile(vars + mapOf("HOME" to "/home/agent", "AGERN_MCP_PORT" to "${cfg.mcpPort}"))
        val name = "agern-agent-$session"
        try {
            val argv = PodmanArgs.run(
                cfg, name, slot, image, mapOf(PodmanArgs.LABEL_TOOL to "agent", PodmanArgs.LABEL_SESSION to session, PodmanArgs.LABEL_WORK to r.work),
                binds, cwd, env, true, cfg.agentMemoryBytes, cfg.agentCpus, cfg.agentPids,
                listOf("/usr/local/bin/agern-agent", r.tool) + args,
            )
            log.info("Agent {} ({}) starts in {}", session, r.role, r.work)
            stream(argv, Active(name, slot, session), c, r.merge, r.timeoutMs)
        } finally {
            Files.deleteIfExists(env)
        }
    }

    private fun writeHome(slot: Int, work: String, home: Path, path: String, text: String) {
        val p = start(toolArgs(toolName(), slot, listOf(Bind(home, "/home/agent")), "/home/agent", listOf("sh", "-c", "umask 077; $WRITE; chmod 0600 \"./\$1\"", "sh", path), null, false, work))
        val err = drain(p.errorStream)
        p.outputStream.use { it.write(text.toByteArray()) }
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) { p.destroyForcibly(); throw RunnerException("failed", "Preparing the agent's home failed: ${err().takeLast(500)}") }
    }

    // ---------------------------------------------------------------- processes

    private fun podmanEnv(pb: ProcessBuilder) { pb.environment().keys.retainAll(PODMAN_ENV) }
    private val PODMAN_ENV = setOf("PATH", "HOME", "USER", "LOGNAME", "XDG_RUNTIME_DIR", "CONTAINERS_CONF", "CONTAINERS_STORAGE_CONF", "CONTAINERS_REGISTRIES_CONF")

    private fun start(args: List<String>): Process {
        val pb = ProcessBuilder(args).directory(cfg.root.toFile())
        podmanEnv(pb)
        return pb.start()
    }

    /** Reads [s] on a thread, keeping its last 16 KiB. */
    private fun drain(s: InputStream): () -> String {
        val sb = StringBuilder()
        val t = Thread {
            runCatching {
                s.bufferedReader().use { r ->
                    val b = CharArray(4096)
                    while (true) { val n = r.read(b); if (n < 0) break; synchronized(sb) { sb.append(b, 0, n); if (sb.length > 32768) sb.delete(0, sb.length - 16384) } }
                }
            }
        }.apply { isDaemon = true; start() }
        return { t.join(2000); synchronized(sb) { sb.toString() } }
    }

    private fun local(args: List<String>): String {
        val p = start(args)
        p.outputStream.close()
        val err = drain(p.errorStream)
        val out = String(p.inputStream.readAllBytes())
        if (!p.waitFor(10, TimeUnit.MINUTES) || p.exitValue() != 0) { p.destroyForcibly(); throw RunnerException("podman", "${args.drop(1).take(2).joinToString(" ")} failed: ${err().takeLast(800).trim()}") }
        return out
    }

    /**
     * Runs [argv] attached to the connection. The container is removed when the process ends, the time is up, the client
     * asks for it or the connection closes, whichever comes first.
     */
    private fun stream(argv: List<String>, a: Active, c: Conn, merge: Boolean, timeoutMs: Long?) {
        active[a.name] = a
        try {
            val p = start(argv)
            c.ok()
            val done = AtomicBoolean(false)
            val outs = listOf(p.inputStream to Frame.STDOUT, p.errorStream to (if (merge) Frame.STDOUT else Frame.STDERR)).map { (s, type) ->
                Thread {
                    try {
                        val b = ByteArray(Frame.CHUNK)
                        while (true) { val n = s.read(b); if (n < 0) break; c.writer.write(type, b, 0, n) }
                    } catch (_: IOException) {
                        // The client is gone (or the process was killed).
                        if (!done.get()) stop(a, "the connection was closed")
                    }
                }.apply { isDaemon = true; start() }
            }
            Thread {
                try {
                    while (true) {
                        val f = c.reader.next() ?: break
                        when (f.type) {
                            Frame.STDIN -> runCatching { p.outputStream.write(f.data); p.outputStream.flush() }
                            Frame.STDIN_END -> runCatching { p.outputStream.close() }
                            Frame.KILL -> stop(a, "stopped")
                            else -> break
                        }
                    }
                } catch (_: Exception) {
                }
                if (!done.get()) stop(a, "the connection was closed")
            }.apply { isDaemon = true; start() }
            var timedOut = false
            if (timeoutMs == null) p.waitFor()
            else if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { timedOut = true; stop(a, "the time limit"); p.waitFor(20, TimeUnit.SECONDS) }
            outs.forEach { it.join(5000) }
            done.set(true)
            if (p.isAlive) p.destroyForcibly()
            c.exit(ExitInfo(if (timedOut || p.isAlive) -1 else p.exitValue(), timedOut, a.stopped))
        } finally {
            active -= a.name
        }
    }

    /** Removes the container by force. Podman may not have created it yet, so this is tried until its process has ended. */
    private fun stop(a: Active, why: String) {
        if (a.stopped == null) a.stopped = why
        Thread {
            for (i in 0 until 60) {
                if (active[a.name] !== a) break
                runCatching { local(listOf(cfg.podman, "rm", "--force", "--time", if (why == "stopped") "3" else "0", "--ignore", a.name)) }
                Thread.sleep(500)
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopWork(work: String) {
        val slot = store.find(work) ?: return
        active.values.filter { it.slot == slot }.forEach { stop(it, "the work tree was removed") }
        for (i in 0 until 60) { if (active.values.none { it.slot == slot }) return; Thread.sleep(250) }
        throw RunnerException("busy", "The work tree is still in use")
    }

    /** Stops the agents and sandboxes of trees over the limit, and all of them when the disk is nearly full (a watchdog, not a quota) or the firewall rules are gone. */
    private fun watchDisk() {
        while (true) {
            Thread.sleep(cfg.diskCheckSeconds * 1000)
            runCatching {
                val low = store.freeSpace() < cfg.minFreeBytes
                val open = (active.isNotEmpty() || boxes.isNotEmpty()) && cfg.checkFirewall && !firewalled()
                val agentsOf = active.values.filter { it.session != null && it.slot != null }.groupBy { it.slot!! }
                val boxesOf = boxes.entries.groupBy({ it.value }, { it.key })
                for (slot in agentsOf.keys + boxesOf.keys) {
                    val agents = agentsOf[slot].orEmpty()
                    val why = when {
                        open -> "the firewall rules for containers are gone"
                        low -> "the runner's disk is almost full"
                        store.diskUsage(slot) > cfg.workMaxBytes -> "the work tree is larger than the limit of ${cfg.workMaxBytes shr 20} MB"
                        else -> continue
                    }
                    log.warn("Stopping {} agent(s) and {} sandbox container(s) in slot {}: {}", agents.size, boxesOf[slot].orEmpty().size, slot, why)
                    agents.forEach { stop(it, why) }
                    // The server sees that the sandbox is gone and makes a new one when it is needed again.
                    boxesOf[slot]?.let { names -> podman.removeContainers(names); names.forEach { boxes -= it } }
                }
            }.onFailure { log.warn("Checking the disk usage failed: {}", it.message) }
        }
    }

    // ---------------------------------------------------------------- build sandboxes

    private fun sandbox(r: Request, c: Conn) {
        when (r) {
            is SbNetwork -> { podman.createNetwork(Names.sandbox(r.name), Names.labels(r.labels)); c.ok() }
            is SbStart -> {
                space(); requireLimits()
                needFirewall()
                val (spec, slot) = spec(r)
                boxes[spec.name] = slot
                podman.startContainer(spec); linkMember(r); c.ok()
            }
            is SbExec -> {
                val user = r.uid?.let { ExecUser(it, r.gid ?: it, "agern", "/") }
                val base = PodmanRuntime.execArgs(SandboxConfig(podmanBin = cfg.podman), Names.sandbox(r.name), Names.target(r.workdir), Names.args(r.command), user?.copy(home = r.env["HOME"] ?: "/", name = r.env["USER"] ?: "agern"))
                // Not a container of its own, so stopping means ending the client; the server restarts the sandbox then.
                execStream(base, c, r.timeoutMs.coerceIn(1000, 24 * 3_600_000L))
            }
            is SbRestart -> { podman.restartContainer(Names.sandbox(r.name)); c.ok() }
            is SbRemove -> { podman.removeContainers(r.names.map(Names::sandbox)); r.names.forEach { boxes -= it }; c.ok() }
            is SbNetworkRemove -> { podman.removeNetwork(Names.sandbox(r.name)); c.ok() }
            SbList -> c.ok(json(ListSerializer(LabelledDto.serializer()), podman.listContainers().map { LabelledDto(it.name, it.runId) }))
            SbNetworks -> c.ok(json(ListSerializer(LabelledDto.serializer()), podman.listNetworks().map { LabelledDto(it.name, it.runId) }))
            is SbLogs -> c.ok(JsonPrimitive(podman.logs(Names.sandbox(r.name), r.lines.coerceIn(1, 1000))))
            is ImagePorts -> c.ok(json(ListSerializer(String.serializer()), podman.exposedPorts(Names.image(r.image))))
            is ImageInfo -> c.ok(podman.imageInfo(Names.image(r.image))?.let { json(ImageDto.serializer(), dto(it)) })
            is ImagePull -> { space(); podman.pullImage(Names.image(r.image)); c.ok() }
            is ImageCommit -> { space(); podman.commitContainer(Names.sandbox(r.container), Names.image(r.image), Names.labels(r.labels)); c.ok() }
            ImagePrepared -> c.ok(json(ListSerializer(ImageDto.serializer()), podman.listPreparedImages().map(::dto)))
            is ImageRemove -> c.ok(JsonPrimitive(podman.removeImage(Names.image(r.id))))
            else -> throw ProtocolException("unknown operation")
        }
    }

    private fun dto(i: LocalImage) = ImageDto(i.id, i.createdAt.toString(), i.sizeBytes, i.labels, i.tags)

    private fun member(m: MountRef): String? = m.name?.takeIf { m.kind == "tree" }?.let { Names.relative(it, false) }

    /**
     * A member repository of a workspace run: the whole tree is mounted at [WHOLE_TREE] and the target is a link into it,
     * resolved in the container. A mount of the directory itself would follow a link an agent put in its path.
     */
    private fun linkMember(r: SbStart) {
        for (m in r.mounts) {
            val path = member(m) ?: continue
            val res = podman.exec(r.name, listOf("sh", "-c", "rmdir \"\$1\" 2>/dev/null; ln -s \"\$2\" \"\$1\"", "sh", Names.target(m.target), "$WHOLE_TREE/$path"), "/", 60_000, ExecUser.ROOT)
            if (res.exitCode != 0) throw RunnerException("failed", "The image already has files at ${m.target}: ${res.output.takeLast(300)}")
        }
    }

    private fun spec(r: SbStart): Pair<ContainerSpec, Int> {
        val work = if (r.work.startsWith("run:")) store.ofRun(Names.id(r.work.removePrefix("run:"))) ?: throw RunnerException("no_work", "The run has no work tree") else r.work
        val slot = store.slot(work)
        val mounts = r.mounts.map { m ->
            val source = when (m.kind) {
                "tree" -> store.tree(slot)
                "out" -> store.out(slot)
                "cache" -> store.cache(slot, m.name ?: throw ProtocolException("cache without a name"))
                "files" -> (m.name ?: "").split('/').takeIf { it.size == 2 }?.let { store.setDir(it[0], it[1]) } ?: throw ProtocolException("invalid file set")
                else -> throw ProtocolException("invalid mount")
            }
            SandboxMount(source.toString(), if (member(m) != null) WHOLE_TREE else Names.target(m.target), volume = false, readOnly = m.readOnly || m.kind == "files")
        }
        for (v in r.env.values) if ('\u0000' in v) throw ProtocolException("invalid environment")
        return ContainerSpec(
            name = Names.sandbox(r.name), image = Names.image(r.image), labels = Names.labels(r.labels), network = Names.sandbox(r.network),
            networkAlias = r.alias?.let(Names::alias), env = r.env.onEach { Names.env(mapOf(it.key to "")) }, mounts = mounts,
            workdir = if (r.mounts.any { member(it) != null }) "/" else r.workdir?.let(Names::target),
            cpus = r.cpus, memoryBytes = r.memoryBytes, pidsLimit = r.pids, entrypoint = r.entrypoint?.also { if (it != "sh") throw ProtocolException("invalid entrypoint") },
            command = Names.args(r.command), user = r.user?.let(Names::user), pull = r.pull,
            idMapArgs = PodmanArgs.idMapArgs(PodmanArgs.idMap(slot, r.ownerUid)),
        ) to slot
    }

    private fun execStream(argv: List<String>, c: Conn, timeoutMs: Long) {
        val p = start(argv)
        p.outputStream.close()
        c.ok()
        val gone = AtomicBoolean(false)
        val outs = listOf(p.inputStream, p.errorStream).map { s ->
            Thread {
                try {
                    val b = ByteArray(Frame.CHUNK)
                    while (true) { val n = s.read(b); if (n < 0) break; c.writer.write(Frame.STDOUT, b, 0, n) }
                } catch (_: IOException) {
                    gone.set(true); p.destroyForcibly()
                }
            }.apply { isDaemon = true; start() }
        }
        Thread { runCatching { while (c.reader.next()?.type.let { it != null && it != Frame.KILL }) { /* nothing else is expected */ } }; p.destroyForcibly() }
            .apply { isDaemon = true; start() }
        val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) { p.destroyForcibly(); p.waitFor(5, TimeUnit.SECONDS) }
        outs.forEach { it.join(5000) }
        c.exit(ExitInfo(if (finished) p.exitValue() else -1, !finished))
    }

    private fun dir700(p: Path) {
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(p, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    }
}

private val SECRET_KEY = Regex("TOKEN|SECRET|PASSWORD|KEY$|GIT_CONFIG_VALUE")

/** The credentials in [r]: secret variables (of `AUTHORIZATION: basic <value>` the value) and the texts in a login file. */
internal fun secretsIn(r: Request): List<String> {
    if (r is BrokerGit) return listOfNotNull(r.remote?.token).flatMap { listOf(it, BrokerScripts.basic(it)) }
    val env = when (r) { is AgentStart -> r.env; is GitRun -> r.env; is SbStart -> r.env; is SbExec -> r.env; else -> return emptyList() }
    fun strings(e: JsonElement): List<String> = when (e) {
        is kotlinx.serialization.json.JsonObject -> e.values.flatMap(::strings)
        is kotlinx.serialization.json.JsonArray -> e.flatMap(::strings)
        is JsonPrimitive -> if (e.isString) listOf(e.content) else emptyList()
    }
    // The MCP token in the other home file is recognised by its form.
    val files = (r as? AgentStart)?.homeFiles.orEmpty().values.flatMap { t -> runCatching { strings(RunnerJson.parseToJsonElement(t)) }.getOrDefault(emptyList()) }
    return env.filterKeys(SECRET_KEY::containsMatchIn).values.map { it.substringAfterLast(' ') } + files.filter { it.length >= 20 }
}
