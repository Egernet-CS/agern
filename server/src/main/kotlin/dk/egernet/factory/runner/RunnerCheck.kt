package dk.egernet.factory.runner

import dk.egernet.factory.SandboxConfig
import dk.egernet.factory.sandbox.ContainerSpec
import dk.egernet.factory.sandbox.ExecUser
import dk.egernet.factory.sandbox.LABEL_RUN
import dk.egernet.factory.sandbox.SandboxMount
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/**
 * `agern sandbox selftest` and the check of `agern agent-image build`: does through the runner, as the server's user, what the
 * server does. Arguments: `[--socket PATH] [--sandbox IMAGE]`. Exit 1 when something does not work.
 */
object RunnerCheck {
    private var failed = false
    private fun ok(s: String) = println("  ok    $s")
    private fun bad(s: String) { failed = true; println("  FAIL  $s") }
    private fun step(what: String, block: () -> String?) {
        try {
            val t = System.nanoTime()
            val problem = block()
            if (problem == null) ok("$what (${(System.nanoTime() - t) / 1_000_000} ms)") else bad("$what: $problem")
        } catch (e: Exception) {
            bad("$what: ${e.message}")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        fun opt(n: String) = args.indexOf(n).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
        val client = RunnerClient(UnixRunnerTransport(Path.of(opt("--socket") ?: "/run/agern-runner/runner.sock")))
        val problem = client.problem()
        if (problem != null) { bad(problem); exitProcess(1) }
        ok("the runner answers and can start agents")
        val trees = RunnerWorkTrees(client)
        val run = UUID.randomUUID()
        val tree = WorkPaths.ROOT.resolve("agern-selftest/selftest/runs/$run")
        try {
            step("a work tree is created, written and read") {
                trees.mkdirs(tree)
                trees.write(tree.resolve("hello.txt"), "hello".toByteArray())
                if (String(trees.read(tree.resolve("hello.txt"), 100)) == "hello") null else "the file came back changed"
            }
            step("the agent CLI starts in a container") {
                val id = UUID.randomUUID().toString()
                val r = client.run(AgentStart(session = id, role = "selftest", work = WorkPaths.work(tree), home = id, tool = "claude", args = listOf("--version"), merge = true, timeoutMs = 60_000))
                if (r.exit.code == 0) null else "exit ${r.exit.code} ${r.exit.reason.orEmpty()} ${r.text().takeLast(400)}"
            }
            opt("--sandbox")?.let { sandbox(client, tree, run, it) }
        } finally {
            runCatching { client.call(WorkRemove(WorkPaths.work(tree))) }
        }
        exitProcess(if (failed) 1 else 0)
    }

    private fun sandbox(client: RunnerClient, tree: Path, run: UUID, image: String) {
        val rt = RunnerSandboxRuntime(client, RunnerFiles(client, Files.createTempDirectory("agern-check")))
        val net = "agern-run-$run-net"
        val box = "agern-run-$run"
        val peer = "agern-run-$run-peer"
        val labels = mapOf(LABEL_RUN to "$run")
        fun spec(name: String, alias: String?, mounts: List<SandboxMount>, command: List<String>) = ContainerSpec(
            name = name, image = image, labels = labels, network = net, networkAlias = alias, env = emptyMap(), mounts = mounts,
            workdir = if (mounts.isEmpty()) null else "/workspace", cpus = 1.0, memoryBytes = 64L shl 20, pidsLimit = 64, entrypoint = "sh", command = listOf("-c") + command,
        )
        try {
            step("the image $image is pulled") { if (rt.imageInfo(image) == null) rt.pullImage(image); null }
            step("a sandbox and a service start on a private network") {
                rt.createNetwork(net, labels)
                rt.startContainer(spec(peer, "peer", emptyList(), listOf("mkdir -p /w; echo pong >/w/index.html; exec httpd -f -p 8080 -h /w")))
                rt.startContainer(spec(box, null, listOf(SandboxMount("$tree", "/workspace", volume = false)), listOf("exec sleep 600")))
                null
            }
            fun sh(cmd: String) = rt.exec(box, listOf("sh", "-c", cmd), "/workspace", 30_000, null as ExecUser?)
            step("the limits apply") {
                val out = sh("cat /sys/fs/cgroup/memory.max /sys/fs/cgroup/pids.max /sys/fs/cgroup/cpu.max").output.trim().replace('\n', ' ')
                if (out == "${64L shl 20} 64 100000 100000") null else "memory.max, pids.max, cpu.max are: $out"
            }
            step("the work tree is mounted and shared") {
                sh("cat hello.txt >copy.txt")
                if (String(trees(client).read(tree.resolve("copy.txt"), 100)) == "hello") null else "the file written in the sandbox is not in the work tree"
            }
            step("the service is reached by name") {
                val r = sh("for i in 1 2 3 4 5 6 7 8 9 10; do wget -q -T 3 -O - http://peer:8080/ && exit 0; sleep 1; done; exit 1")
                if (r.exitCode == 0 && "pong" in r.output) null else r.output.takeLast(300)
            }
            step("a process over the memory limit is ended") {
                val r = sh("head -c 200000000 /dev/zero | tail | wc -c")
                if ("200000000" in r.output) "it was allowed 200 MB in a sandbox of 64 MB" else null
            }
        } finally {
            runCatching { rt.removeContainers(listOf(box, peer)) }
            runCatching { rt.removeNetwork(net) }
        }
    }

    private fun trees(client: RunnerClient) = RunnerWorkTrees(client)
}
