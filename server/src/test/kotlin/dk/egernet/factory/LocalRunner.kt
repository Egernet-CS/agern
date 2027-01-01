package dk.egernet.factory

import dk.egernet.factory.runner.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The real [Runner] with its scripts and streams, where "containers" are processes on this host
 * (src/test/resources/runner/podman). What a container may reach is tested on a real host (packaging/deb/isolation-test.sh).
 */
class LocalRunner(pushMaxBytes: Long = 64L shl 20) : AutoCloseable {
    private val dir: Path = Files.createTempDirectory("agern-local-runner").toRealPath()
    val root: Path = dir.resolve("root")
    private val podman = dir.resolve("podman")

    init {
        LocalRunner::class.java.getResourceAsStream("/runner/podman")!!.use { Files.copy(it, podman) }
        Files.setPosixFilePermissions(podman, PosixFilePermissions.fromString("rwx------"))
        // The scripts use GNU options that macOS lacks.
        val bin = Files.createDirectories(dir.resolve("bin"))
        if (System.getProperty("os.name").startsWith("Mac")) for ((n, body) in MAC) {
            Files.writeString(bin.resolve(n), body); Files.setPosixFilePermissions(bin.resolve(n), PosixFilePermissions.fromString("rwx------"))
        }
        Files.createDirectories(root.resolve("images/agent-test"))
        Files.createSymbolicLink(root.resolve("images/agent"), root.resolve("images/agent-test"))
        Files.createDirectories(dir.resolve("run/env")); Files.createDirectories(dir.resolve("home"))
    }

    private val runner = Runner(RunnerConfig(root = root, runtimeDir = dir.resolve("run"), podman = "$podman", cgroupParent = "/x", minFreeBytes = 0, checkFirewall = false, slots = 200, pushMaxBytes = pushMaxBytes))

    val client = RunnerClient {
        val toRunner = PipedInputStream(1 shl 20); val fromClient = PipedOutputStream(toRunner)
        val toClient = PipedInputStream(1 shl 20); val fromRunner = PipedOutputStream(toClient)
        // The pipes notice when the thread that wrote last has ended, so the runner's side closes them itself.
        thread(isDaemon = true) { try { runner.serve(toRunner, fromRunner) } finally { runCatching { fromRunner.close() } } }
        RunnerConnection(toClient, fromClient) { runCatching { fromClient.close() }; runCatching { toClient.close() } }
    }
    val trees = RunnerWorkTrees(client)

    class Container(val mounts: List<String>, val env: Map<String, String>, val network: Boolean, val command: List<String>)

    /** Every container so far. */
    fun containers(): List<Container> = Files.readAllLines(dir.resolve("log")).map { l ->
        val o: JsonObject = AppJson.parseToJsonElement(l).jsonObject
        Container(o["mounts"]!!.jsonArray.map { it.jsonPrimitive.content }, o["env"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }, o["network"]!!.jsonPrimitive.boolean, o["command"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** The directory on this host of [work] (a tree or a repository of the server's). */
    fun hostDir(p: Path): Path {
        val (work, rest) = WorkPaths.split(p)
        val slot = Files.list(root.resolve("state")).use { s -> s.toList() }.single { it.fileName.toString().endsWith(".work") && Files.readString(it) == work }.fileName.toString().removeSuffix(".work")
        return root.resolve("works/$slot/tree").resolve(rest)
    }

    /** What an agent in [p] can do: any command, as the owner of the tree. */
    fun sh(p: Path, script: String): String {
        val b = ProcessBuilder("sh", "-c", script).directory(hostDir(p).toFile()).redirectErrorStream(true)
        b.environment().keys.removeIf { it.startsWith("GIT_") }
        b.environment() += mapOf("GIT_AUTHOR_NAME" to "a", "GIT_AUTHOR_EMAIL" to "a@example.com", "GIT_COMMITTER_NAME" to "a", "GIT_COMMITTER_EMAIL" to "a@example.com", "GIT_CONFIG_GLOBAL" to "/dev/null")
        val proc = b.start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor(60, TimeUnit.SECONDS) && proc.exitValue() == 0) { "$script: $out" }
        return out.trim()
    }

    override fun close() { dir.toFile().deleteRecursively() }

    private companion object {
        val MAC = mapOf(
            "stat" to "#!/usr/bin/env python3\nimport os,sys,stat\nf,p=sys.argv[2],sys.argv[4]\ns=os.lstat(p)\nm=s.st_mode\n" +
                "print({'%F':'directory' if stat.S_ISDIR(m) else 'regular file' if stat.S_ISREG(m) else 'symbolic link','%s':s.st_size,'%a':oct(m&0o777)[2:]}[f])\n",
            "realpath" to "#!/usr/bin/env python3\nimport os,sys\np=os.path.realpath(sys.argv[-1])\nsys.exit(1) if not os.path.exists(p) else print(p)\n",
            "find" to "#!/usr/bin/env python3\nimport os,sys\nif '-printf' in sys.argv and '-maxdepth' in sys.argv:\n  sys.stdout.write(''.join(n+'\\0' for n in os.listdir(sys.argv[1])))\nelse: os.execv('/usr/bin/find',sys.argv)\n",
            "mv" to "#!/usr/bin/env python3\nimport os,sys\nos.replace(sys.argv[-2],sys.argv[-1])\n",
            "head" to "#!/usr/bin/env python3\nimport sys\nn=int(sys.argv[2]); f=open(sys.argv[-1],'rb') if '--' in sys.argv else sys.stdin.buffer\nwhile n>0:\n  b=f.read1(min(n,65536)) if hasattr(f,'read1') else f.read(min(n,65536))\n  if not b: break\n  sys.stdout.buffer.write(b); n-=len(b)\n",
            "rm" to "#!/bin/sh\n[ \"\$2\" != --one-file-system ] || { shift 3; exec /bin/rm -rf -- \"\$@\"; }\nexec /bin/rm \"\$@\"\n",
        )
    }
}
