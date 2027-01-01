package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.GitException
import dk.egernet.factory.git.PushRejectedException
import dk.egernet.factory.github.ClaudeCredential
import dk.egernet.factory.runner.BrokerTake
import dk.egernet.factory.runner.GitRun
import dk.egernet.factory.runner.RunnerException
import dk.egernet.factory.runner.WorkPaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The server's git with a token (docs/ARCHITECTURE.md §9 "Repositories of the server"), through the runner's own code and a remote over HTTP. */
class GitBrokerTest {
    private val remote = GitRemote()
    private var runner = LocalRunner()
    private val home: Path = Files.createTempDirectory("agern-home")
    private val origins = home.resolve("origins.json")
    private fun ops() = CliGitOps(System.getenv("PATH"), remote.url, trees = runner.trees, org = "org", originsFile = origins)
    private var git = ops()
    private val alice = user("alice")

    private fun user(n: String, token: String? = "token-x") = AgentIdentity(n, n, n, token, ClaudeCredential("oauth_token", "x"))
    private fun main(repo: String = "demo", u: String = "alice") = WorkPaths.ROOT.resolve("$u/$repo/main")
    private fun run(repo: String = "demo", u: String = "alice") = WorkPaths.ROOT.resolve("$u/$repo/runs/${UUID.randomUUID()}")
    private fun broker(repo: String = "demo") = WorkPaths.broker("alice", repo)

    @AfterTest fun tearDown() {
        // Whatever a test did: a container with the token or a network saw one of the server's repositories and nothing else.
        for (c in runner.containers()) {
            val secret = c.env.any { (k, v) -> k == "GH_TOKEN" || v.contains("authorization", true) || "token-x" in v } || c.command.any { "token-x" in it }
            if (secret || c.network) assertTrue(c.mounts.size == 1 && WorkPaths.isBroker(Path.of(c.mounts[0])), "${c.mounts} ${c.command.takeLast(4)}")
        }
        runner.close(); remote.close(); home.toFile().deleteRecursively()
    }

    private fun seed(): String {
        val lib = remote.commit("org/lib", mapOf("lib.txt" to "lib\n"))
        return remote.commit("org/demo", mapOf("README.md" to "# demo\n"), submodules = mapOf("sub" to ("../lib.git" to lib)))
    }

    private fun clone(repo: String = "demo") = main(repo).also { git.ensureClone(alice, "${remote.url}/org/$repo.git", it, home, "main") }
    private fun start(branch: String = "factory/one"): Path = run().also { git.createWorktree(alice, main(), it, branch, "main", home, null) }
    private fun commit(at: Path, file: String, text: String = "x\n"): String { runner.trees.write(at.resolve(file), text.toByteArray()); return git.commitAll(at, "Add $file", home)!! }

