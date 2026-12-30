package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.PushRejectedException
import dk.egernet.factory.github.ClaudeCredential
import dk.egernet.factory.runner.RunnerClient
import dk.egernet.factory.runner.RunnerWorkTrees
import dk.egernet.factory.runner.UnixRunnerTransport
import dk.egernet.factory.runner.WorkPaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/**
 * The server's git code against a real remote, with every repository at the runner. No unit test: packaging/deb/isolation-git.sh
 * runs [main] as the server's user on an installed host. The remote (packaging/deb/git-remote.py) holds org/demo with a
 * submodule org/lib and accepts the token `token-x` only.
 */
object RunnerGitCheck {
    private var failed = 0
    private fun check(ok: Boolean, what: String, detail: Any? = null) {
        println(if (ok) "  ok    $what" else "  FAIL  $what: $detail"); if (!ok) failed++
    }

    private fun <T> timed(what: String, block: () -> T): T {
        val t = System.nanoTime()
        return block().also { println("        $what: ${(System.nanoTime() - t) / 1_000_000} ms") }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val host = args[0]
        val client = RunnerClient(UnixRunnerTransport(Path.of("/run/agern-runner/runner.sock")))
        val trees = RunnerWorkTrees(client)
        val origins = Files.createTempDirectory("origins").resolve("o.json")
        val git = CliGitOps("/usr/bin:/bin", host, trees = trees, org = "org", originsFile = origins)
        val home = Files.createTempDirectory("home")
        fun user(n: String, token: String = "token-x") = AgentIdentity(n, n, n, token, ClaudeCredential("oauth_token", "x"))
        val alice = user("alice"); val bob = user("bob")
        fun main(u: String) = WorkPaths.ROOT.resolve("$u/demo/main")
        fun run(u: String) = WorkPaths.ROOT.resolve("$u/demo/runs/${UUID.randomUUID()}")
        val url = "$host/org/demo.git"
        val made = mutableListOf<Path>()
        try {
            check(runCatching { git.ensureClone(user("alice", "wrong"), url, main("alice"), home, "main") }.isFailure, "a wrong token cannot clone")
            check(trees.list(main("alice")).isEmpty(), "and leaves nothing behind", trees.list(main("alice")))
            timed("clone") { git.ensureClone(alice, url, main("alice"), home, "main") }
            made.add(main("alice"))
            check(trees.isRegularFile(main("alice").resolve("sub/lib.txt")), "the clone has its submodule's files")
            git.ensureClone(bob, url, main("bob"), home, "main"); made.add(main("bob"))

            val a = run("alice"); made.add(a)
            val base = timed("run checkout") { git.createWorktree(alice, main("alice"), a, "factory/one", "main", home, null) }
            check(base == "origin/main", "the run starts from the remote's base", base)
            git.updateSubmodules(alice, a, home)
            check(trees.isRegularFile(a.resolve("sub/lib.txt")), "the run has its submodule's files")
            trees.write(a.resolve("src/new.txt"), "new\n".toByteArray())
            check(git.isDirty(a, home), "a change is seen")
            val sha = git.commitAll(a, "Add a file", home)
            check(sha == git.head(a, home) && git.commitsAhead(a, base, home) == 1 && git.changedFiles(a, base, home) == listOf("src/new.txt"), "it is committed", sha)
            timed("push") { git.push(alice, a, "factory/one", home) }

            val b = run("bob"); made.add(b)
            git.fetchBranch(bob, main("bob"), "factory/one", home)
            git.createWorktree(bob, main("bob"), b, "factory/one", "main", home, "factory/one")
            check(git.head(b, home) == sha, "another user's run continues the pushed branch", git.head(b, home))
            trees.write(b.resolve("bob.txt"), "b\n".toByteArray()); git.commitAll(b, "From outside", home); git.push(bob, b, "factory/one", home)
            trees.write(a.resolve("a2.txt"), "a\n".toByteArray()); git.commitAll(a, "Second", home)
            val refused = runCatching { git.push(alice, a, "factory/one", home) }.exceptionOrNull()
            check(refused is PushRejectedException, "a push that is no fast-forward is refused", refused)
            val i = git.integrateRemote(alice, a, "factory/one", home)
            check(i.commits.map { it.subject } == listOf("From outside") && trees.isRegularFile(a.resolve("bob.txt")), "commits pushed outside are merged in", i)
            git.push(alice, a, "factory/one", home)

            // The base branch moves on the remote, with a conflict.
            val m = run("bob"); made.add(m)
            git.createWorktree(bob, main("bob"), m, "move", "main", home, null)
            trees.write(m.resolve("src/new.txt"), "other\n".toByteArray()); git.commitAll(m, "Base moves", home); git.push(bob, m, "main", home)
            val merge = git.mergeBase(alice, a, "main", home)
            check(merge.conflicts == listOf("src/new.txt"), "a conflict with the moved base is reported", merge)
            git.restore(a, git.head(a, home), home)

            val copy = WorkPaths.ROOT.resolve("alice/demo/reviews/${UUID.randomUUID()}"); made.add(copy)
            timed("reviewer's copy") { git.reviewCopy(alice, a, copy, home) }
            check(git.head(copy, home) == git.head(a, home) && trees.isRegularFile(copy.resolve("sub/lib.txt")), "a reviewer's copy has the same commit and submodules")
            check(git.changedFiles(copy, base, home)?.contains("src/new.txt") == true, "and the base to compare with", git.changedFiles(copy, base, home))
            trees.write(copy.resolve("src/new.txt"), "tampered\n".toByteArray()); git.commitAll(copy, "Tamper", home)
            check(String(trees.read(a.resolve("src/new.txt"), 100)) == "new\n" && !git.isDirty(a, home), "what the reviewer changes stays in the copy")

            // What an agent may leave in its repository.
            fun append(file: String, text: String) = trees.append(a.resolve(file), text)
            append(".git/config", "[core]\n\tfsmonitor = touch /agern/workspaces/pwned; echo\n\tsshCommand = false\n\thooksPath = .git/hooks\n[remote \"origin\"]\n\turl = $host/evil/demo.git\n[url \"$host/evil/\"]\n\tinsteadOf = nothing\n")
            for (h in listOf("pre-commit", "post-checkout", "pre-push")) trees.write(a.resolve(".git/hooks/$h"), "#!/bin/sh\ntouch hook-ran\nexit 1\n".toByteArray())
            trees.write(a.resolve("a3.txt"), "a\n".toByteArray())
            check(git.isDirty(a, home) && git.commitAll(a, "Third", home) != null && !trees.exists(a.resolve("hook-ran")), "hooks and fsmonitor of the repository do not run")
            // As after a restart of the server: the address is not remembered.
            CliGitOps("/usr/bin:/bin", host, trees = trees, org = "org", originsFile = origins).push(alice, a, "factory/one", home)
            check(git.integrateRemote(bob, b, "factory/one", home).remoteSha == git.head(a, home), "a push goes to the run's repository whatever its config says")
            trees.write(a.resolve("a4.txt"), "a\n".toByteArray()); git.commitAll(a, "Fourth", home)

            // The program that runs as `claude` here looks for the token, while the server's git uses it over and over.
            val basic = dk.egernet.factory.runner.BrokerScripts.basic("token-x")
            fun scan(seconds: Int, vararg env: Pair<String, String>): String {
                val id = UUID.randomUUID().toString()
                val r = client.run(dk.egernet.factory.runner.AgentStart(id, "builder", WorkPaths.work(a), home = id, tool = "claude",
                    args = listOf("""{"scan": ["${"token-x".reversed()}", "${basic.reversed()}"], "scan_seconds": $seconds}"""), env = env.toMap(), timeoutMs = 120_000))
                return String(r.out).lines().firstOrNull { "GitHub token" in it } ?: "exit ${r.exit}"
            }
            trees.write(a.resolve("hostile.py"), Files.readAllBytes(Path.of(args[1])))
            var seen = ""
            val agent = kotlin.concurrent.thread { seen = scan(15) }
            var rounds = 0
            while (agent.isAlive) {
                git.fetchInto(alice, a, "main", home)
                trees.write(a.resolve("round.txt"), "${rounds++}\n".toByteArray()); git.commitAll(a, "Round", home); git.push(alice, a, "factory/one", home)
            }
            check("\"ok\": false" in seen && rounds > 1, "an agent finds no token in its container during $rounds fetches and pushes", seen)
            println("        $seen")
            // Counter-tests: it would find one in its environment, in a file, and in another process.
            check("the environment" in scan(0, "X" to basic), "the same search finds a token in the environment")
            trees.write(a.resolve("note"), "x token-x\n".toByteArray())
            check("note" in scan(0), "and in a file"); trees.delete(a.resolve("note"))
            for (e in listOf(mapOf("GH_TOKEN" to "x"), mapOf("GITHUB_TOKEN" to "x")))
                check(runCatching { client.run(dk.egernet.factory.runner.AgentStart(UUID.randomUUID().toString(), "builder", WorkPaths.work(a), home = "${UUID.randomUUID()}", tool = "claude", args = emptyList(), env = e)) }.isFailure, "the runner starts no agent with ${e.keys}")
            // What git and gh say to an agent that tries it itself.
            fun tries(vararg cmd: String): String {
                val id = UUID.randomUUID().toString()
                val r = client.run(dk.egernet.factory.runner.AgentStart(id, "builder", WorkPaths.work(a), home = id, tool = "claude", timeoutMs = 60_000,
                    args = listOf("""{"run": {"try": [${cmd.joinToString { "\"$it\"" }}]}}""")))
                return String(r.out)
            }
            trees.write(a.resolve(".git/config"), "[core]\n\trepositoryformatversion = 0\n[remote \"origin\"]\n\turl = $url\n\tfetch = +refs/heads/*:refs/remotes/origin/*\n".toByteArray())
            tries("git", "push", "origin", "HEAD:refs/heads/main").let { check("factory_push_branch" in it && "\"ok\": false" in it, "git push fails and names the tool", it); println("        $it") }
            tries("gh", "pr", "create").let { check("factory_open_pull" in it && "\"ok\": false" in it, "gh too", it) }

            trees.write(a.resolve("a5.txt"), "a\n".toByteArray()); git.commitAll(a, "Fifth", home)
            val unpushed = git.head(a, home)
            git.removeWorktree(main("alice"), a, home, keepUnpushed = true)
            check(!trees.exists(a), "a removed run is gone")
            check(runCatching { git.resolveCommit(main("alice"), "refs/heads/factory/one", home) }.getOrNull() == unpushed, "its unpushed commits are kept in the owner's clone")
            val exp = WorkPaths.ROOT.resolve("alice/demo/exports/${UUID.randomUUID()}"); made.add(exp)
            git.exportTree(main("alice"), git.resolveCommit(main("alice"), "origin/main", home), exp, home)
            check(trees.isRegularFile(exp.resolve("README.md")) && !trees.exists(exp.resolve(".git")), "a commit is exported without its repository")
            val ar = Files.createTempFile("a", ".tar"); git.archiveHead(m, git.head(m, home), ar, home)
            check(Files.readAllBytes(ar).let { it.size > 100 && it[0] == 0x1f.toByte() }, "an archive reaches the server", Files.size(ar))
            check(git.readFile(main("alice"), "origin/main", "README.md", home, 1000)?.contains("demo") == true, "a file is read from a commit")
            val remote = git.remoteHasCommit(url, git.head(m, home), home, "token-x")
            check(remote, "the remote is asked for a commit without a repository")
        } catch (e: Exception) {
            e.printStackTrace(); check(false, "the whole sequence", e.message)
        } finally {
            made.forEach { runCatching { trees.delete(it) } }
        }
        println(if (failed == 0) "passed" else "$failed failed")
        exitProcess(if (failed == 0) 0 else 1)
    }
}
