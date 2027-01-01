package dk.egernet.factory.runner

import dk.egernet.factory.sandbox.PodmanRuntime
import java.nio.file.Path

/** A range of ids: [size] ids from [container] on are the runner's ids from [host] on (0 = the runner itself, 1.. = its subordinate ids). */
data class IdRange(val container: Int, val host: Int, val size: Int) {
    override fun toString() = "$container:$host:$size"
}

/** A mount the runner decided on: [source] is one of its own directories. */
data class Bind(val source: Path, val target: String, val readOnly: Boolean = false, val exec: Boolean = true)

/** The command lines of agent and tool containers. Pure functions, so every option can be checked without Podman. */
object PodmanArgs {
    const val SLOT_SIZE = 65536
    /** The user agents run as in the agent image. */
    const val AGENT_UID = 1000
    const val LABEL_SESSION = "agern.session"
    const val LABEL_WORK = "agern.work"
    const val LABEL_TOOL = "agern.tool"

    /** The id, in the runner's user namespace, that owns the files of [slot]. */
    fun owner(slot: Int): Int = 1 + slot * SLOT_SIZE + AGENT_UID

    /**
     * The id map of a container of [slot] in which [ownerUid] is the slot's owner: the slot's own 65536 ids, with
     * [ownerUid] and [AGENT_UID] swapped. No range contains id 0 of the runner, i.e. the runner's own user.
     */
    fun idMap(slot: Int, ownerUid: Int = AGENT_UID): List<IdRange> {
        require(slot >= 0 && ownerUid in 0 until SLOT_SIZE)
        val base = 1 + slot * SLOT_SIZE
        if (ownerUid == AGENT_UID) return listOf(IdRange(0, base, SLOT_SIZE))
        val a = minOf(ownerUid, AGENT_UID)
        val b = maxOf(ownerUid, AGENT_UID)
        return listOf(
            IdRange(0, base, a), IdRange(a, base + b, 1), IdRange(a + 1, base + a + 1, b - a - 1),
            IdRange(b, base + a, 1), IdRange(b + 1, base + b + 1, SLOT_SIZE - b - 1),
        ).filter { it.size > 0 }
    }

    fun idMapArgs(map: List<IdRange>): List<String> = map.flatMap { listOf("--uidmap", "$it") } + map.flatMap { listOf("--gidmap", "$it") }

    /** The container's own network namespace: the internet through slirp4netns, nothing on the host's loopback. */
    const val NETWORK = "slirp4netns:allow_host_loopback=false,enable_ipv6=false"

    fun seccomp(cfg: RunnerConfig): Path = cfg.runtimeDir.resolve("seccomp.json")

    private fun bind(b: Bind): List<String> {
        val opts = listOfNotNull(if (b.readOnly) "ro" else "rw", "nosuid", "nodev", if (b.exec) null else "noexec").joinToString(",")
        require(':' !in b.source.toString() && ':' !in b.target)
        return listOf("--volume", "${b.source}:${b.target}:$opts")
    }

    /**
     * `podman run` of a container on the shared, read-only agent root file system: attached, removed when it ends, no
     * capabilities, no new privileges, all limits. [command] runs as the agent user.
     */
    fun run(
        cfg: RunnerConfig, name: String, slot: Int, rootfs: Path, labels: Map<String, String>, binds: List<Bind>, workdir: String,
        envFile: Path?, network: Boolean, memoryBytes: Long, cpus: Double, pids: Int, command: List<String>,
    ): List<String> {
        val cgroup = requireNotNull(cfg.cgroupParent) { "no cgroup parent: limits would not apply" }
        val a = mutableListOf(cfg.podman, "run", "--rm", "--interactive", "--name", name, "--hostname", "agern")
        for ((k, v) in labels) a += listOf("--label", "$k=$v")
        a += idMapArgs(idMap(slot))
        a += listOf(
            "--user", "$AGENT_UID:$AGENT_UID",
            "--read-only", "--cap-drop", "all", "--security-opt", "no-new-privileges", "--security-opt", "seccomp=${seccomp(cfg)}",
            "--cgroup-parent", cgroup,
            "--memory", "$memoryBytes", "--memory-swap", "$memoryBytes",
            "--cpus", PodmanRuntime.formatCpus(cpus), "--pids-limit", "$pids",
            "--ulimit", "core=0:0", "--ulimit", "nofile=65536:65536",
            "--shm-size", "256m",
            "--network", if (network) NETWORK else "none",
            "--stop-timeout", "5",
            // Mount points below it are made in this tmpfs, since the root is read-only.
            "--tmpfs", "/agern:rw,nosuid,nodev,noexec,size=1m,mode=755",
            "--tmpfs", "/tmp:rw,nosuid,nodev,size=${cfg.tmpBytes},mode=1777",
            "--log-driver", "none",
        )
        for (b in binds) a += bind(b)
        envFile?.let { a += listOf("--env-file", "$it") }
        a += listOf("--workdir", workdir, "--rootfs", "$rootfs")
        a += command
        return a
    }
}
