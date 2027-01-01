package dk.egernet.factory.runner

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

class RunnerException(val code: String, message: String) : RuntimeException(message)

/** Runs a command as root of the runner's user namespace (`podman unshare`), where the slots' ids are mapped. */
fun interface Unshare { fun run(args: List<String>): String }

/**
 * The runner's directories. `works/<slot>/{tree,out,homes/<id>,cache/<name>}` belong to the slot's ids and are only ever
 * opened inside a container; their parents belong to the runner, so no path to them can be redirected by an agent.
 * `drops/` and `files/` belong to the runner and are mounted read-only.
 */
class RunnerStore(private val cfg: RunnerConfig, private val unshare: Unshare) {
    private val log = LoggerFactory.getLogger(RunnerStore::class.java)
    private val works = cfg.root.resolve("works")
    private val state = cfg.root.resolve("state")
    private val trash = cfg.root.resolve("trash")
    private val drops = cfg.root.resolve("drops")
    private val files = cfg.root.resolve("files")
    val images: Path = cfg.root.resolve("images")
    /** Work name to slot. The one record is `state/<slot>.work`, holding the name. */
    private val slots = LinkedHashMap<String, Int>()

    init {
        for (d in listOf(cfg.root, works, state, trash, drops, files, images)) dir(d)
        // Some versions of Podman (4.9) open the way to an image for the container's user: they add x for everybody to the
        // directories above it, the root included. What is private is therefore closed one level down.
        for (d in listOf(works, state, trash, drops, files)) Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwx------"))
        Files.list(state).use { s -> s.toList() }.forEach { f ->
            val slot = f.fileName.toString().removeSuffix(".work").toIntOrNull() ?: return@forEach
            val name = runCatching { Names.place(Files.readString(f)) }.getOrNull()
            if (name == null || slot !in 0 until cfg.slots) log.warn("Ignoring {}", f) else slots[name] = slot
        }
    }

    private fun dir(p: Path): Path {
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(p)
        return p
    }

    @Synchronized fun list(): List<WorkInfo> = slots.map { (w, s) -> WorkInfo(w, s) }
    @Synchronized fun find(work: String): Int? = slots[Names.place(work)]
    private fun known(place: String): Int = find(place) ?: throw RunnerException("no_work", "There is no work tree $place")
    /** The slot of the tree [work]; never one of the server's repositories. */
    fun slot(work: String): Int = known(Names.work(work))
    /** The slot of the server's repository [repo]; never a tree an agent can write to. */
    fun brokerSlot(repo: String): Int = known(Names.broker(repo))

    /** The work of run [runId], e.g. for a service container that mounts nothing. */
    @Synchronized fun ofRun(runId: String): String? = slots.keys.firstOrNull { it.endsWith("/runs/$runId") }

    fun slotDir(slot: Int): Path = works.resolve("$slot")
    fun tree(slot: Int): Path = slotDir(slot).resolve("tree")
    fun out(slot: Int): Path = slotDir(slot).resolve("out")
    fun home(slot: Int, home: String): Path = slotDir(slot).resolve("homes").resolve(Names.id(home))

    /**
     * Creates [work] in the lowest free slot (nothing when it exists). Runs take low slots and long-lived trees high ones,
     * so that few slots ever need a copy of a sandbox image with their ids.
     */
    fun create(work: String): Int = make(Names.work(work))
    /** As [create], for a repository of the server's. */
    fun createBroker(repo: String): Int = make(Names.broker(repo))

    @Synchronized
    private fun make(work: String): Int {
        slots[work]?.let { return it }
        val used = slots.values.toSet()
        val candidates = if (work.endsWith("/main") || work.endsWith("/git")) (cfg.slots - 1 downTo 0) else (0 until cfg.slots)
        val slot = candidates.firstOrNull { it !in used } ?: throw RunnerException("no_slot", "All ${cfg.slots} work trees are in use")
        discard(slotDir(slot))
        dir(slotDir(slot)); dir(slotDir(slot).resolve("homes")); dir(slotDir(slot).resolve("cache"))
        owned(slot, tree(slot)); owned(slot, out(slot))
        record(slot, work)
        slots[work] = slot
        return slot
    }

    @Synchronized
    fun remove(work: String) {
        val slot = slots[Names.place(work)] ?: return
        // The directory goes first: a slot is free again only when nothing of the old tree is left in it.
        discard(slotDir(slot))
        Files.deleteIfExists(state.resolve("$slot.work"))
        slots -= work
    }

    /** The same slot under another name. */
    @Synchronized
    fun rename(from: String, to: String) {
        val slot = known(from)
        // A repository of the server's never becomes a tree, nor the other way round.
        if (from.endsWith("/git") != to.endsWith("/git")) throw ProtocolException("invalid name")
        if (Names.place(to) in slots) throw RunnerException("exists", "The work tree $to exists already")
        record(slot, to)
        slots -= from
        slots[to] = slot
    }

