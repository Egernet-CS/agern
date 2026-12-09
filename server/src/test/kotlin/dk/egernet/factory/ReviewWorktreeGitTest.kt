package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.PullHeadMismatch
import dk.egernet.factory.github.ClaudeCredential
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A review run's worktree (docs/ARCHITECTURE.md §6 "Review runs") with the real git CLI against a local bare remote:
 * the pull request's head is fetched through `refs/pull/<n>/head`, checked against the head GitHub reported, and its
 * commit authors are listed.
 */
class ReviewWorktreeGitTest {
    private val tmp: Path = Files.createTempDirectory("agern-review-worktree")
    private val home: Path = Files.createDirectories(tmp.resolve("home"))
    private val git = CliGitOps(System.getenv("PATH") ?: "/usr/bin:/bin", "https://github.invalid/", localOnly = false)
    private val id = AgentIdentity("alice", "Alice", "alice", null, ClaudeCredential("oauth_token", "x"))
    private val remote: Path = tmp.resolve("remote.git")
    private val author: Path = tmp.resolve("author")
    private val clone: Path = tmp.resolve("clone")
    private val wt: Path = tmp.resolve("wt")

    @AfterTest fun tearDown() {
        tmp.toFile().deleteRecursively()
    }

    private fun gitIn(cwd: Path, vararg args: String, name: String = "Test", email: String = "test@example.invalid"): String {
        val pb = ProcessBuilder(listOf("git", "-c", "user.name=$name", "-c", "user.email=$email", "-c", "commit.gpgsign=false") + args)
            .directory(cwd.toFile()).redirectErrorStream(true)
        pb.environment()["HOME"] = home.toString()
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        return out
    }

    private fun commit(repo: Path, file: String, message: String, name: String = "Test", email: String = "test@example.invalid"): String {
        Files.writeString(repo.resolve(file), message)
        gitIn(repo, "add", file)
        gitIn(repo, "commit", "-q", "-m", message, name = name, email = email)
        return gitIn(repo, "rev-parse", "HEAD").trim()
    }

    /** A remote with `main` and pull request 7 (`refs/pull/7/head`, two authors, not on any branch); returns its head. */
    private fun setUp(): String {
        gitIn(tmp, "init", "-q", "--bare", "-b", "main", remote.toString())
        gitIn(tmp, "clone", "-q", remote.toString(), author.toString())
        gitIn(author, "checkout", "-q", "-b", "main")
        commit(author, "a.txt", "base")
        gitIn(author, "push", "-q", "origin", "main")
        gitIn(author, "checkout", "-q", "-b", "feature")
        commit(author, "b.txt", "one", name = "Carol <x>", email = "carol@example.com")
        commit(author, "c.txt", "two", name = "Dan", email = "dan@example.com")
        val head = commit(author, "d.txt", "three", name = "Carol <x>", email = "carol@example.com")
        gitIn(author, "push", "-q", "origin", "HEAD:refs/pull/7/head")
        gitIn(tmp, "clone", "-q", remote.toString(), clone.toString())
        return head
    }

    @Test
    fun `the pull request's head is fetched and checked out on the local branch`() {
        val head = setUp()
        val base = git.createReviewWorktree(id, clone, wt, "factory/review-7-abcdef12", "main", 7, head, "feature", home)
        assertEquals("origin/main", base)
        assertEquals(head, git.head(wt, home))
        assertEquals("factory/review-7-abcdef12", gitIn(wt, "rev-parse", "--abbrev-ref", "HEAD").trim())
        // Nothing was added as a remote.
        assertEquals("origin", gitIn(clone, "remote").trim())
        assertEquals(listOf("Carol x <carol@example.com>", "Dan <dan@example.com>"), git.authors(wt, base, home))
        assertEquals(listOf("Carol x <carol@example.com>"), git.authors(wt, base, home, max = 1))
    }

    @Test
    fun `a head other than the one GitHub reported is refused`() {
        setUp()
        val other = "0".repeat(39) + "1"
        assertFailsWith<PullHeadMismatch> { git.createReviewWorktree(id, clone, wt, "factory/review-7-abcdef12", "main", 7, other, "feature", home) }
        assertFalse(Files.exists(wt.resolve("b.txt")))
        assertFailsWith<dk.egernet.factory.git.GitException> {
            git.createReviewWorktree(id, clone, wt, "factory/review-7-abcdef12", "main", 7, "not-a-sha", "feature", home)
        }
        assertTrue(git.authors(clone, "origin/nope", home).isEmpty())
    }
}
