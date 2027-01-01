package dk.egernet.factory.runner

import dk.egernet.factory.sandbox.ContainerSpec
import dk.egernet.factory.sandbox.ExecLimits
import dk.egernet.factory.sandbox.ExecResult
import dk.egernet.factory.sandbox.ExecUser
import dk.egernet.factory.sandbox.LABEL_RUN
import dk.egernet.factory.sandbox.LabelledResource
import dk.egernet.factory.sandbox.LocalImage
import dk.egernet.factory.sandbox.SandboxRuntime
import dk.egernet.factory.sandbox.SandboxRuntimeException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

/** Files the server gives agents: attachments, generated images and project files, copied to the runner and read-only there. */
class RunnerFiles(private val client: RunnerClient, dataDir: Path) {
    private val projectFiles = dataDir.resolve("project-files").toAbsolutePath().normalize()

    fun dropPath(area: String, session: UUID, name: String): Path = Path.of(WorkPaths.DROPS, area, session.toString(), name)

    fun drop(area: String, session: UUID, name: String, data: ByteArray): Path {
        val r = client.run(DropPut(session.toString(), area, name), ByteArrayInputStream(data))
        if (r.exit.code != 0) throw IOException("The file $name could not be handed to the agent: ${r.exit.reason}")
        return dropPath(area, session, name)
    }

    fun removeDrops(area: String, session: UUID) { client.call(DropRemove(session.toString(), area)) }

    /**
     * Copies the project files view [dir] (`<repo>/current` or `<repo>/runs/<id>`, links to the store's blobs) to the runner
     * and returns its name there, `<repo>/<set>`. Only blobs the runner does not have yet are sent.
     */
    fun publish(dir: Path): String = synchronized(locks.computeIfAbsent(dir.parent) { Any() }) { copy(dir) }
    private val locks = java.util.concurrent.ConcurrentHashMap<Path, Any>()

    private fun copy(dir: Path): String {
        val rel = projectFiles.relativize(dir.toAbsolutePath().normalize()).map { it.toString() }
        require(rel.size in 2..3 && rel[0] != "..") { "Not a project files directory" }
        val repo = rel[0]
        val set = rel.last()
        val blobs = projectFiles.resolve(repo).resolve("blobs")
        // The views are hard links: the file key says which blob a name is.
        val byKey = if (!Files.isDirectory(blobs)) emptyMap() else Files.list(blobs).use { s -> s.toList() }
            .associate { Files.readAttributes(it, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey() to it }
        val entries = Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList() }.map { f ->
            val blob = byKey[Files.readAttributes(f, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()] ?: throw IOException("${dir.relativize(f)} is not in the store")
            SetEntry(dir.relativize(f).joinToString("/"), blob.fileName.toString())
        }
        for (sha in client.call(BlobMissing(repo, entries.map { it.sha256 }), ListSerializer(String.serializer())).orEmpty()) {
            val r = client.run(BlobPut(repo, sha), Files.newInputStream(blobs.resolve(sha), LinkOption.NOFOLLOW_LINKS))
            if (r.exit.code != 0) throw IOException("A project file could not be copied to the runner: ${r.exit.reason}")
        }
        client.call(SetCreate(repo, set, entries))
        return "$repo/$set"
    }

    fun removeSet(repo: String, set: String) { client.call(SetRemove(repo, set)) }

    fun isProjectFiles(p: Path): Boolean = p.toAbsolutePath().normalize().startsWith(projectFiles)
}

/** [SandboxRuntime] at the runner. The server says which image, limits and names; the runner builds the Podman command. */
class RunnerSandboxRuntime(private val client: RunnerClient, private val files: RunnerFiles) : SandboxRuntime {
    private fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: RunnerException) {
        throw SandboxRuntimeException(e.message ?: e.code)
    } catch (e: RunnerUnavailable) {
        throw SandboxRuntimeException(e.message ?: "The runner is not available")
    }

    override fun createNetwork(name: String, labels: Map<String, String>) { guard { client.call(SbNetwork(name, labels)) } }

    /** Caches belong to a run's work tree at the runner, so there is nothing to create here (docs/ARCHITECTURE.md §9). */
    override fun ensureVolume(name: String, labels: Map<String, String>) {}

