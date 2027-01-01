package dk.egernet.factory.git

import dk.egernet.factory.runner.RefMap
import dk.egernet.factory.runner.Remote
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** What the server may ask about a file in a work tree. [real]: the path with links resolved. */
data class TreeFile(val real: Path, val isFile: Boolean, val isDirectory: Boolean, val size: Long, val mode: Int)

/** The file or its path leads out of the work tree. */
class OutsideTreeException : RuntimeException("The path leads out of the work tree")

/**
 * The one way the server's code reaches a directory an agent can write to (docs/ARCHITECTURE.md §9 "Isolation"): git
 * commands and file operations on the trees below `workspaces/`. [HostWorkTrees] works on this host, for development and
 * tests; [dk.egernet.factory.runner.RunnerWorkTrees] has the runner do it in a container that sees only that tree.
 * Blocking.
 */
interface WorkTrees {
    /** The trees are the runner's: a run is a repository of its own instead of a linked worktree. */
    val isolated: Boolean

    /** Exit code (null: timed out) and output of `git <args>` in [cwd]: stdout, and stderr too when git fails (on this host always). */
    fun git(cwd: Path?, args: List<String>, env: Map<String, String>, stdin: String? = null, timeoutSec: Long = 600): Pair<Int?, String>

    /** As [git], with stdout written to the server's own file [out]. */
    fun gitToFile(cwd: Path, args: List<String>, env: Map<String, String>, out: Path, timeoutSec: Long = 600): Pair<Int?, String>

    /** The file at [p], links not followed (they are neither file nor directory); null when there is none. */
    fun stat(p: Path): TreeFile?
    /** [p] with links resolved, which must stay below [root]; null when it does not exist. @throws OutsideTreeException */
    fun resolve(root: Path, p: Path): TreeFile?
    fun exists(p: Path): Boolean = stat(p) != null
    fun isDirectory(p: Path): Boolean = stat(p)?.isDirectory == true
    fun isRegularFile(p: Path): Boolean = stat(p)?.isFile == true
    /** Names in the directory [p]; empty when it is not one. */
    fun list(p: Path): List<String>
    /** At most [max] bytes. */
    fun read(p: Path, max: Long): ByteArray
    fun open(p: Path): InputStream
    /** Creates or replaces a file, with its parent directories. */
    fun write(p: Path, data: ByteArray)
    fun append(p: Path, text: String)
    fun mkdirs(p: Path)
    /** Deletes [p] with everything in it; links are deleted, never followed. */
    fun delete(p: Path)

    /**
     * Isolated only: `git <args>` in the server's own repository [repo], which no agent can reach; [remote] is the one
     * address it may connect to (docs/ARCHITECTURE.md §9 "Repositories of the server"). Exit code and output as [git].
     */
    fun broker(repo: Path, args: List<String>, remote: Remote?, stdin: String? = null, timeoutSec: Long = 600): Pair<Int?, String> = throw UnsupportedOperationException()
    /** Isolated only: brings [refs] of the server's repository [repo] into the repository (or git directory) at [to]. */
    fun give(repo: Path, to: Path, refs: List<RefMap>, prune: Boolean = false, gitDir: Boolean = false): Unit = throw UnsupportedOperationException()
    /** Isolated only: brings [commit], HEAD of the repository at [from], into the server's repository [repo] as `refs/agern/in/<commit>`. */
    fun take(from: Path, commit: String, repo: Path): Unit = throw UnsupportedOperationException()

    /** Isolated only: gives the whole tree [from] the name [to]; refused while something runs in it. */
    fun rename(from: Path, to: Path): Unit = throw UnsupportedOperationException()
    /** Isolated only: fills the repository at [to] (created when missing) with [from]'s refs, or with its [branch] alone. */
    fun transfer(from: Path, to: Path, branch: String? = null): Unit = throw UnsupportedOperationException()
    /** Isolated only: the files of [commit] of the repository at [from] in the new tree [to]. */
    fun export(from: Path, commit: String, to: Path): Unit = throw UnsupportedOperationException()
}

/** Everything directly on this host, as the server's user: development and tests only, together with host agents. */
class HostWorkTrees(private val path: String) : WorkTrees {
    override val isolated get() = false

    private fun start(cwd: Path?, args: List<String>, env: Map<String, String>): ProcessBuilder {
        val pb = ProcessBuilder(listOf("git") + args)
        if (cwd != null) pb.directory(cwd.toFile())
        pb.environment().clear()
        pb.environment()["PATH"] = path
        pb.environment().putAll(env)
        env["HOME"]?.let { Files.createDirectories(Path.of(it)) }
        return pb
    }

    override fun git(cwd: Path?, args: List<String>, env: Map<String, String>, stdin: String?, timeoutSec: Long): Pair<Int?, String> {
        val p = start(cwd, args, env).redirectErrorStream(true).start()
        val writer = stdin?.let { s -> Thread { runCatching { p.outputStream.bufferedWriter().use { it.write(s) } } }.apply { isDaemon = true; start() } }
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); return null to out }
        writer?.join(5000)
        return p.exitValue() to out
    }

    override fun gitToFile(cwd: Path, args: List<String>, env: Map<String, String>, out: Path, timeoutSec: Long): Pair<Int?, String> {
        val p = start(cwd, args, env).redirectOutput(out.toFile()).start()
        val err = p.errorStream.bufferedReader().readText()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); return null to err }
        return p.exitValue() to err
    }

    private fun describe(p: Path): TreeFile {
        val o = LinkOption.NOFOLLOW_LINKS
        val mode = runCatching { Files.getAttribute(p, "unix:mode", o) as Int and 0b111_111_111 }.getOrDefault(0b110_100_100)
        return TreeFile(p, Files.isRegularFile(p, o), Files.isDirectory(p, o), runCatching { Files.size(p) }.getOrDefault(0), mode)
    }

    override fun stat(p: Path): TreeFile? = if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) describe(p) else null

    override fun resolve(root: Path, p: Path): TreeFile? {
        val real = try { p.toRealPath() } catch (e: java.nio.file.NoSuchFileException) { return null } catch (e: Exception) { throw OutsideTreeException() }
        if (!real.startsWith(root.toRealPath())) throw OutsideTreeException()
        return describe(real)
    }

    override fun list(p: Path): List<String> =
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) emptyList() else Files.list(p).use { s -> s.map { it.fileName.toString() }.toList() }

    override fun read(p: Path, max: Long): ByteArray = open(p).use { it.readNBytes(max.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
    override fun open(p: Path): InputStream = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)
    override fun write(p: Path, data: ByteArray) { Files.createDirectories(p.parent); Files.write(p, data) }
    override fun append(p: Path, text: String) {
        Files.createDirectories(p.parent)
        Files.writeString(p, text, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
    }
    override fun mkdirs(p: Path) { Files.createDirectories(p) }
    override fun delete(p: Path) = dk.egernet.factory.images.SafeFiles.deleteTree(p)
}
