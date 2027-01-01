package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.GitOps
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Commits pushed to a run branch outside Agern are never dropped (docs/ARCHITECTURE.md §6 "Worktrees and branches"):
 * the fake GitHub, real git with a local bare repository as `origin`, and fake builders that commit in their worktree.
 * The outside pushes come from a clone of their own.
 */
class OutsideCommitsTest {
    private val remotes: Path = Files.createTempDirectory("agern-outside-commits")
    private val origin: Path = remotes.resolve("demo-app.git")
    private val outside: Path = remotes.resolve("outside")
    private val git = OutsideGit(CliGitOps(System.getenv("PATH") ?: "/usr/bin:/bin", "https://github.invalid/", localOnly = false))
    private val world = TestWorld(twoFactor = false, gitOps = git)
    private val s = world.services
    private val alice = world.user("alice")

    /** The prompts each builder got, in order, and the files its worktree had when it started. */
    private val builderPrompts = CopyOnWriteArrayList<String>()
    private val builderSaw = ConcurrentHashMap<Int, Set<String>>()
    /** Runs in the builder that is resumed for a conflict at push time (default: resolves keeping both sides). */
    @Volatile private var onConflict: (Path) -> Unit = { wt ->
        Files.writeString(wt.resolve("feature.txt"), "feature\nfrom outside\n")
        gitIn(wt, "add", "feature.txt")
        gitIn(wt, "commit", "-q", "--no-edit")
    }
    /** Runs in a reviewer of round 0 (after Agern's first push). */
    @Volatile private var onFirstReview: () -> Unit = {}
    @Volatile private var codeChangesOnce = false
    @Volatile private var approver = "APPROVE"

