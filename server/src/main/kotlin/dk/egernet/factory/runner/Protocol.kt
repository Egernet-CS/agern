package dk.egernet.factory.runner

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * The protocol between the server and the runner (docs/ARCHITECTURE.md §9 "Isolation"). One connection carries one
 * operation. The client sends one [Frame.REQUEST] ([Envelope]); the runner answers with one [Frame.REPLY] ([Reply]).
 * Operations with streams go on with [Frame.STDIN]/[Frame.STDIN_END]/[Frame.KILL] from the client and
 * [Frame.STDOUT]/[Frame.STDERR]/[Frame.EXIT] from the runner. Closing the connection ends the operation and removes its
 * container. Nothing here depends on the transport: any byte stream will do.
 */
const val RUNNER_PROTOCOL = 2

/** Strict on purpose: an unknown field or operation is an error, never ignored. */
val RunnerJson = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = false }

object Frame {
    const val REQUEST = 'H'.code
    const val REPLY = 'R'.code
    const val STDIN = 'I'.code
    const val STDIN_END = 'E'.code
    const val KILL = 'K'.code
    const val STDOUT = 'O'.code
    const val STDERR = 'X'.code
    const val EXIT = 'Q'.code

    /** Larger frames are refused; streams are cut into smaller ones. */
    const val MAX = 4 shl 20
    const val CHUNK = 64 * 1024
}

class FrameData(val type: Int, val data: ByteArray)

/** Reads frames: one type byte, a four-byte big-endian length, the payload. */
class FrameReader(input: InputStream) {
    private val din = DataInputStream(input)

    /** The next frame, or null when the other side closed the stream between frames. */
    fun next(): FrameData? {
        val type = din.read()
        if (type < 0) return null
        val n = din.readInt()
        if (n < 0 || n > Frame.MAX) throw ProtocolException("frame of $n bytes")
        val b = ByteArray(n)
        din.readFully(b)
        return FrameData(type, b)
    }

    fun expect(type: Int): ByteArray {
        val f = next() ?: throw EOFException("the connection was closed")
        if (f.type != type) throw ProtocolException("unexpected frame ${f.type}")
        return f.data
    }
}

/** Writes frames; safe to use from several threads. */
class FrameWriter(private val out: OutputStream) {
    @Synchronized
    fun write(type: Int, data: ByteArray = EMPTY, off: Int = 0, len: Int = data.size) {
        val b = ByteBuffer.allocate(5 + len)
        b.put(type.toByte()).putInt(len).put(data, off, len)
        out.write(b.array())
        out.flush()
    }

    private companion object { val EMPTY = ByteArray(0) }
}

class ProtocolException(message: String) : RuntimeException(message)

@Serializable
data class Envelope(val v: Int, val request: Request)

@Serializable
data class Reply(val ok: Boolean, val value: JsonElement? = null, val code: String? = null, val message: String? = null)

@Serializable
data class ExitInfo(val code: Int, val timedOut: Boolean = false, /** Why the runner stopped it, e.g. the disk limit. */ val reason: String? = null)

/** What a sandbox container mounts: names, never host paths. */
@Serializable
data class MountRef(
    /** `tree` (the work tree), `out` (its review output), `cache` (a cache of the work, [name]) or `files` (a file set, [name]). */
    val kind: String,
    val target: String,
    val name: String? = null,
    val readOnly: Boolean = false,
)

@Serializable
data class WorkInfo(val work: String, val slot: Int)

@Serializable
data class FileStat(/** `file`, `dir` or `other`. */ val type: String, val size: Long, val mode: Int, /** Relative to the tree, links resolved. */ val path: String)

@Serializable
data class HelloInfo(val protocol: Int, val version: String, val agentImage: String?, val problem: String? = null)

@Serializable
data class ImageDto(val id: String, val createdAt: String, val sizeBytes: Long, val labels: Map<String, String> = emptyMap(), val tags: List<String> = emptyList())

@Serializable
data class LabelledDto(val name: String, val runId: String)

/** One entry of a file set: a path in the set and the SHA-256 of a stored blob. */
@Serializable
data class SetEntry(val path: String, val sha256: String)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("op")
sealed interface Request

@Serializable @SerialName("hello") data object Hello : Request

// ---- work trees

@Serializable @SerialName("work.create") data class WorkCreate(val work: String) : Request
@Serializable @SerialName("work.remove") data class WorkRemove(val work: String) : Request
/** Gives the work [from], in which nothing may be running, the unused name [to]. */
@Serializable @SerialName("work.rename") data class WorkRename(val from: String, val to: String) : Request
@Serializable @SerialName("work.list") data object WorkList : Request

