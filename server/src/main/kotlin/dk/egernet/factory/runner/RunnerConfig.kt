package dk.egernet.factory.runner

import java.nio.file.Path

/** Settings of the runner process (`AGERN_RUNNER_*`, from the unit and /etc/agern/runner.env; it holds no secrets). */
data class RunnerConfig(
    /** Owned by the runner's user, mode 0700. */
    val root: Path = Path.of("/var/lib/agern-runner"),
    /** A private tmpfs directory for env files. */
    val runtimeDir: Path = Path.of("/run/agern-runner-podman"),
    /** The system call filter the container packages ship ([Seccomp] tightens it). */
    val seccompProfile: Path = Path.of(Seccomp.DISTRIBUTION_PROFILE),
    /** The only user that may connect. */
    val clientUser: String = "agern",
    val podman: String = "podman",
    /** Without a cgroup parent rootless Podman applies no limits, so the runner starts nothing without one. */
    val cgroupParent: String? = null,
    /** Directory with the server's MCP socket (`mcp.sock`), mounted read-only into agent containers. */
    val mcpDir: Path = Path.of("/run/agern-mcp/mcp"),
    val mcpPort: Int = 8080,
    val agentMemoryBytes: Long = 4L shl 30,
    val agentCpus: Double = 2.0,
    val agentPids: Int = 1024,
    val tmpBytes: Long = 1L shl 30,
    /** The most a work tree (tree, homes and caches together) may take before its containers are stopped. */
    val workMaxBytes: Long = 20L shl 30,
    /** The most new commits may take on their way from a work tree to the server's repository. */
    val pushMaxBytes: Long = 1L shl 30,
    /** Nothing starts, and writers are stopped, when the file system has less free space than this. */
    val minFreeBytes: Long = 2L shl 30,
    val diskCheckSeconds: Long = 15,
    /** Work trees that can exist at the same time; needs `slots * 65536` subordinate ids. */
    val slots: Int = 1024,
    /** Start nothing while this user can connect to this host or to private addresses (packaging/deb/runner-firewall). */
    val checkFirewall: Boolean = true,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): RunnerConfig {
            val d = RunnerConfig()
            fun get(k: String) = env["AGERN_RUNNER_$k"]?.trim()?.takeIf { it.isNotEmpty() }
            fun long(k: String, min: Long): Long? = get(k)?.let {
                it.toLongOrNull()?.takeIf { n -> n >= min } ?: throw IllegalArgumentException("AGERN_RUNNER_$k must be a whole number of at least $min")
            }
            return d.copy(
                root = get("ROOT")?.let(Path::of) ?: d.root,
                runtimeDir = get("RUNTIME_DIR")?.let(Path::of) ?: d.runtimeDir,
                clientUser = get("CLIENT_USER") ?: d.clientUser,
                podman = get("PODMAN") ?: d.podman,
                cgroupParent = get("CGROUP_PARENT"),
                mcpDir = get("MCP_DIR")?.let(Path::of) ?: d.mcpDir,
                mcpPort = long("MCP_PORT", 1)?.toInt() ?: d.mcpPort,
                agentMemoryBytes = long("AGENT_MEMORY_MB", 64)?.let { it shl 20 } ?: d.agentMemoryBytes,
                agentCpus = get("AGENT_CPUS")?.let { it.toDoubleOrNull()?.takeIf { c -> c > 0 } ?: throw IllegalArgumentException("AGERN_RUNNER_AGENT_CPUS must be a number above 0") } ?: d.agentCpus,
                agentPids = long("AGENT_PIDS", 32)?.toInt() ?: d.agentPids,
                tmpBytes = long("TMP_MB", 16)?.let { it shl 20 } ?: d.tmpBytes,
                workMaxBytes = long("WORK_MAX_MB", 16)?.let { it shl 20 } ?: d.workMaxBytes,
                pushMaxBytes = long("PUSH_MAX_MB", 1)?.let { it shl 20 } ?: d.pushMaxBytes,
                minFreeBytes = long("MIN_FREE_MB", 0)?.let { it shl 20 } ?: d.minFreeBytes,
                diskCheckSeconds = long("DISK_CHECK_SECONDS", 1) ?: d.diskCheckSeconds,
                slots = long("SLOTS", 1)?.toInt() ?: d.slots,
                checkFirewall = get("CHECK_FIREWALL")?.let { it != "false" } ?: true,
            )
        }
    }
}