    override fun startContainer(spec: ContainerSpec) {
        guard {
            var work: String? = null
            val mounts = spec.mounts.map { m ->
                val p = Path.of(m.source)
                when {
                    m.volume -> MountRef("cache", m.target, m.source)
                    files.isProjectFiles(p) -> MountRef("files", m.target, files.publish(p), true)
                    else -> {
                        val (w, rest) = WorkPaths.split(p)
                        // An export for a prepared image is a tree of its own.
                        if (work != null && work != w) throw SandboxRuntimeException("A sandbox can only mount one work tree")
                        work = w
                        when (rest) {
                            "" -> MountRef("tree", m.target, readOnly = m.readOnly)
                            RunnerWorkTrees.OUT_DIR -> MountRef("out", m.target, readOnly = m.readOnly)
                            // A path inside the tree could be a link by now; only whole trees are mounted.
                            else -> MountRef("tree", m.target, rest, m.readOnly)
                        }
                    }
                }
            }
            // Services mount nothing; they get the ids of the run they belong to.
            val owner = work ?: "run:" + (spec.labels[LABEL_RUN] ?: throw SandboxRuntimeException("The container belongs to no run"))
            client.call(SbStart(
                name = spec.name, image = spec.image, labels = spec.labels, network = spec.network, alias = spec.networkAlias, env = spec.env,
                work = owner, mounts = mounts, workdir = spec.workdir, cpus = spec.cpus, memoryBytes = spec.memoryBytes, pids = spec.pidsLimit,
                entrypoint = spec.entrypoint, command = spec.command, ownerUid = spec.keepIdUid ?: 0, user = spec.user, pull = spec.pull,
            ))
        }
    }

    override fun exec(container: String, command: List<String>, workdir: String, timeoutMs: Long, user: ExecUser?): ExecResult = guard {
        val started = System.nanoTime()
        val r = client.run(SbExec(container, command, workdir, timeoutMs, user?.uid, user?.gid, user?.env.orEmpty()), limit = ExecLimits.LOG_CHARS)
        r.exit.reason?.let { throw SandboxRuntimeException("The command's result was lost: $it") }
        ExecResult(r.exit.code, r.text(), r.truncated, r.exit.timedOut, (System.nanoTime() - started) / 1_000_000)
    }

    override fun restartContainer(name: String) { guard { client.call(SbRestart(name)) } }
    override fun removeContainers(names: List<String>) { if (names.isNotEmpty()) guard { client.call(SbRemove(names)) } }
    override fun removeNetwork(name: String) { guard { client.call(SbNetworkRemove(name)) } }
    override fun listContainers() = guard { client.call(SbList, ListSerializer(LabelledDto.serializer())).orEmpty().map { LabelledResource(it.name, it.runId) } }
    override fun listNetworks() = guard { client.call(SbNetworks, ListSerializer(LabelledDto.serializer())).orEmpty().map { LabelledResource(it.name, it.runId) } }
    override fun logs(name: String, lines: Int): String = runCatching { client.call(SbLogs(name, lines), String.serializer()) }.getOrNull().orEmpty()
    override fun exposedPorts(image: String): List<String> = runCatching { client.call(ImagePorts(image), ListSerializer(String.serializer())) }.getOrNull().orEmpty()

    private fun image(d: ImageDto) = LocalImage(d.id, java.time.Instant.parse(d.createdAt), d.sizeBytes, d.labels, d.tags)
    override fun imageInfo(image: String): LocalImage? = guard { client.call(ImageInfo(image), ImageDto.serializer())?.let(::image) }
    override fun pullImage(image: String) { guard { client.call(ImagePull(image)) } }
    override fun commitContainer(container: String, image: String, labels: Map<String, String>) { guard { client.call(ImageCommit(container, image, labels)) } }
    override fun listPreparedImages(): List<LocalImage> = guard { client.call(ImagePrepared, ListSerializer(ImageDto.serializer())).orEmpty().map(::image) }
    override fun removeImage(id: String): Boolean = guard { client.call(ImageRemove(id), kotlinx.serialization.serializer<Boolean>()) == true }
}