/**
 * Copies the refs (branches, remote-tracking branches, tags) of the repository at [fromDir] in work [from] into the one at
 * [toDir] in work [to], which is created when missing. With [branch], only that branch is copied, as the same branch.
 */
@Serializable @SerialName("work.transfer")
data class WorkTransfer(val from: String, val fromDir: String = "", val to: String, val toDir: String = "", val branch: String? = null) : Request

/** Unpacks the files of [commit] of the repository at [fromDir] in [from] into the new work [to] (no repository). */
@Serializable @SerialName("work.export")
data class WorkExport(val from: String, val fromDir: String = "", val commit: String, val to: String) : Request

/**
 * `git <args>` in [dir] of [work]; stdin, stdout and stderr (into stdout when [merge]) are streamed. The tree is an
 * agent's to change, so the command has no network and an environment with a credential in it is refused.
 */
@Serializable @SerialName("git")
data class GitRun(
    val work: String, val dir: String = "", val args: List<String>, val env: Map<String, String> = emptyMap(),
    val timeoutMs: Long = 600_000, val merge: Boolean = true,
) : Request

// ---- the server's own repositories (docs/ARCHITECTURE.md §9 "Repositories of the server"): bare, in a slot of their own,
// never mounted for an agent, a sandbox or a file operation. Only here git has a network and may have a credential.

/** Where one git command may connect: this repository alone, with [token] or anonymously. */
@Serializable data class Remote(val url: String, val token: String? = null)

/** One ref the server's repository gives to a tree: [src] there becomes [dst]. */
@Serializable data class RefMap(val src: String, val dst: String)

/** `git <args>` in the server's repository [work], which is created when missing. Without [remote] there is no network. */
@Serializable @SerialName("broker.git")
data class BrokerGit(val work: String, val args: List<String>, val remote: Remote? = null, val timeoutMs: Long = 600_000) : Request

/**
 * Brings [refs] of the server's repository [work] into the repository at [toDir] of the tree [to], as a bundle: created
 * when missing, or with [gitDir] a git directory without files (of a submodule). Tags are only added. [prune]: removes the
 * tree's other `refs/remotes/origin/` branches.
 */
@Serializable @SerialName("broker.give")
data class BrokerGive(val work: String, val to: String, val toDir: String = "", val refs: List<RefMap>, val prune: Boolean = false, val gitDir: Boolean = false) : Request

/**
 * Brings [commit], which must be HEAD of the repository at [fromDir] of the tree [from], into the server's repository [work]
 * as `refs/agern/in/<commit>`. The bundle must hold exactly that ref, stay below the size limit (`too_large`) and pass
 * git's checks; anything else is refused (`unexpected`, `failed`) and leaves no ref behind.
 */
@Serializable @SerialName("broker.take")
data class BrokerTake(val from: String, val fromDir: String = "", val commit: String, val work: String) : Request

// ---- files of a work tree: every operation runs inside a container that sees only that tree

@Serializable @SerialName("file.stat") data class FileStatOp(val work: String, val path: String, val follow: Boolean = false, val area: String = "tree") : Request
@Serializable @SerialName("file.read") data class FileRead(val work: String, val path: String, val maxBytes: Long, val area: String = "tree") : Request
@Serializable @SerialName("file.write") data class FileWrite(val work: String, val path: String) : Request
@Serializable @SerialName("file.append") data class FileAppend(val work: String, val path: String) : Request
@Serializable @SerialName("file.mkdir") data class FileMkdir(val work: String, val path: String, val area: String = "tree") : Request
@Serializable @SerialName("file.delete") data class FileDelete(val work: String, val path: String, val area: String = "tree") : Request
@Serializable @SerialName("file.list") data class FileList(val work: String, val path: String = "", val area: String = "tree") : Request

// ---- files for an agent, written by the server and read-only in the container

/** Content on stdin. [area]: `attachments` or `images`; seen at `/agern/drops/<area>/<session>/<name>`. */
@Serializable @SerialName("drop.put") data class DropPut(val session: String, val area: String, val name: String) : Request
@Serializable @SerialName("drop.remove") data class DropRemove(val session: String, val area: String) : Request

/** Which of these blobs of [repo] are missing. */
@Serializable @SerialName("blob.missing") data class BlobMissing(val repo: String, val sha256: List<String>) : Request
@Serializable @SerialName("blob.put") data class BlobPut(val repo: String, val sha256: String) : Request
/** Replaces the file set [set] of [repo] (`current` or a run id); seen at `/agern/files/<repo>/<set>`. */
@Serializable @SerialName("set.create") data class SetCreate(val repo: String, val set: String, val entries: List<SetEntry>) : Request
@Serializable @SerialName("set.remove") data class SetRemove(val repo: String, val set: String) : Request

// ---- agents

