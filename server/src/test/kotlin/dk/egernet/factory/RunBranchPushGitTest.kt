package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.PushRejectedException
import dk.egernet.factory.git.UPDATE_CONFLICT
import dk.egernet.factory.git.UPDATE_MERGED
import dk.egernet.factory.git.UPDATE_UP_TO_DATE
import dk.egernet.factory.github.ClaudeCredential
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.extension
import kotlin.io.path.readLines
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pushing a run branch and merging in commits pushed to it outside Agern (docs/ARCHITECTURE.md §6 "Worktrees and
 * branches"), with the real git CLI against a local bare remote: [CliGitOps.push] is a fast-forward only and
 * [CliGitOps.integrateRemote] merges what the remote has.
 */
class RunBranchPushGitTest {
    private val tmp: Path = Files.createTempDirectory("agern-run-branch-push")
    private val home: Path = Files.createDirectories(tmp.resolve("home"))
    private val git = CliGitOps(System.getenv("PATH") ?: "/usr/bin:/bin", "https://github.invalid/", localOnly = false)
    private val id = AgentIdentity("alice", "Alice", "alice", null, ClaudeCredential("oauth_token", "x"))
    private val remote: Path = tmp.resolve("remote.git")
    private val outside: Path = tmp.resolve("outside")
    private val clone: Path = tmp.resolve("clone")
    private val wt: Path = tmp.resolve("wt")
    private val branch = "factory/issue-1-thing-abc"

    @AfterTest fun tearDown() {
        tmp.toFile().deleteRecursively()
    }

    private fun gitIn(cwd: Path, vararg args: String): String {
        val pb = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false") + args)
            .directory(cwd.toFile()).redirectErrorStream(true)
        pb.environment()["HOME"] = home.toString()
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        return out
    }

    private fun commit(repo: Path, file: String, text: String, message: String): String {
        Files.writeString(repo.resolve(file), text)
        gitIn(repo, "add", file)
        gitIn(repo, "commit", "-q", "-m", message)
        return head(repo)
    }

    private fun head(repo: Path) = gitIn(repo, "rev-parse", "HEAD").trim()
    private fun remoteTip(): String? = runCatching { gitIn(remote, "rev-parse", "--verify", "refs/heads/$branch").trim() }.getOrNull()
    private fun isAncestor(repo: Path, a: String, b: String) =
        ProcessBuilder("git", "merge-base", "--is-ancestor", a, b).directory(repo.toFile()).start().waitFor() == 0

    /** A bare remote with `main`, the owner's clone, and the run's worktree on [branch] (not pushed yet). */
    private fun setUp() {
        gitIn(tmp, "init", "-q", "--bare", "-b", "main", remote.toString())
        gitIn(tmp, "clone", "-q", remote.toString(), outside.toString())
        gitIn(outside, "checkout", "-q", "-b", "main")
        commit(outside, "a.txt", "one\n", "base")
        gitIn(outside, "push", "-q", "origin", "main")
        gitIn(tmp, "clone", "-q", remote.toString(), clone.toString())
        git.createWorktree(id, clone, wt, branch, "main", home)
        commit(wt, "b.txt", "agern\n", "Agern's work")
    }

    /** Agern's first push, then an outside commit on top of it (from the outside clone); returns the outside commit. */
    private fun pushThenOutside(file: String = "c.txt", text: String = "outside\n"): String {
        git.push(id, wt, branch, home)
        gitIn(outside, "fetch", "-q", "origin")
        gitIn(outside, "checkout", "-q", "-B", "run", "origin/$branch")
        val sha = commit(outside, file, text, "Fix CI from outside")
        gitIn(outside, "push", "-q", "origin", "run:$branch")
        return sha
    }

    // ------------------------------------------------------------ push

    @Test
    fun `a push over a commit the worktree lacks is refused and the remote is unchanged`() {
        setUp()
        val theirs = pushThenOutside()
        commit(wt, "d.txt", "more\n", "More of Agern's work")
        // The remote-tracking ref has seen the outside commit: a lease would have matched; a fast-forward push does not.
        gitIn(wt, "fetch", "-q", "origin", "+refs/heads/$branch:refs/remotes/origin/$branch")
        assertFailsWith<PushRejectedException> { git.push(id, wt, branch, home) }
        assertEquals(theirs, remoteTip())
    }

    @Test
    fun `integrating and then pushing keeps the outside commit on the remote`() {
        setUp()
        val theirs = pushThenOutside()
        val mine = commit(wt, "d.txt", "more\n", "More of Agern's work")
        val r = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_MERGED, r.status)
        git.push(id, wt, branch, home)
        val tip = remoteTip()!!
        assertEquals(head(wt), tip)
        assertTrue(isAncestor(remote, theirs, tip))
        assertTrue(isAncestor(remote, mine, tip))
    }

    // ------------------------------------------------------------ integrateRemote

    @Test
    fun `a missing remote branch and an unchanged one are up to date`() {
        setUp()
        val before = head(wt)
        // A stale remote-tracking ref does not count when the remote has no such branch.
        gitIn(wt, "update-ref", "refs/remotes/origin/$branch", gitIn(wt, "rev-parse", "HEAD~1").trim())
        val missing = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_UP_TO_DATE, missing.status)
        assertNull(missing.remoteSha)
        assertEquals(before, head(wt))

        git.push(id, wt, branch, home)
        val same = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_UP_TO_DATE, same.status)
        assertEquals(before, same.remoteSha)
        assertEquals(0, same.count)
        assertEquals(before, head(wt))
    }

    @Test
    fun `a remote ahead of HEAD is a fast-forward`() {
        setUp()
        val theirs = pushThenOutside()
        val before = head(wt)
        val r = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_MERGED, r.status)
        assertEquals(theirs, r.head)
        assertEquals(theirs, head(wt))
        assertEquals(before, r.headBefore)
        assertEquals(1, r.count)
        assertEquals(listOf(theirs to "Fix CI from outside"), r.commits.map { it.sha to it.subject })
    }

    @Test
    fun `diverged histories get a merge commit with both parents`() {
        setUp()
        val theirs = pushThenOutside()
        val mine = commit(wt, "d.txt", "more\n", "More of Agern's work")
        val r = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_MERGED, r.status)
        assertEquals(head(wt), r.head)
        assertEquals(listOf(mine, theirs), gitIn(wt, "rev-list", "--parents", "-n", "1", "HEAD").trim().split(' ').drop(1))
        assertEquals("Merge commits pushed to $branch outside Agern", gitIn(wt, "log", "-1", "--format=%s").trim())
        assertEquals("", gitIn(wt, "status", "--porcelain", "--untracked-files=no"))
    }

    @Test
    fun `colliding changes leave the worktree mid-merge with the conflicting paths`() {
        setUp()
        val theirs = pushThenOutside(file = "b.txt", text = "theirs\n")
        val mine = commit(wt, "b.txt", "mine\n", "Agern changes b")
        val r = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_CONFLICT, r.status)
        assertEquals(listOf("b.txt"), r.conflicts)
        assertEquals(theirs, r.remoteSha)
        assertEquals(mine, r.headBefore)
        val st = git.mergeState(wt, theirs, home)
        assertTrue(st.merging && st.unmerged == listOf("b.txt"), st.toString())
        git.restore(wt, r.headBefore, home)
        assertEquals(mine, head(wt))
        assertTrue(!git.mergeState(wt, theirs, home).merging)
    }

    @Test
    fun `only merge commits on the remote are counted when there is nothing else`() {
        setUp()
        git.push(id, wt, branch, home)
        // Someone merges main (already contained) into the run branch on GitHub: the only new commit is the merge commit.
        gitIn(outside, "fetch", "-q", "origin")
        val tip = gitIn(outside, "rev-parse", "origin/$branch").trim()
        val merge = gitIn(outside, "commit-tree", "$tip^{tree}", "-p", tip, "-p", "origin/main", "-m", "Merge main into the run branch").trim()
        gitIn(outside, "push", "-q", "origin", "$merge:refs/heads/$branch")
        val r = git.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_MERGED, r.status)
        assertEquals(1, r.count)
        assertEquals("Merge main into the run branch", r.commits.single().subject)
    }

    @Test
    fun `fake-GitHub mode is up to date without a remote`() {
        setUp()
        val local = CliGitOps(System.getenv("PATH") ?: "/usr/bin:/bin", "https://github.invalid/", localOnly = true)
        // A remote that cannot be reached: any fetch would fail.
        gitIn(wt, "remote", "set-url", "origin", tmp.resolve("nowhere.git").toString())
        val before = head(wt)
        val r = local.integrateRemote(id, wt, branch, home)
        assertEquals(UPDATE_UP_TO_DATE, r.status)
        assertEquals(before, r.head)
        local.push(id, wt, branch, home)
    }

    // ------------------------------------------------------------ source check

    @Test
    fun `no git invocation in the server forces a push`() {
        val mainDir = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("server/src/main/kotlin") }.firstOrNull { Files.isDirectory(it) }
            ?: Path.of("src/main/kotlin").toAbsolutePath().takeIf { Files.isDirectory(it) }
            ?: error("server/src/main/kotlin not found")
        val offenders = mutableListOf<String>()
        Files.walk(mainDir).use { paths ->
            paths.filter { it.extension == "kt" }.forEach { file ->
                file.readLines().forEachIndexed { i, line ->
                    val code = line.trim()
                    if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) return@forEachIndexed
                    val forced = "--force-with-lease" in code ||
                        ("\"--force\"" in code && "\"push\"" in code) || Regex("\"\\+refs/heads/[^\"]*\"").containsMatchIn(code) && "\"push\"" in code
                    if (forced) offenders += "$file:${i + 1}: $code"
                }
            }
        }
        assertEquals(emptyList(), offenders)
    }
}