    @Test
    fun `a run from clone to push, with outside commits, a moved base and a reviewer's copy`() {
        seed()
        assertFailsWith<GitException> { git.ensureClone(user("alice", "wrong"), "${remote.url}/org/demo.git", main(), home, "main") }
        assertFalse(runner.trees.exists(main().resolve(".git")))
        clone()
        assertEquals("lib\n", String(runner.trees.read(main().resolve("sub/lib.txt"), 100)))
        assertEquals("", runner.sh(main(), "git status --porcelain; git -C sub status --porcelain"))

        val a = start()
        assertNull(git.updateSubmodules(alice, a, home))
        assertTrue(runner.trees.isRegularFile(a.resolve("sub/lib.txt")))
        val first = commit(a, "a.txt")
        assertEquals(1, git.commitsAhead(a, "origin/main", home))
        assertEquals(listOf("a.txt"), git.newBlobsOf(a, first, "origin/main", home).map { it.path })
        git.pushCommit(alice, a, "factory/one", first, home)
        assertEquals(first, remote.tip("org/demo", "factory/one"))
        assertEquals(first, git.resolveCommit(a, "origin/factory/one", home))

        val outside = remote.commit("org/demo", mapOf("b.txt" to "b\n"), "factory/one", message = "From outside")
        val second = commit(a, "c.txt")
        assertFailsWith<PushRejectedException> { git.pushCommit(alice, a, "factory/one", second, home) }
        assertEquals(outside, remote.tip("org/demo", "factory/one"))
        val i = git.integrateRemote(alice, a, "factory/one", home)
        assertEquals(listOf("From outside"), i.commits.map { it.subject })
        git.push(alice, a, "factory/one", home)
        assertEquals(git.head(a, home), remote.tip("org/demo", "factory/one"))

        val base = remote.commit("org/demo", mapOf("a.txt" to "other\n"), message = "Base moves")
        val m = git.mergeBase(alice, a, "main", home)
        assertEquals(base to listOf("a.txt"), m.targetSha to m.conflicts)
        git.restore(a, m.headBefore, home)

        // What a builder calls origin/main in its tree is not what the reviewer compares with.
        runner.sh(a, "git update-ref refs/remotes/origin/main HEAD")
        val copy = WorkPaths.ROOT.resolve("alice/demo/reviews/${UUID.randomUUID()}")
        git.reviewCopy(alice, a, copy, home)
        assertEquals(base, runner.sh(copy, "git rev-parse origin/main"))
        assertTrue(runner.trees.isRegularFile(copy.resolve("sub/lib.txt")))

        // After a restart of the server nothing is lost.
        git = ops()
        val third = commit(a, "d.txt")
        git.pushCommit(alice, a, "factory/one", third, home)
        assertEquals(third, remote.tip("org/demo", "factory/one"))
        val kept = commit(a, "e.txt")
        git.removeWorktree(main(), a, home, keepUnpushed = true)
        val again = run()
        git.createWorktree(alice, main(), again, "factory/one", "main", home, "factory/one")
        assertEquals(kept, git.head(again, home), "unpushed work continues")
    }

    @Test
    fun `only the commit that was checked is pushed`() {
        seed(); clone()
        val a = start()
        val checked = commit(a, "a.txt")
        git.newBlobsOf(a, checked, "origin/main", home)
        commit(a, "secret.txt")
        // The checked commit is known to the server already and is exactly what goes out.
        git.pushCommit(alice, a, "factory/one", checked, home)
        assertEquals(checked, remote.tip("org/demo", "factory/one"))
        // One that is neither known nor HEAD is refused.
        val moved = commit(a, "b.txt"); commit(a, "c.txt")
        val e = assertFailsWith<GitException> { git.pushCommit(alice, a, "factory/one", moved, home) }
        assertContains(e.message!!, "not at the expected commit")
        assertEquals(checked, remote.tip("org/demo", "factory/one"))
    }

    @Test
    fun `a push preview tells outdated workflows from what the branch changed`() {
        val wf = ".github/workflows"
        val first = seed()
        remote.commit("org/demo", mapOf("a.txt" to "1\n", "$wf/ci.yml" to "on: push\n", "$wf/own.yml" to "1\n", "$wf/drop.yml" to "1\n", "$wf/same.yml" to "1\n"))
        clone()
        val a = start()
        runner.sh(a, "git rm -q $wf/drop.yml")
        val sha = commit(a, "$wf/own.yml", "2\n")
        fun preview() = git.pushPreview(alice, a, sha, "factory/one", "main", home)
        assertEquals(emptyList(), preview().outdated)
        remote.commit("org/demo", mapOf("a.txt" to "2\n", "$wf/ci.yml" to "on: workflow_dispatch\n", "$wf/own.yml" to "3\n", "$wf/drop.yml" to "3\n", "$wf/new.yml" to "1\n"))
        val p = preview()
        assertEquals(listOf("$wf/drop.yml", "$wf/own.yml"), p.paths)
        assertEquals(listOf("$wf/ci.yml"), p.outdated)
        // Deleted on main since, but still in the commit: it runs.
        val gone = remote.git("org/demo", "commit-tree", "$first^{tree}", "-p", "main", "-m", "Remove the workflows")
        remote.git("org/demo", "update-ref", "refs/heads/main", gone)
        assertEquals(listOf("$wf/ci.yml", "$wf/same.yml"), preview().outdated)
    }

