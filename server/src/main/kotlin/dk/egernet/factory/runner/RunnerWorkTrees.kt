package dk.egernet.factory.runner

import dk.egernet.factory.git.GitException
import dk.egernet.factory.git.OutsideTreeException
import dk.egernet.factory.git.TreeFile
import dk.egernet.factory.git.WorkTrees
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Names of work trees as paths. [ROOT] is where containers see them; on the host it does not exist, so code that opens
 * such a path directly finds nothing.
 */
object WorkPaths {
    val ROOT: Path = Path.of("/agern/workspaces")
    /** Not a possible user name. */
    const val SCRATCH = "~scratch"
    /** Throw-away repositories of the server; not a possible user name either. */
    const val GIT = "~git"
    /** The server's repository of [repo] for [user] (docs/ARCHITECTURE.md §9 "Repositories of the server"). */
    fun broker(user: String, repo: String): Path = ROOT.resolve(user).resolve(repo).resolve("git")
    fun isBroker(p: Path): Boolean = p.startsWith(ROOT) && ROOT.relativize(p).let { (it.nameCount == 3 && it.endsWith("git")) || (it.nameCount == 2 && it.startsWith(GIT)) }
    const val DROPS = "/agern/drops"
    const val FILES = "/agern/files"

    /** The work a path belongs to and the rest of the path in it. */
    fun split(p: Path): Pair<String, String> {
        val rel = p.normalize().let { if (it.startsWith(ROOT)) ROOT.relativize(it) else throw GitException("Not a work tree: $p") }
        val names = rel.map { it.toString() }
        val n = when {
            names.size >= 2 && (names[0] == SCRATCH || names[0] == GIT) -> 2
            names.size >= 3 && (names[2] == "main" || names[2] == "git") -> 3
            names.size >= 4 -> 4
            else -> throw GitException("Not a work tree: $p")
        }
        return names.take(n).joinToString("/") to names.drop(n).joinToString("/")
    }

    fun work(p: Path): String = split(p).first

    /** A new tree for an export of the repository at [repoDir]. */
    fun exportOf(repoDir: Path): Path = ROOT.resolve(work(repoDir).split('/').take(2).joinToString("/")).resolve("exports").resolve(UUID.randomUUID().toString())

    /** Where a file is: its work, `tree` or `out` (the run's review output, not a part of the tree), and the path there. */
    fun locate(p: Path): Triple<String, String, String> {
        val (work, rest) = split(p)
        val out = RunnerWorkTrees.OUT_DIR
        return if (rest == out || rest.startsWith("$out/")) Triple(work, "out", rest.removePrefix(out).removePrefix("/")) else Triple(work, "tree", rest)
    }
}

/** [WorkTrees] at the runner: every operation runs in a container that sees only the tree it is about. */
class RunnerWorkTrees(private val client: RunnerClient) : WorkTrees {
    override val isolated get() = true

    companion object {
        /** Where the review output of a run is seen in its work tree. */
        const val OUT_DIR = ".agern-run/review"
    }

    private fun request(cwd: Path, args: List<String>, env: Map<String, String>, timeoutSec: Long, merge: Boolean): GitRun {
        val (work, dir) = WorkPaths.split(cwd)
        return GitRun(work, dir, args, env - "HOME" - "PATH", timeoutSec * 1000, merge)
    }

    override fun git(cwd: Path?, args: List<String>, env: Map<String, String>, stdin: String?, timeoutSec: Long): Pair<Int?, String> {
        if (WorkPaths.isBroker(requireNotNull(cwd))) return broker(cwd, args, null, stdin, timeoutSec)
        val r = client.run(request(cwd, args, env, timeoutSec, false), stdin?.let { ByteArrayInputStream(it.toByteArray()) }, splitErrors = true)
        val (code, out) = output(args, r)
        // What git answers is read as data, so its warnings (an agent's repository can cause any) must not be part of it.
        return code to if (code == 0) out else out + r.errors()
    }

    private fun output(args: List<String>, r: RunnerOutput): Pair<Int?, String> {
        // Output beyond the limit would be parsed as if it were complete.
        if (r.truncated) throw dk.egernet.factory.git.GitOutputTooLarge("git ${args.firstOrNull()} wrote too much output")
        return (if (r.exit.timedOut) null else r.exit.code) to r.text()
    }

    override fun gitToFile(cwd: Path, args: List<String>, env: Map<String, String>, out: Path, timeoutSec: Long): Pair<Int?, String> =
        client.stream(request(cwd, args, env, timeoutSec, false)).use { s ->
            s.endStdin()
            val err = StringBuilder()
            val exit = Files.newOutputStream(out).use { o -> s.pump({ o.write(it) }, { if (err.length < 16384) err.append(String(it)) }) }
            (if (exit.timedOut) null else exit.code) to err.toString()
        }

    private fun file(p: Path, follow: Boolean): TreeFile? {
        val (work, area, path) = WorkPaths.locate(p)
        val s = try {
            client.call(FileStatOp(work, path, follow, area), FileStat.serializer())
        } catch (e: RunnerException) {
            when (e.code) { "no_work" -> null; "outside" -> throw OutsideTreeException(); else -> throw e }
        } ?: return null
        val base = WorkPaths.ROOT.resolve(work).let { if (area == "out") it.resolve(OUT_DIR) else it }
        return TreeFile(base.resolve(s.path), s.type == "file", s.type == "dir", s.size, s.mode)
    }

    override fun stat(p: Path): TreeFile? = file(p, false)

    override fun resolve(root: Path, p: Path): TreeFile? {
        if (!p.normalize().startsWith(root.normalize())) throw OutsideTreeException()
        return file(p, true)?.also { if (!it.real.startsWith(root.normalize())) throw OutsideTreeException() }
    }