    private fun record(slot: Int, work: String) {
        val tmp = state.resolve(".$slot.tmp")
        Files.writeString(tmp, work)
        Files.move(tmp, state.resolve("$slot.work"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Creates [p] (whose parent is the runner's) as an empty directory of [slot]'s owner, mode 0700. */
    private fun owned(slot: Int, p: Path) {
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return
        val id = PodmanArgs.owner(slot)
        unshare.run(listOf("install", "-d", "-m", "0700", "-o", "$id", "-g", "$id", "--", "$p"))
    }

    /** The home of conversation [home] for [role]: the same one when it exists, and never another role's. */
    @Synchronized
    fun homeFor(slot: Int, home: String, role: String): Path {
        val p = home(slot, home)
        val mark = slotDir(slot).resolve("homes").resolve("$home.role")
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.readString(mark) != role) throw RunnerException("home_role", "This home belongs to another role")
            return p
        }
        Files.writeString(mark, Names.role(role))
        owned(slot, p)
        return p
    }

    fun removeHome(slot: Int, home: String) {
        discard(home(slot, home))
        Files.deleteIfExists(slotDir(slot).resolve("homes").resolve("$home.role"))
    }

    @Synchronized
    fun cache(slot: Int, name: String): Path = slotDir(slot).resolve("cache").resolve(Names.segment(name, "cache name")).also { owned(slot, it) }

    /**
     * Deletes [p], one of the runner's directories, whatever it contains: moved aside first (so its name is free even if
     * the deletion is interrupted), then removed in the user namespace. `rm` never follows a symbolic link.
     */
    fun discard(p: Path) {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return
        val t = trash.resolve(UUID.randomUUID().toString())
        Files.move(p, t, StandardCopyOption.ATOMIC_MOVE)
        unshare.run(listOf("rm", "-rf", "--one-file-system", "--", "$t"))
    }

    fun emptyTrash() {
        Files.list(trash).use { it.toList() }.forEach { t -> runCatching { unshare.run(listOf("rm", "-rf", "--one-file-system", "--", "$t")) } }
    }

    fun diskUsage(slot: Int): Long =
        unshare.run(listOf("du", "-sxk", "--", "${slotDir(slot)}")).trim().substringBefore('\t').toLongOrNull()?.let { it shl 10 } ?: 0

    fun freeSpace(): Long = Files.getFileStore(cfg.root).usableSpace

    // ---------------------------------------------------------------- files from the server

    fun dropDir(area: String, session: String): Path {
        if (area !in setOf("attachments", "images")) throw ProtocolException("invalid area")
        return drops.resolve(area).resolve(Names.id(session))
    }

    fun putDrop(session: String, area: String, name: String, write: (Path) -> Unit) {
        val d = dir(dropDir(area, session))
        place(d.resolve(Names.fileName(name)), write)
    }

    fun removeDrop(session: String, area: String) = discard(dropDir(area, session))

    private fun blob(repo: String, sha: String) = files.resolve(Names.segment(repo, "repository")).resolve("blobs").resolve(Names.sha256(sha))
    fun setDir(repo: String, set: String): Path = files.resolve(Names.segment(repo, "repository")).resolve("sets").resolve(Names.set(set))
    fun missing(repo: String, sha: List<String>): List<String> = sha.distinct().filter { !Files.isRegularFile(blob(repo, it), LinkOption.NOFOLLOW_LINKS) }

    fun putBlob(repo: String, sha: String, write: (Path) -> String) {
        val b = blob(repo, sha)
        dir(b.parent)
        place(b) { if (write(it) != sha) throw RunnerException("checksum", "The content does not have the SHA-256 it was announced with") }
    }

    /**
     * Makes the set hold exactly [entries], as hard links to the blobs. Changed file by file and never as a directory: it is
     * mounted into running containers, which see the change, and into ones that start at this moment.
     */
    @Synchronized
    fun createSet(repo: String, set: String, entries: List<SetEntry>) {
        val target = dir(setDir(repo, set))
        val wanted = entries.associate { Names.relative(it.path, allowEmpty = false) to blob(repo, it.sha256) }
        for ((path, blob) in wanted) {
            val p = target.resolve(path)
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(p, blob)) continue
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) discard(p)
            dir(p.parent)
            val tmp = trash.resolve(UUID.randomUUID().toString())
            Files.createLink(tmp, blob)
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        val old = Files.walk(target).use { s -> s.toList() }.asReversed()
        for (p in old) {
            if (p == target) continue
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.list(p).use { it.findAny().isEmpty }) Files.delete(p)
            } else if (target.relativize(p).toString() !in wanted) Files.delete(p)
        }
        collectBlobs(repo)
    }

    @Synchronized
    fun removeSet(repo: String, set: String) { discard(setDir(repo, set)); collectBlobs(repo) }

    /** Blobs no set links to any more, except recent ones (a set that uses them may be on its way). */
    private fun collectBlobs(repo: String) {
        val d = files.resolve(Names.segment(repo, "repository")).resolve("blobs")
        if (!Files.isDirectory(d)) return
        val old = System.currentTimeMillis() - 3_600_000
        Files.list(d).use { it.toList() }.forEach { b ->
            runCatching {
                if ((Files.getAttribute(b, "unix:nlink") as Int) == 1 && Files.getLastModifiedTime(b).toMillis() < old) Files.delete(b)
            }
        }
    }

    /** Writes a file next to [target] and moves it there, readable by every container it is mounted into. */
    private fun place(target: Path, write: (Path) -> Unit) {
        val tmp = Files.createTempFile(trash, "in-", ".tmp")
        try {
            write(tmp)
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("r--r--r--"))
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