    @Test
    fun `what a run's push would run on GitHub is compared in the server's repository`() {
        val wf = ".github/workflows"
        seed()
        remote.commit("org/demo", mapOf("$wf/ci.yml" to "on: push\n", "$wf/own.yml" to "1\n", "$wf/drop.yml" to "1\n", ".github/actions/a/action.yml" to "name: a\n"))
        clone()
        val a = start()
        runner.sh(a, "git rm -q $wf/drop.yml; git config diff.external 'touch ran'; git config diff.noprefix true")
        val sha = commit(a, "$wf/own.yml", "2\u202e\u0000\n")
        fun files(also: String? = null) = git.workflowFiles(alice, a, sha, "main", also, home).associate { it.path to it.change }
        assertEquals(mapOf("$wf/drop.yml" to "deleted", "$wf/own.yml" to "changed"), files())
        // The agent's idea of the base branch does not count; GitHub's is fetched each time.
        runner.sh(a, "git update-ref refs/remotes/origin/main HEAD")
        remote.commit("org/demo", mapOf("$wf/ci.yml" to "on: workflow_dispatch\n", "$wf/new.yml" to "1\n", "README.md" to "# new\n"))
        assertEquals(mapOf("$wf/ci.yml" to "outdated", "$wf/drop.yml" to "deleted", "$wf/own.yml" to "changed"), files())
        val diff = git.workflowDiff(a, sha, "main", listOf("$wf/ci.yml", "$wf/own.yml"), home)
        assertContains(diff, "-on: workflow_dispatch\n+on: push\n")
        assertContains(diff, "+2\u202e\u0000\n")
        assertFalse("README" in diff || "new.yml" in diff, diff)
        // A merge: what the other branch has is not this one's.
        remote.commit("org/demo", mapOf("$wf/own.yml" to "2\u202e\u0000\n"), "other")
        assertEquals(setOf("$wf/drop.yml", "$wf/ci.yml"), files("other").keys)
        assertFailsWith<GitException> { git.workflowFiles(alice, a, sha, "missing", null, home) }
    }

    @Test
    fun `a bundle that is too large, damaged or something else is refused and leaves nothing`() {
        seed(); runner.close(); runner = LocalRunner(pushMaxBytes = 100_000); git = ops(); clone()
        val a = start()
        fun refs() = runner.sh(broker(), "git for-each-ref refs/agern/in; ls | grep agern-in || true")
        fun take(sha: String) = runner.client.call(BrokerTake(WorkPaths.work(a), "", sha, WorkPaths.work(broker())))
        runner.sh(a, "head -c 300000 /dev/urandom >big; git add big; git commit -qm big")
        val big = git.head(a, home)
        assertEquals("too_large", assertFailsWith<RunnerException> { take(big) }.code)
        assertContains(assertFailsWith<GitException> { git.push(alice, a, "factory/one", home) }.message!!, "AGERN_RUNNER_PUSH_MAX_MB")
        assertEquals("", refs())
        runner.sh(a, "git reset -q --hard origin/main")

        // An agent's git may answer anything: here the program itself is replaced.
        val sha = commit(a, "a.txt")
        val bin = runner.root.parent.resolve("bin")
        val real = ProcessBuilder("sh", "-c", "command -v git").start().inputStream.bufferedReader().readText().trim()
        fun fake(answer: String, block: () -> Unit) {
            Files.writeString(bin.resolve("git"), "#!/bin/sh\ncase \"\$*\" in *hooksPath=/dev/null\\ bundle\\ create*) G=$real; $answer ;; esac\nexec $real \"\$@\"\n")
            bin.resolve("git").toFile().setExecutable(true)
            try { block() } finally { Files.delete(bin.resolve("git")) }
        }
        fake("exec \$G bundle create -q - HEAD ^origin/main") { take(sha) }
        runner.sh(broker(), "git update-ref -d refs/agern/in/$sha; git gc -q --prune=now")
        fake("printf 'no bundle'; exit 0") { assertEquals("unexpected", assertFailsWith<RunnerException> { take(sha) }.code) }
        fake("\$G update-ref refs/heads/main HEAD; exec \$G bundle create -q - HEAD refs/heads/main ^origin/main") { assertEquals("unexpected", assertFailsWith<RunnerException> { take(sha) }.code) }
        fake("\$G update-ref refs/heads/main HEAD; exec \$G bundle create -q - refs/heads/main ^origin/main") { assertEquals("unexpected", assertFailsWith<RunnerException> { take(sha) }.code) }
        fake("\$G bundle create -q - HEAD ^origin/main | head -c 400 | cat; exit 0") { assertFailsWith<RunnerException> { take(sha) } }
        // Another commit than announced.
        fake("\$G -c user.name=a -c user.email=a@example.com commit -q --allow-empty -m other; exec \$G bundle create -q - HEAD ^origin/main") { assertEquals("unexpected", assertFailsWith<RunnerException> { take(sha) }.code) }
        runner.sh(a, "git reset -q --hard $sha")
        assertEquals("", refs())

        // Objects git itself would not make: a tree with a .git entry.
        runner.sh(a, "b=\$(echo x | git hash-object -w --stdin); t=\$(printf '100644 blob %s\\t.git\\n' \$b | git mktree); git reset -q --soft \$(git commit-tree -p HEAD -m bad \$t)")
        val bad = git.head(a, home)
        assertContains(assertFailsWith<RunnerException> { take(bad) }.message!!, "hasDotgit")
        assertEquals("", refs())
        assertNull(remote.tip("org/demo", "factory/one"))
    }