    init {
        gitIn(remotes, "init", "-q", "--bare", "-b", "main", origin.toString())
        gitIn(remotes, "clone", "-q", origin.toString(), outside.toString())
        gitIn(outside, "checkout", "-q", "-b", "main")
        Files.writeString(outside.resolve("README.md"), "# demo\n")
        gitIn(outside, "add", "README.md")
        gitIn(outside, "commit", "-q", "-m", "Initial commit")
        gitIn(outside, "push", "-q", "origin", "main")
        world.github.cloneUrls["demo-app"] = origin.toString()
        val reviewed = java.util.concurrent.atomic.AtomicBoolean()
        world.launcher.stage = { p ->
            p.init()
            val prompt = p.spec.prompt.orEmpty()
            val wt = p.spec.workDir
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo it.")
                "builder" -> {
                    builderPrompts += prompt
                    builderSaw[builderPrompts.size - 1] = Files.list(wt).use { l -> l.map { it.fileName.toString() }.toList().toSet() }
                    when {
                        prompt.startsWith("Message from Agern: before pushing") -> onConflict(wt)
                        prompt.contains("This is update round") -> {}
                        prompt.contains("fix round") -> {
                            Files.writeString(wt.resolve("fix.txt"), "fixed\n")
                            gitIn(wt, "add", "fix.txt"); gitIn(wt, "commit", "-q", "-m", "Fix the findings")
                        }
                        else -> {
                            Files.writeString(wt.resolve("feature.txt"), "feature\n")
                            gitIn(wt, "add", "feature.txt"); gitIn(wt, "commit", "-q", "-m", "Add the feature")
                        }
                    }
                    p.result("Done.")
                }
                "approver" -> p.result(null, buildJsonObject { put("verdict", approver); put("summary", "approver: $approver") })
                else -> {
                    if (reviewed.compareAndSet(false, true)) onFirstReview()
                    val changes = codeChangesOnce && p.spec.kind == "code" && !prompt.contains("fix round") && builderPrompts.size == 1
                    p.result(null, buildJsonObject {
                        put("verdict", if (changes) "CHANGES" else "PASS"); put("summary", "ok")
                        put("findings", buildJsonArray {
                            if (changes) add(buildJsonObject { put("severity", "major"); put("file", "x"); put("detail", "Fix it") })
                        })
                    })
                }
            }
            p.exit(0)
        }
    }

    @AfterTest fun tearDown() {
        world.close()
        remotes.toFile().deleteRecursively()
    }

    /** Delegates to real git; [beforePush] runs once, just before the next push of a run branch. */
    class OutsideGit(private val inner: GitOps) : GitOps by inner {
        @Volatile var beforePush: (() -> Unit)? = null
        val pushes = CopyOnWriteArrayList<String>()
        override fun push(id: AgentIdentity, worktree: Path, branch: String, home: Path) {
            beforePush?.also { beforePush = null }?.invoke()
            pushes += branch
            inner.push(id, worktree, branch, home)
        }
        override fun pushCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) {
            beforePush?.also { beforePush = null }?.invoke()
            pushes += branch
            inner.pushCommit(id, worktree, branch, sha, home)
        }
    }

    private fun gitIn(cwd: Path, vararg args: String): String {
        val pb = ProcessBuilder(listOf("git", "-c", "user.name=Outside", "-c", "user.email=outside@example.invalid", "-c", "commit.gpgsign=false") + args)
            .directory(cwd.toFile()).redirectErrorStream(true)
        pb.environment()["HOME"] = remotes.toString()
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0) { "git ${args.joinToString(" ")} in $cwd failed: $out" }
        return out
    }

    private fun tip(branch: String) = gitIn(origin, "rev-parse", "refs/heads/$branch").trim()
    private fun onRemote(sha: String, branch: String) =
        ProcessBuilder("git", "merge-base", "--is-ancestor", sha, "refs/heads/$branch").directory(origin.toFile()).start().waitFor() == 0

    /** Pushes a commit of [file] to [branch] from the outside clone, on top of the branch (else of main); returns it. */
    private fun pushOutside(branch: String, file: String = "outside.txt", text: String = "from outside\n"): String {
        gitIn(outside, "fetch", "-q", "origin")
        val exists = gitIn(outside, "ls-remote", "--heads", "origin", branch).isNotBlank()
        gitIn(outside, "checkout", "-q", "-B", "run", if (exists) "origin/$branch" else "origin/main")
        Files.writeString(outside.resolve(file), text)
        gitIn(outside, "add", file)
        gitIn(outside, "commit", "-q", "-m", "Fix CI from outside")
        gitIn(outside, "push", "-q", "origin", "run:refs/heads/$branch")
        return gitIn(outside, "rev-parse", "HEAD").trim()
    }

    private fun start() = runBlocking { s.orchestrator.start(alice, "demo-app", 1, null) }
    private fun await(id: UUID) = world.awaitRun(id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN, 60_000)
    private fun branchOf(id: UUID) = s.runs.get(id)!!.branch!!

    private fun systemTexts(session: UUID): List<String> = s.events.list(session, 0, 5000).filter { it.type == "system" }
        .mapNotNull { (it.payload as JsonObject)["text"]?.jsonPrimitive?.content }

    private fun builderSessions(id: UUID, round: Int) = s.runs.stages(id).filter { it.role == "builder" && it.round == round }.mapNotNull { it.sessionId }

    private fun eventually(what: String, timeoutMs: Long = 30_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for: $what" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `a commit pushed before a fix round is in the fix builder's worktree and stays on the branch`() {
        codeChangesOnce = true
        val runRef = arrayOfNulls<UUID>(1)
        var theirs = ""
        onFirstReview = { theirs = pushOutside(branchOf(runRef[0]!!)) }
        val run = start()
        runRef[0] = run.id
        val done = await(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        val branch = done.branch!!
        // The fix builder started on top of the outside commit and was told about it.
        val fix = builderPrompts.indexOfFirst { it.contains("fix round") }
        assertTrue("outside.txt" in builderSaw[fix]!!, builderSaw[fix].toString())
        assertTrue(builderPrompts[fix].contains("<outside_commits>\n${theirs.take(7)} Fix CI from outside\n</outside_commits>"), builderPrompts[fix])
        assertTrue(onRemote(theirs, branch))
        // The note on the fix builder's session.
        val notes = builderSessions(run.id, 1).flatMap { systemTexts(it) }
        assertTrue(notes.contains("Included 1 commit pushed to the branch outside Agern (`${theirs.take(7)}`)"), notes.toString())
        assertTrue(builderSessions(run.id, 0).flatMap { systemTexts(it) }.none { it.startsWith("Included") })
    }

    @Test
    fun `a commit pushed before an update round stays on the branch and the pushed head contains it`() {
        approver = "ESCALATE"
        val run = start()
        val waiting = await(run.id)
        assertEquals(RunStatus.NEEDS_HUMAN, waiting.status, waiting.error)
        val branch = waiting.branch!!
        val theirs = pushOutside(branch)
        // main moves on, so the run can be updated from it.
        gitIn(outside, "checkout", "-q", "-B", "main", "origin/main")
        Files.writeString(outside.resolve("main.txt"), "main\n")
        gitIn(outside, "add", "main.txt"); gitIn(outside, "commit", "-q", "-m", "Main moves on")
        gitIn(outside, "push", "-q", "origin", "main")
        runBlocking { s.factory.updateRun(alice, run.id) }
        eventually("the update round ran") { s.runs.updates(run.id).isNotEmpty() && s.orchestrator.job(run.id) == null }
        val after = s.runs.get(run.id)!!
        val u = s.runs.updates(run.id).single()
        assertTrue(onRemote(theirs, branch), "the outside commit is on the branch")
        // The round's recorded builder head is the head it pushed, and that contains the outside commit.
        val pushed = tip(branch)
        assertEquals(pushed, u.headAfter, after.error)
        assertEquals(theirs, gitIn(origin, "merge-base", theirs, pushed).trim())
        val prompt = builderPrompts.last { it.contains("This is update round") }
        assertTrue(prompt.contains("${theirs.take(7)} Fix CI from outside"), prompt)
        val notes = builderSessions(run.id, u.round).flatMap { systemTexts(it) }
        assertTrue(notes.contains("Included 1 commit pushed to the branch outside Agern (`${theirs.take(7)}`)"), notes.toString())
    }

    @Test
    fun `a push between Agern's merge and its push is merged in and pushed again, never overwritten`() {
        val runRef = arrayOfNulls<UUID>(1)
        var theirs = ""
        git.beforePush = { theirs = pushOutside(branchOf(runRef[0]!!)) }
        val run = start()
        runRef[0] = run.id
        val done = await(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        val branch = done.branch!!
        assertEquals(2, git.pushes.count { it == branch }, git.pushes.toString())
        assertTrue(onRemote(theirs, branch))
        val tree = gitIn(origin, "ls-tree", "--name-only", "refs/heads/$branch")
        assertTrue("feature.txt" in tree && "outside.txt" in tree, tree)
        val notes = builderSessions(run.id, 0).flatMap { systemTexts(it) }
        assertTrue(notes.contains("Included 1 commit pushed to the branch outside Agern (`${theirs.take(7)}`)"), notes.toString())
    }

    @Test
    fun `a conflict at push time is resolved by the resumed builder and the push holds both sides`() {
        val runRef = arrayOfNulls<UUID>(1)
        var theirs = ""
        git.beforePush = { theirs = pushOutside(branchOf(runRef[0]!!), file = "feature.txt", text = "from outside\n") }
        val run = start()
        runRef[0] = run.id
        val done = await(run.id)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        val conflict = builderPrompts.single { it.startsWith("Message from Agern: before pushing") }
        assertTrue(conflict.contains("(`${theirs.take(7)}`)") && conflict.contains("- `feature.txt`"), conflict)
        assertTrue(conflict.contains("never resolve a conflict by dropping the other side's change"), conflict)
        val branch = done.branch!!
        assertTrue(onRemote(theirs, branch))
        assertEquals("feature\nfrom outside\n", gitIn(origin, "show", "refs/heads/$branch:feature.txt"))
    }

    @Test
    fun `an unresolved conflict at push time fails the push, restores the worktree and leaves the remote alone`() {
        onConflict = {}
        val runRef = arrayOfNulls<UUID>(1)
        var theirs = ""
        var before = ""
        git.beforePush = {
            val r = s.runs.get(runRef[0]!!)!!
            before = gitIn(s.workspaces.runDir("alice", "demo-app", r.id), "rev-parse", "HEAD").trim()
            theirs = pushOutside(r.branch!!, file = "feature.txt", text = "from outside\n")
        }
        val run = start()
        runRef[0] = run.id
        val failed = await(run.id)
        assertEquals(RunStatus.FAILED, failed.status)
        assertEquals(FailureKind.STEP, failed.failureKind)
        assertEquals(FailedStep.PUSH, failed.failedStep)
        assertTrue(failed.error!!.contains("`${theirs.take(7)}`") && failed.error!!.contains("`feature.txt`"), failed.error)
        assertEquals(theirs, tip(failed.branch!!))
        // The worktree went back to the commit before the merge; the run's local branch (kept for a step retry) is there.
        val main = s.workspaces.mainDir("alice", "demo-app")
        assertEquals(before, gitIn(main, "rev-parse", "refs/heads/${failed.branch}").trim())
        assertFalse(onRemote(before, failed.branch!!), "nothing of the run was pushed over the outside commit")
    }
}