    override fun list(p: Path): List<String> {
        // Above the trees: the names of the works themselves.
        val rel = if (p.normalize().startsWith(WorkPaths.ROOT)) WorkPaths.ROOT.relativize(p.normalize()).toString() else throw GitException("Not a work tree: $p")
        val depth = rel.split('/').filter { it.isNotEmpty() }.size
        if (depth < 3 || (depth == 3 && !rel.endsWith("/main"))) {
            val prefix = if (rel.isEmpty()) "" else "$rel/"
            return client.call(WorkList, ListSerializer(WorkInfo.serializer())).orEmpty().map { it.work }.filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix).substringBefore('/') }.distinct()
        }
        val (work, area, path) = WorkPaths.locate(p)
        return try {
            client.call(FileList(work, path, area), ListSerializer(String.serializer())).orEmpty()
        } catch (e: RunnerException) {
            if (e.code == "no_work") emptyList() else throw e
        }
    }

    override fun read(p: Path, max: Long): ByteArray {
        val (work, area, path) = WorkPaths.locate(p)
        val r = client.run(FileRead(work, path, max, area), limit = max.coerceAtMost(256L shl 20).toInt(), head = true)
        if (r.exit.code == 45) throw OutsideTreeException()
        if (r.exit.code != 0) throw IOException("$p could not be read")
        return r.out
    }

    override fun open(p: Path): InputStream {
        val (work, area, path) = WorkPaths.locate(p)
        val s = client.stream(FileRead(work, path, Long.MAX_VALUE, area))
        s.endStdin()
        val out = java.io.PipedOutputStream()
        val input = object : java.io.PipedInputStream(out, 256 * 1024) {
            @Volatile var failed: String? = null
            override fun read(): Int = super.read().also { if (it < 0) failed?.let { m -> throw IOException(m) } }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it < 0) failed?.let { m -> throw IOException(m) } }
            override fun close() { super.close(); s.close() }
        }
        Thread {
            // A file cut short must not look like a whole one.
            val ok = runCatching { s.pump({ out.write(it) }).code == 0 }.getOrDefault(false)
            if (!ok) input.failed = "$p could not be read"
            runCatching { out.close() }
            s.close()
        }.apply { isDaemon = true; start() }
        return input
    }

    private fun send(r: Request, data: ByteArray, p: Path) {
        val res = client.run(r, ByteArrayInputStream(data))
        if (res.exit.code != 0) throw IOException("$p could not be written: ${res.text().takeLast(300)}")
    }

    override fun write(p: Path, data: ByteArray) { val (work, path) = WorkPaths.split(p); send(FileWrite(work, path), data, p) }
    override fun append(p: Path, text: String) { val (work, path) = WorkPaths.split(p); send(FileAppend(work, path), text.toByteArray(), p) }

    override fun mkdirs(p: Path) {
        val (work, area, path) = WorkPaths.locate(p)
        client.call(WorkCreate(work))
        if (path.isNotEmpty()) client.call(FileMkdir(work, path, area))
    }

    override fun delete(p: Path) {
        val (work, area, path) = WorkPaths.locate(p)
        if (path.isEmpty() && area == "tree") client.call(WorkRemove(work)) else try {
            client.call(FileDelete(work, path, area))
        } catch (e: RunnerException) {
            if (e.code != "no_work") throw e
        }
    }

    override fun broker(repo: Path, args: List<String>, remote: Remote?, stdin: String?, timeoutSec: Long): Pair<Int?, String> =
        output(args, client.run(BrokerGit(WorkPaths.work(repo), args, remote, timeoutSec * 1000), stdin?.let { ByteArrayInputStream(it.toByteArray()) }))

    override fun give(repo: Path, to: Path, refs: List<RefMap>, prune: Boolean, gitDir: Boolean) {
        val (work, dir) = WorkPaths.split(to)
        client.call(BrokerGive(WorkPaths.work(repo), work, dir, refs, prune, gitDir))
    }

    override fun take(from: Path, commit: String, repo: Path) {
        val (work, dir) = WorkPaths.split(from)
        client.call(BrokerTake(work, dir, commit, WorkPaths.work(repo)))
    }

    override fun rename(from: Path, to: Path) { client.call(WorkRename(WorkPaths.work(from), WorkPaths.work(to))) }

    /** Every tree of [repo], whoever owns it, with what it is called when the repository is [other]. */
    fun ofRepo(repo: String, other: String): List<Pair<Path, Path>> =
        client.call(WorkList, ListSerializer(WorkInfo.serializer())).orEmpty().map { it.work.split('/') }
            .filter { it.size >= 3 && it[1].equals(repo, ignoreCase = true) }
            .map { n -> WorkPaths.ROOT.resolve(n.joinToString("/")) to WorkPaths.ROOT.resolve((listOf(n[0], other) + n.drop(2)).joinToString("/")) }

    override fun transfer(from: Path, to: Path, branch: String?) {
        val (f, fd) = WorkPaths.split(from)
        val (t, td) = WorkPaths.split(to)
        client.call(WorkTransfer(f, fd, t, td, branch))
    }

    override fun export(from: Path, commit: String, to: Path) {
        val (f, fd) = WorkPaths.split(from)
        client.call(WorkExport(f, fd, commit, WorkPaths.work(to)))
    }

    /** A new, empty scratch tree. */
    fun scratch(): Path = WorkPaths.ROOT.resolve(WorkPaths.SCRATCH).resolve(UUID.randomUUID().toString()).also { mkdirs(it) }
}