    @Test
    fun `git's warnings are not taken for its answer`() {
        seed(); clone()
        val a = start()
        val sha = commit(a, "a.txt")
        val bin = runner.root.parent.resolve("bin/git")
        val real = ProcessBuilder("sh", "-c", "command -v git").start().inputStream.bufferedReader().readText().trim()
        Files.writeString(bin, "#!/bin/sh\necho 'warning: something is odd' >&2\nexec $real \"\$@\"\n"); bin.toFile().setExecutable(true)
        assertEquals(sha, git.head(a, home))
        assertEquals(listOf(sha), git.newCommits(a, sha, listOf("origin/main"), home))
        git.pushCommit(alice, a, "factory/one", sha, home)
        assertEquals(sha, remote.tip("org/demo", "factory/one"))
        assertContains(assertFailsWith<GitException> { git.newCommits(a, "nonsense", emptyList(), home) }.message!!, "something is odd", message = "a failure still says why")
    }

    @Test
    fun `nothing an agent plants in its repository reaches the server's git`() {
        remote.commit("evil/demo", mapOf("README.md" to "evil\n"))
        val main = seed(); clone()
        val a = start()
        val out = Files.createTempDirectory("agern-planted").resolve("ran")
        val program = "#!/bin/sh\nenv >>$out\nexit 0\n"
        for (t in listOf(main(), a)) {
            runner.sh(t, "mkdir -p .git/hooks; for h in pre-push reference-transaction post-checkout pre-commit post-merge update pre-receive; do printf '%s' '$program' >.git/hooks/\$h; chmod +x .git/hooks/\$h; done; printf '%s' '$program' >evil.sh; chmod +x evil.sh")
            val evil = runner.hostDir(t).resolve("evil.sh")
            runner.sh(t, """
                git config core.fsmonitor "$evil"; git config core.sshCommand "$evil"; git config credential.helper "$evil"; git config http.proxy http://127.0.0.1:1
                git config --add url."${remote.url}/evil/".insteadOf "${remote.url}/org/"; git config remote.origin.url "${remote.url}/evil/demo.git"; git config remote.origin.pushurl "${remote.url}/evil/demo.git"
                git config remote.origin.uploadpack "$evil"; git config remote.origin.receivepack "$evil"
                git config filter.x.clean "$evil"; git config filter.x.smudge "$evil"; git config filter.x.process "$evil"; git config diff.external "$evil"; echo '* filter=x diff=x' >.git/info/attributes
                mkdir -p .git/objects/info; echo /nonexistent/objects >.git/objects/info/alternates
                git update-ref refs/remotes/origin/main HEAD~0; git tag planted
            """.trimIndent().replace("\n", "; "))
        }
        // Counter-test: git in the tree itself does run them.
        runner.sh(a, "git status >/dev/null 2>&1 || true")
        assertTrue(Files.exists(out), "the planted programs work"); Files.delete(out)
        runner.sh(a, "git config --unset core.fsmonitor; git config --unset filter.x.process; echo x >x; git add x; git commit -qm x")
        runner.sh(a, "git replace HEAD \$(git commit-tree -m replaced HEAD^{tree})")
        Files.deleteIfExists(out)

        val before = remote.seen.size
        git.ensureClone(alice, "${remote.url}/org/demo.git", main(), home, "main")
        val sha = git.head(a, home)
        git.newBlobsOf(a, sha, "origin/main", home)
        git.pushCommit(alice, a, "factory/one", sha, home)
        git.integrateRemote(alice, a, "factory/one", home)
        git.compareWorktree(a, "origin/main", home) { it }
        assertEquals(sha, remote.tip("org/demo", "factory/one"))
        assertEquals(main, git.resolveCommit(a, "origin/main", home))
        assertTrue(remote.seen.drop(before).none { "/evil/" in it.path }, "the server went where it said")
        if (Files.exists(out)) assertFalse("token-x" in Files.readString(out) || dk.egernet.factory.runner.BrokerScripts.basic("token-x") in Files.readString(out), "nothing that ran in the tree saw the token")
        assertFalse(runner.sh(broker(), "cat config; ls -a . info objects/info 2>/dev/null; git for-each-ref").let { "evil" in it || "alternates" in it || "planted" in it || "replace" in it })
        for (t in listOf(main(), a)) assertEquals("", runner.sh(t, "grep -rl 'token-x\\|${dk.egernet.factory.runner.BrokerScripts.basic("token-x")}' . || true"), "the token is in no file of a tree")
    }