@Serializable @SerialName("agent.start")
data class AgentStart(
    val session: String,
    /** `chat`, `advisor` or a pipeline role; a home is never given to another role. */
    val role: String,
    val work: String,
    val dir: String = "",
    /** The conversation the home belongs to: this session, or the first session of the conversation being resumed. */
    val home: String,
    /** `claude` or `codex`: the runner knows the program. */
    val tool: String,
    val args: List<String>,
    val env: Map<String, String> = emptyMap(),
    /** Files in the home, written before the start: relative path to text. */
    val homeFiles: Map<String, String> = emptyMap(),
    /** The conversation is resumed: its home must exist, else `no_home`. */
    val resume: Boolean = false,
    /** For a review copy: the run it is a copy of. The agent sees the copy under that run's path, with its review output. */
    val reviewOf: String? = null,
    /** `<repo>/<set>`: a file set to mount read-only. */
    val files: String? = null,
    val merge: Boolean = false,
    val timeoutMs: Long? = null,
) : Request

@Serializable @SerialName("agent.stop") data class AgentStop(val session: String) : Request
@Serializable @SerialName("agent.list") data object AgentList : Request
@Serializable @SerialName("home.remove") data class HomeRemove(val work: String, val home: String) : Request
/** One file of a home (e.g. a refreshed login); stdout, exit code 44 when missing. */
@Serializable @SerialName("home.read") data class HomeRead(val work: String, val home: String, val path: String, val maxBytes: Long) : Request
@Serializable @SerialName("home.list") data class HomeList(val work: String, val home: String, val path: String) : Request

// ---- build sandboxes

@Serializable @SerialName("sandbox.network") data class SbNetwork(val name: String, val labels: Map<String, String>) : Request
@Serializable @SerialName("sandbox.start")
data class SbStart(
    val name: String, val image: String, val labels: Map<String, String>, val network: String, val alias: String? = null,
    val env: Map<String, String> = emptyMap(),
    /** The work whose ids the container gets, or `run:<id>` for the work of that run. */
    val work: String,
    val mounts: List<MountRef> = emptyList(), val workdir: String? = null,
    val cpus: Double, val memoryBytes: Long, val pids: Int, val entrypoint: String? = null, val command: List<String> = emptyList(),
    /** The uid in the container that owns the work tree outside; 0 unless the definition names a user. */
    val ownerUid: Int = 0, val user: String? = null, val pull: String,
) : Request
@Serializable @SerialName("sandbox.exec")
data class SbExec(
    val name: String, val command: List<String>, val workdir: String, val timeoutMs: Long,
    val uid: Int? = null, val gid: Int? = null, val env: Map<String, String> = emptyMap(),
) : Request
@Serializable @SerialName("sandbox.restart") data class SbRestart(val name: String) : Request
@Serializable @SerialName("sandbox.remove") data class SbRemove(val names: List<String>) : Request
@Serializable @SerialName("sandbox.network.remove") data class SbNetworkRemove(val name: String) : Request
@Serializable @SerialName("sandbox.list") data object SbList : Request
@Serializable @SerialName("sandbox.networks") data object SbNetworks : Request
@Serializable @SerialName("sandbox.logs") data class SbLogs(val name: String, val lines: Int) : Request
@Serializable @SerialName("image.ports") data class ImagePorts(val image: String) : Request
@Serializable @SerialName("image.info") data class ImageInfo(val image: String) : Request
@Serializable @SerialName("image.pull") data class ImagePull(val image: String) : Request
@Serializable @SerialName("image.commit") data class ImageCommit(val container: String, val image: String, val labels: Map<String, String>) : Request
@Serializable @SerialName("image.prepared") data object ImagePrepared : Request
@Serializable @SerialName("image.remove") data class ImageRemove(val id: String) : Request