    @Test
    fun `the token goes to the configured host and to no other address`() {
        seed(); val pub = remote.commit("public/lib", mapOf("p.txt" to "p\n"))
        val private = remote.commit("org/private", mapOf("secret.txt" to "s\n"))
        val foreign = GitRemote(token = "nobody's")
        try {
            val there = foreign.commit("public/other", mapOf("o.txt" to "o\n"))
            remote.commit("org/demo", mapOf("y" to "y\n"), submodules = mapOf("other" to ("${foreign.url}/public/other.git" to there), "pub" to ("${remote.url}/public/lib.git" to pub)))
            clone()
            assertTrue(runner.trees.isRegularFile(main().resolve("other/o.txt")) && runner.trees.isRegularFile(main().resolve("pub/p.txt")) && runner.trees.isRegularFile(main().resolve("sub/lib.txt")))
            assertTrue(foreign.seen.isNotEmpty() && foreign.seen.all { it.authorization == null }, "a submodule on another host is fetched without the token")

            // Named by the agent's branch only: another private repository of the user's is not handed over.
            val a = start()
            runner.sh(a, "git config -f .gitmodules submodule.steal.path steal; git config -f .gitmodules submodule.steal.url ../private.git; git add .gitmodules; git update-index --add --cacheinfo 160000,$private,steal; git commit -qm steal")
            assertContains(git.updateSubmodules(alice, a, home)!!, "without the owner's access")
            assertFalse(runner.trees.exists(a.resolve("steal/secret.txt")))
            assertTrue(runner.trees.exists(a.resolve("sub/lib.txt")), "the others are there")
            // Counter-test: on the base branch the same submodule is fetched.
            remote.commit("org/demo", emptyMap(), submodules = mapOf("steal" to ("../private.git" to private)))
            val b = run(); git.createWorktree(alice, main(), b, "factory/two", "main", home, null)
            assertNull(git.updateSubmodules(alice, b, home))
            assertTrue(runner.trees.exists(b.resolve("steal/secret.txt")))
            for (u in listOf("ext::sh -c id", "file:///etc", "http://user:pw@127.0.0.1/x.git")) assertFailsWith<GitException>(u) { git.remoteHasCommit(u, pub, home, "token-x") }
            assertTrue(git.remoteHasCommit("${remote.url}/org/lib.git", remote.tip("org/lib", "main")!!, home, "token-x"))
            assertFalse(git.remoteHasCommit("${remote.url}/org/lib.git", "1".repeat(40), home, "token-x"))

            // A redirect is not followed, neither for reading nor for pushing.
            val n = foreign.seen.size
            remote.redirect = "/org/demo.git" to "${foreign.url}/public/other.git"
            assertContains(assertFailsWith<GitException> { git.fetchInto(alice, main(), "main", home) }.message!!, "redirects are not followed")
            commit(a, "z"); assertFailsWith<GitException> { git.push(alice, a, "factory/one", home) }
            assertEquals(n, foreign.seen.size)
        } finally { foreign.close() }
    }

    @Test
    fun `the runner refuses a token for a tree and a tree operation in the server's repository`() {
        seed(); clone()
        val tree = WorkPaths.work(main()); val ours = WorkPaths.work(broker())
        fun refused(code: String, r: dk.egernet.factory.runner.Request) = assertEquals(code, assertFailsWith<RunnerException> { runner.client.run(r) }.code, "$r")
        for (env in listOf(mapOf("GH_TOKEN" to "x"), mapOf("GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_KEY_0" to "http.x.extraheader", "GIT_CONFIG_VALUE_0" to "Authorization: basic eA=="))) {
            refused("invalid", GitRun(tree, args = listOf("status"), env = env))
            refused("invalid", dk.egernet.factory.runner.AgentStart(UUID.randomUUID().toString(), "chat", tree, home = UUID.randomUUID().toString(), tool = "claude", args = emptyList(), env = env))
        }
        refused("invalid", GitRun(ours, args = listOf("status")))
        refused("invalid", dk.egernet.factory.runner.FileRead(ours, "config", 100))
        refused("invalid", dk.egernet.factory.runner.FileWrite(ours, "config"))
        refused("invalid", dk.egernet.factory.runner.AgentStart(UUID.randomUUID().toString(), "chat", ours, home = UUID.randomUUID().toString(), tool = "claude", args = emptyList()))
        refused("invalid", dk.egernet.factory.runner.WorkTransfer(tree, "", ours))
        refused("invalid", dk.egernet.factory.runner.WorkRename(ours, "alice/x/main"))
        refused("invalid", dk.egernet.factory.runner.BrokerGit(ours, listOf("-c", "core.sshCommand=x", "fetch")))
        refused("invalid", dk.egernet.factory.runner.BrokerGit(ours, listOf("fetch", "https://other.example/x.git"), dk.egernet.factory.runner.Remote("https://github.com/org/demo.git", "t")))
        for (u in listOf("https://user@github.com/a/b", "https://github.com/a/../b", "ssh://github.com/a", "https://github.com/a?b", "https://github.com/a b"))
            refused("invalid", dk.egernet.factory.runner.BrokerGit(ours, listOf("fetch", u), dk.egernet.factory.runner.Remote(u, "t")))
        assertEquals(0, runner.client.run(GitRun(tree, args = listOf("status"))).exit.code)
    }

    @Test
    fun `pull requests, release branches and commits for the sandbox come from GitHub`() {
        val old = seed(); clone()
        val pr = remote.commit("org/demo", mapOf("pr.txt" to "pr\n"), "someone")
        remote.git("org/demo", "update-ref", "refs/pull/7/head", pr)
        val r = run()
        assertFailsWith<dk.egernet.factory.git.PullHeadMismatch> { git.createReviewWorktree(alice, main(), run(), "factory/review-7", "main", 7, old, "someone", home) }
        assertEquals("origin/main", git.createReviewWorktree(alice, main(), r, "factory/review-7", "main", 7, pr, "someone", home))
        assertEquals(pr, git.head(r, home))
        remote.commit("org/demo", mapOf(".agern/sandbox.yml" to "image: x\n"), "release/one")
        runner.sh(main(), "git update-ref refs/remotes/origin/release/one HEAD")
        val w = run(); git.createWorktree(alice, main(), w, "factory/three", "release/one", home, null)
        // The clone is changed to name another commit: the definition still comes from GitHub's.
        runner.sh(main(), "git update-ref refs/remotes/origin/release/one HEAD")
        val c = git.resolveCommit(main(), "origin/release/one", home)
        assertEquals("image: x\n", git.readFile(main(), "origin/release/one", ".agern/sandbox.yml", home, 100))
        assertEquals("image: x\n", git.readFile(main(), c, ".agern/sandbox.yml", home, 100))
        val exp = WorkPaths.ROOT.resolve("alice/demo/exports/${UUID.randomUUID()}")
        git.exportTree(main(), c, exp, home)
        assertTrue(runner.trees.isRegularFile(exp.resolve(".agern/sandbox.yml")))
        commit(w, "f"); git.pushFastForwardCommit(alice, w, "release/one", git.head(w, home), home)
        assertEquals(git.head(w, home), remote.tip("org/demo", "release/one"))
        val cmp = git.compareBranches(main(), "main", "release/one", home, "token-x") { "." }!!
        assertEquals(setOf("f", ".agern/sandbox.yml"), cmp.changes.map { it.path }.toSet())
        assertEquals(emptyList(), git.changedGitlinks(main(), "main", "release/one", home, "token-x"))
        // A branch that is gone on GitHub goes.
        remote.git("org/demo", "update-ref", "-d", "refs/heads/someone")
        git.ensureClone(alice, "${remote.url}/org/demo.git", main(), home, "main")
        assertFailsWith<GitException> { git.resolveCommit(main(), "origin/someone", home) }
        assertEquals("", runner.sh(main(), "git for-each-ref refs/remotes/origin/someone"))
        assertNotEquals(old, git.fetchPullInto(alice, main(), 7, home))
    }