/** Every rule for a name in a request. A failed check is a [ProtocolException]; nothing is repaired. */
object Names {
    private const val SEG = "[A-Za-z0-9._-]{1,100}"
    private const val UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val WORK = Regex("^($SEG)/($SEG)/(main|(runs|reviews|exports)/$UUID_RE)$")
    private val SCRATCH = Regex("^~scratch/$UUID_RE$")
    /** A repository of the server's: one per user and repository, or a throw-away one. */
    private val BROKER = Regex("^($SEG/$SEG/git|~git/$UUID_RE)$")
    private val REF = Regex("^refs/[A-Za-z0-9][^\\u0000-\\u0020\\u007f~^:?*\\[\\\\]{0,250}$")
    private val URL = Regex("^https?://[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?(/[A-Za-z0-9._~+%-]{1,200}){1,20}/?$")
    private val ID = Regex("^$UUID_RE$")
    private val ROLE = Regex("^[a-z][a-z0-9-]{0,40}$")
    private val FILE = Regex("^[A-Za-z0-9._ ()@+,=-]{1,200}$")
    private val SHA = Regex("^[0-9a-f]{64}$")
    private val COMMIT = Regex("^([0-9a-f]{40}|[0-9a-f]{64})$")
    private val ENV_KEY = Regex("^[A-Za-z_][A-Za-z0-9_]{0,200}$")
    /** Only names the server gives sandboxes: never an agent's or a tool container. */
    private val SANDBOX = Regex("^agern-(run|review|prepare|selftest)-[A-Za-z0-9._-]{1,180}$")
    private val IMAGE = Regex("^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,300}$")
    private val LABEL_KEY = Regex("^agern\\.[a-z0-9._-]{1,60}$")
    private val LABEL_VALUE = Regex("^[A-Za-z0-9._:/@-]{0,300}$")
    private val ALIAS = Regex("^[a-z][a-z0-9-]{0,62}$")
    private val TARGET = Regex("^(/[A-Za-z0-9._@+-]{1,100}){1,12}$")
    private val USER = Regex("^[0-9]{1,6}:[0-9]{1,6}$")

    private fun check(ok: Boolean, what: String) { if (!ok) throw ProtocolException("invalid $what") }
    private fun dots(s: String) = s.split('/').any { it == "." || it == ".." || it.isEmpty() }

    fun work(s: String): String { check((WORK.matches(s) || SCRATCH.matches(s)) && !dots(s), "work name"); return s }
    fun broker(s: String): String { check(BROKER.matches(s) && !dots(s), "repository name"); return s }
    /** A tree or one of the server's repositories: only for what treats both alike (their creation and removal). */
    fun place(s: String): String = if (BROKER.matches(s)) broker(s) else work(s)
    fun ref(s: String): String { check(REF.matches(s) && ".." !in s && "//" !in s && "@{" !in s && !s.endsWith("/") && !s.endsWith(".") && !s.endsWith(".lock"), "ref"); return s }
    /** The address of a repository: no user, password or query in it. */
    fun url(s: String): String { check(URL.matches(s) && !dots(s.substringAfter("://").trimEnd('/')), "repository address"); return s }
    fun segment(s: String, what: String = "name"): String { check(Regex(SEG).matches(s) && !dots(s), what); return s }
    fun id(s: String): String { check(ID.matches(s), "id"); return s }
    fun role(s: String): String { check(ROLE.matches(s), "role"); return s }
    fun fileName(s: String): String { check(FILE.matches(s) && !dots(s), "file name"); return s }
    fun sha256(s: String): String { check(SHA.matches(s), "SHA-256"); return s }
    fun commit(s: String): String { check(COMMIT.matches(s), "commit id"); return s }
    fun sandbox(s: String): String { check(SANDBOX.matches(s), "container name"); return s }
    fun image(s: String): String { check(IMAGE.matches(s), "image"); return s }
    fun alias(s: String): String { check(ALIAS.matches(s), "alias"); return s }
    fun user(s: String): String { check(USER.matches(s), "user"); return s }
    fun set(s: String): String { check(s == "current" || ID.matches(s), "file set"); return s }

    /** An absolute path inside a container. */
    fun target(s: String): String { check(TARGET.matches(s) && !dots(s.removePrefix("/")), "container path"); return s }

    /** A path below a work tree; empty = the tree itself. */
    fun relative(s: String, allowEmpty: Boolean = true): String {
        if (s.isEmpty()) { check(allowEmpty, "path"); return s }
        check(s.length <= 4096 && s.none { it.isISOControl() } && !s.startsWith("/") && !dots(s), "path")
        return s
    }

    fun branch(s: String): String {
        check(Regex("^[A-Za-z0-9][A-Za-z0-9._/@+#-]{0,240}$").matches(s) && ".." !in s && "//" !in s && !s.endsWith("/") && !s.endsWith(".lock"), "branch")
        return s
    }

    fun args(a: List<String>): List<String> {
        check(a.size <= 2000 && a.sumOf { it.length.toLong() } <= 2L shl 20 && a.none { '\u0000' in it }, "arguments")
        return a
    }

    /** Environment of a container: single-line values only, since they travel in an env file. */
    fun env(e: Map<String, String>): Map<String, String> {
        check(e.size <= 300, "environment")
        for ((k, v) in e) check(ENV_KEY.matches(k) && v.length <= 128 * 1024 && v.none { it == '\n' || it == '\r' || it == '\u0000' }, "environment variable")
        return e
    }

    fun labels(l: Map<String, String>): Map<String, String> {
        check(l.size <= 20, "labels")
        for ((k, v) in l) check(LABEL_KEY.matches(k) && LABEL_VALUE.matches(v), "label")
        return l
    }
}