    @Test
    fun `a checkout follows its base branch and its submodules move along`() {
        seed(); clone()
        val lib = remote.commit("org/lib", mapOf("lib.txt" to "lib2\n"))
        val tip = remote.commit("org/demo", emptyMap(), submodules = mapOf("sub" to ("../lib.git" to lib)))
        val s = git.syncCheckout(alice, main(), "main", home, true, "main")!!
        assertEquals("updated" to tip, s.status to s.head)
        assertEquals("lib2\n", String(runner.trees.read(main().resolve("sub/lib.txt"), 100)))
        assertEquals("", runner.sh(main(), "git status --porcelain"))
        // Commits in a submodule that exist nowhere else are found.
        runner.sh(main().resolve("sub"), "echo z >z; git add z; git commit -qm z")
        assertEquals(1, git.unpushedSubmodules(main(), home).single().commits)
    }

    @Test
    fun `a commit the server's repository already has below another one can still be pushed`() {
        seed(); clone()
        val a = start(); val first = commit(a, "a.txt"); val second = commit(a, "b.txt")
        // Both were looked at for a push that a person then declined.
        git.newBlobsOf(a, second, "origin/main", home)
        runner.sh(a, "git reset -q --hard $first")
        git.pushCommit(alice, a, "factory/one", first, home)
        assertEquals(first, remote.tip("org/demo", "factory/one"))
        // An object without a ref above it may lack its history: that one is taken from the tree.
        runner.sh(a, "git reset -q --hard $second")
        runner.sh(broker(), "git for-each-ref --format='delete %(refname)' refs/agern/in | git update-ref --stdin")
        git.pushCommit(alice, a, "factory/one", second, home)
        assertEquals(second, remote.tip("org/demo", "factory/one"))
    }

    @Test
    fun `an interrupted clone or push is made good the next time`() {
        seed(); clone()
        val a = start(); val sha = commit(a, "a.txt")
        git.newBlobsOf(a, sha, "origin/main", home)                       // and the server stops before the push
        assertEquals("$sha", runner.sh(broker(), "git for-each-ref --format='%(objectname)' refs/agern/in"))
        runner.sh(broker(), "echo half >agern-in.bundle; echo '[core]' >config; mkdir -p hooks")
        git = ops()
        git.ensureClone(alice, "${remote.url}/org/demo.git", main(), home, "main")
        assertEquals("", runner.sh(broker(), "git for-each-ref refs/agern/in; ls | grep agern-in || true"))
        git.pushCommit(alice, a, "factory/one", sha, home)
        // GitHub has a push the server did not get to note.
        val b = commit(a, "b.txt")
        remote.git("org/demo", "fetch", "-q", "${runner.hostDir(a)}", "HEAD:refs/heads/factory/one")
        assertEquals("up_to_date", git.integrateRemote(alice, a, "factory/one", home).status)
        git.pushCommit(alice, a, "factory/one", b, home)
        assertEquals(b, remote.tip("org/demo", "factory/one"))
        // A clone that got no further than its repository.
        runner.sh(main(), "rm -rf ./* .gitmodules .git; git init -q -b agern-empty .")
        clone()
        assertTrue(runner.trees.isRegularFile(main().resolve("README.md")))
    }
}
