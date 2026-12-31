package dk.egernet.factory

import dk.egernet.factory.agent.AgentIdentity
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.github.ClaudeCredential
import dk.egernet.factory.github.GhBranchRules
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.runner.WorkPaths
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an agent can have done on GitHub through its tools (docs/ARCHITECTURE.md §7 "Branches of a chat"), with real git and a remote over HTTP. */
class AgentGitTest {
    private val remote = GitRemote("fake-alice")
    private val runner = LocalRunner()
    private val tmp: Path = Files.createTempDirectory("agern-agent-git")
    private val world = TestWorld(
        gitOps = CliGitOps(System.getenv("PATH"), remote.url, trees = runner.trees, org = "test-org", originsFile = tmp.resolve("origins.json")), runner = runner.client,
    )
    private val s = world.services
    private val alice = world.user("alice")
    private val bob = world.user("bob")
    private val main = WorkPaths.ROOT.resolve("alice/demo-app/main")
    private val first = remote.commit("test-org/demo-app", mapOf("README.md" to "# demo\n"))
    private val chat = session()

    init {
        world.github.cloneUrls["demo-app"] = "${remote.url}/test-org/demo-app.git"
        val id = AgentIdentity("alice", "Alice", "alice", "fake-alice", ClaudeCredential("oauth_token", "x"))
        val ws = dk.egernet.factory.agent.Workspaces(world.cfg, s.git, world.github, runner.trees)
        ws.ensureMain(id, "demo-app", "main")
    }

    @AfterTest fun tearDown() { world.close(); runner.close(); remote.close(); tmp.toFile().deleteRecursively() }

    private fun session(owner: UUID = alice.id): McpGrant =
        McpGrant(s.sessions.create("demo-app", "chat", "opus", "idle", owner, null).id, owner, "demo-app", null, McpRegistry.CHAT_TOOLS)

    /** The tool's answer, and whether it is an error. */
    private fun call(tool: String, vararg args: Pair<String, Any>, grant: McpGrant = chat): Pair<Boolean, String> {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", tool)
                put("arguments", buildJsonObject { args.forEach { (k, v) -> if (v is Int) put(k, v) else put(k, v.toString()) } })
            })
        }
        val r = AppJson.parseToJsonElement(runBlocking { s.mcp.handle(grant, body.toString()) }.second!!).jsonObject["result"]!!.jsonObject
        val text = r["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertFalse("fake-alice" in text || dk.egernet.factory.runner.BrokerScripts.basic("fake-alice") in text, "no answer has the token: $text")
        return (r["isError"]?.jsonPrimitive?.booleanOrNull == true) to text
    }
    private fun refused(part: String, tool: String, vararg args: Pair<String, Any>, grant: McpGrant = chat) {
        val (error, text) = call(tool, *args, grant = grant)
        assertTrue(error, text)
        assertContains(text, part)
    }
    private fun ok(tool: String, vararg args: Pair<String, Any>, grant: McpGrant = chat): String = call(tool, *args, grant = grant).let { (e, t) -> assertFalse(e, t); t }
    private fun sh(script: String) = runner.sh(main, script)
    private fun commit(file: String, text: String = "x"): String { sh("mkdir -p \"$(dirname '$file')\"; printf '%s\\n' '$text' >'$file'; git add -A; git commit -qm 'Change'"); return sh("git rev-parse HEAD") }
    private fun tip(branch: String) = runCatching { remote.tip("test-org/demo-app", branch) }.getOrNull()
    private fun waiting() = runBlocking { s.confirmations.list(alice) }.filter { it.status == ConfirmationStatus.PENDING }
    private fun diff() = runBlocking { s.confirmations.diff(alice, UUID.fromString(waiting().single().id)) }
    private fun confirm() = runBlocking { s.confirmations.confirm(alice, UUID.fromString(waiting().single().id)) }

    @Test
    fun `a chat's branch is pushed, continued and opened as a pull request, also from another chat of the same user`() {
        sh("git switch -qc fix/one")
        val a = commit("a.txt")
        assertContains(ok("factory_push_branch"), a)
        assertEquals(a, tip("fix/one"))
        refused("Nothing to push", "factory_push_branch")
        world.github.branches.getOrPut("demo-app") { mutableSetOf() } += "fix/one"
        assertContains(ok("factory_open_pull", "title" to "One", "body" to "Fixes it"), "from `fix/one` into `main`")
        assertContains(ok("factory_open_pull", "title" to "One", "body" to "Fixes it"), "already open")
        val b = commit("b.txt")
        ok("factory_push_branch", grant = session())
        assertEquals(b, tip("fix/one"))
        // Somebody else's commits on it are never overwritten; fetched and merged they can go on.
        val outside = remote.commit("test-org/demo-app", mapOf("c.txt" to "c\n"), "fix/one")
        commit("d.txt")
        refused("nothing is ever forced", "factory_push_branch")
        assertEquals(outside, tip("fix/one"))
        assertContains(ok("factory_fetch", "branch" to "fix/one"), outside)
        sh("git merge -q --no-edit origin/fix/one")
        ok("factory_push_branch")
        assertEquals(sh("git rev-parse HEAD"), tip("fix/one"))
    }

    @Test
    fun `no other branch, tag or repository can be reached`() {
        commit("a.txt")
        refused("is a base branch", "factory_push_branch")
        for (b in listOf("release/1.0", "factory/1-x", "Factory/1-x")) { sh("git switch -qc $b"); refused("belong to Agern", "factory_push_branch"); sh("git switch -q main; git branch -qD $b") }
        remote.commit("test-org/demo-app", mapOf("x.txt" to "x\n"), "feature/theirs")
        val theirs = tip("feature/theirs")
        sh("git switch -qc feature/theirs")
        refused("exists on GitHub", "factory_push_branch")
        assertEquals(theirs, tip("feature/theirs"))
        sh("git tag v1; git checkout -q v1")
        refused("detached HEAD", "factory_push_branch")
        // What the repository in the container says about its remote does not matter.
        sh("git switch -qc mine; git remote set-url origin ${remote.url}/other/repo.git; git config remote.origin.push '+HEAD:refs/heads/main'; git config push.followTags true")
        world.github.setRules("demo-app", "mine", GhBranchRules(requiredApprovals = 1))
        refused("rules protect", "factory_push_branch")
        world.github.setRules("demo-app", "mine", null)
        ok("factory_push_branch")
        assertEquals(first, tip("main"))
        assertEquals(setOf("main", "feature/theirs", "mine"), remote.git("test-org/demo-app", "for-each-ref", "--format=%(refname:short)").lines().toSet())
        assertTrue(remote.seen.none { "/other/" in it.path })
        refused("no member checked out", "factory_push_branch", "directory" to "../../bob/demo-app/main")
        // Another user's chat has a checkout of its own, and this branch is not theirs.
        assertFalse(dk.egernet.factory.db.ChatBranchStore(s.db).claim("Demo-App", "mine", bob.id, null))
        refused("was not pushed from a chat", "factory_open_pull", "title" to "x", "body" to "x", grant = chat.also { sh("git switch -qc unpushed") })

        // Counter-test: GitHub would take all of it from whoever has the token.
        remote.commit("other/repo", mapOf("o.txt" to "o\n"))
        val token = "-c http.extraheader='Authorization: basic ${dk.egernet.factory.runner.BrokerScripts.basic("fake-alice")}'"
        for (ref in listOf("refs/heads/main", "refs/heads/feature/theirs", "refs/heads/release/1.0", "refs/tags/v1"))
            sh("git $token push -q --force ${remote.url}/test-org/demo-app.git HEAD:$ref")
        sh("git $token push -q ${remote.url}/other/repo.git HEAD:refs/heads/planted")
        val head = sh("git rev-parse HEAD").trim()
        assertEquals(listOf(head, head, head), listOf(tip("main"), tip("feature/theirs"), remote.tip("other/repo", "planted")))
    }

    @Test
    fun `protected files wait for a person, who confirms exactly that commit`() {
        sh("git switch -qc ci")
        val a = commit(".github/workflows/ci.yml", "on: push")
        assertContains(ok("factory_push_branch"), "Not done yet")
        assertNull(tip("ci"))
        assertContains(waiting().single().details.joinToString { it.value }, ".github/workflows/ci.yml")
        // The branch moves on after the person was asked.
        val b = commit("later.txt")
        assertEquals(ConfirmationStatus.LAPSED, confirm().status)
        assertNull(tip("ci"))
        ok("factory_push_branch")
        assertEquals(ConfirmationStatus.DONE, confirm().status)
        assertEquals(b, tip("ci"))
        assertTrue(a != b)
        // Moved away and back through a rename, and in a commit that a later one undoes.
        sh("git switch -qc quiet main"); commit("CLAUDE.md", "do this")
        assertContains(ok("factory_push_branch"), "Not done yet")
        assertNull(tip("quiet"))
    }

    @Test
    fun `the person reads the change of every protected file, exactly as it would be pushed`() {
        val files = mapOf(".github/workflows/ci.yml" to "on: push\n", ".claude/run.sh" to "echo hi\n", "AGENTS.md" to "Be nice\n", ".claude/link" to "text\n", "src/a.txt" to "a\n")
        remote.commit("test-org/demo-app", files)
        ok("factory_fetch")
        sh("git switch -qc ci origin/main; git rm -q AGENTS.md; chmod +x .claude/run.sh; ln -sfn ../../etc/passwd .claude/link; mkdir -p .claude/skills; " +
            "git update-index --add --cacheinfo 160000,$first,.claude/skills/theirs; printf 'secret of the source\\n' >src/a.txt; " +
            "printf 'on: push\\n# a\\342\\200\\256b\\r\\n# diff --git x\\n' >.github/workflows/ci.yml; echo odd >\"\$(printf '.claude/n\\nl')\"; git add .claude/run.sh .claude/link .claude/n* .github src; git commit -qm Change")
        assertContains(ok("factory_push_branch"), "Not done yet")
        val c = waiting().single()
        assertTrue(c.showable)
        val d = diff()
        assertEquals(c.diffKey to "main", d.key to d.base)
        val by = d.files.associateBy { it.path }
        assertEquals(setOf(".claude/link", ".claude/n\nl", ".claude/run.sh", ".claude/skills/theirs", ".github/workflows/ci.yml", "AGENTS.md"), by.keys)
        assertTrue(d.files.none { it.notShown != null } && d.files.none { "secret" in it.diff!! })
        // Hidden characters arrive as they are, for the page to write out; a carriage return is written out here.
        assertContains(by.getValue(".github/workflows/ci.yml").diff!!, "\n on: push\n+# a\u202Eb⟨U+000D⟩\n+# diff --git x\n")
        assertContains(by.getValue(".claude/n\nl").diff!!, "+odd\n")
        assertEquals("deleted", by.getValue("AGENTS.md").change)
        assertContains(by.getValue("AGENTS.md").diff!!, "\n-Be nice\n")
        assertEquals(listOf("It was an ordinary file and becomes an executable file."), by.getValue(".claude/run.sh").notes)
        val link = by.getValue(".claude/link")
        assertContains(link.notes.joinToString(" "), "becomes a symbolic link. The difference shows where the link points")
        assertContains(link.diff!!, "-text\n"); assertContains(link.diff!!, "+../../etc/passwd")
        assertContains(by.getValue(".claude/skills/theirs").notes.joinToString(" "), "Only the commit the submodule points to is shown")
        assertContains(by.getValue(".claude/skills/theirs").diff!!, "+Subproject commit $first")
        // Nobody else reads it, and nobody once it is decided.
        assertEquals("not_found", assertFailsWith<ApiException> { runBlocking { s.confirmations.diff(bob, UUID.fromString(c.id)) } }.code)
        assertEquals(ConfirmationStatus.DONE, confirm().status)
        assertEquals("not_found", assertFailsWith<ApiException> { runBlocking { s.confirmations.diff(alice, UUID.fromString(c.id)) } }.code)
        runBlocking { s.confirmations.list(alice) }
        assertEquals(0, s.db.queryOne("SELECT count(*) AS n FROM confirmation_diffs") { it.getInt("n") })
    }

    @Test
    fun `what cannot be shown is said, and cannot be confirmed`() {
        sh("git switch -qc big; mkdir -p .claude; printf 'a\\000b\\n' >.claude/logo; printf 'a\\377b\\n' >.claude/latin; echo fine >.claude/ok; seq 1 100000 >.claude/large; git add -A; git commit -qm Change")
        assertContains(ok("factory_push_branch"), "cannot be confirmed as it is, because Agern cannot show the person the change of `.claude/large`, `.claude/latin`, `.claude/logo`")
        val c = waiting().single()
        assertFalse(c.showable)
        val by = diff().files.associateBy { it.path }
        assertEquals("the difference is too large", by.getValue(".claude/large").notShown)
        for (f in listOf(".claude/logo", ".claude/latin")) assertContains(by.getValue(f).notShown!!, "binary")
        assertTrue(by.values.all { (it.diff == null) == (it.notShown != null) })
        assertContains(by.getValue(".claude/ok").diff!!, "+fine\n")
        assertEquals("confirmation_not_shown", assertFailsWith<ApiException> { confirm() }.code)
        assertNull(tip("big"))
        assertEquals(ConfirmationStatus.DECLINED, runBlocking { s.confirmations.decline(alice, UUID.fromString(c.id)) }.status)
    }

    @Test
    fun `a confirmation ends when main's version of a file the person compared with changes`() {
        val old = tightened()
        sh("git switch -qc late $old")
        val a = commit("a.txt")
        ok("factory_push_branch")
        // Seen from main now: what the branch would bring back.
        diff().files.single().let {
            assertEquals("outdated", it.change)
            assertContains(it.diff!!, "-on: workflow_dispatch\n+on: push\n")
        }
        remote.commit("test-org/demo-app", mapOf(".github/workflows/ci.yml" to "on: workflow_call\n"))
        assertEquals(ConfirmationStatus.LAPSED, confirm().status)
        assertNull(tip("late"))
        ok("factory_push_branch")
        assertEquals(ConfirmationStatus.DONE, confirm().status)
        assertEquals(a, tip("late"))
        // Changed by the branch, but main has the same by now.
        ok("factory_fetch"); sh("git switch -qc same origin/main"); commit(".github/workflows/x.yml", "on: push")
        remote.commit("test-org/demo-app", mapOf(".github/workflows/x.yml" to "on: push\n"))
        ok("factory_push_branch")
        assertEquals("same" to null, diff().files.single().let { it.change to it.diff })
    }

    @Test
    fun `no request keeps the commits the server took for it`() {
        val refs = { runner.sh(WorkPaths.broker("alice", "demo-app"), "git for-each-ref refs/agern/in") }
        sh("git switch -qc ci"); commit("CLAUDE.md", "do this")
        ok("factory_push_branch")
        assertEquals("", refs())
        assertEquals(ConfirmationStatus.DONE, confirm().status)
        assertEquals("", refs())
    }

    /** main gets a stricter workflow, a new one and an ordinary file; answers the commit before that. */
    private fun tightened(): String {
        val old = remote.commit("test-org/demo-app", mapOf(".github/workflows/ci.yml" to "on: push\n", ".github/workflows/gone.yml" to "on: push\n", ".github/actions/a/action.yml" to "name: a\n"))
        remote.commit("test-org/demo-app", mapOf(".github/workflows/ci.yml" to "on: workflow_dispatch\n", ".github/workflows/new.yml" to "on: push\n", "README.md" to "# new\n"))
        ok("factory_fetch")
        return old
    }

    @Test
    fun `an outdated workflow from an old commit of main waits for a person, on every push`() {
        val old = tightened()
        sh("git switch -qc late $old")
        val a = commit("a.txt")
        assertContains(ok("factory_push_branch"), "Not done yet")
        assertNull(tip("late"))
        val c = waiting().single()
        // Neither the unchanged files nor the workflow the branch lacks are listed.
        assertEquals(".github/workflows/ci.yml", c.details.single { it.label == "Not changed here, but different from main now" }.value)
        assertTrue(c.details.none { it.label == "Protected files" })
        assertContains(c.warnings.single(), "not up to date with main")
        assertEquals(ConfirmationStatus.DONE, confirm().status)
        assertEquals(a, tip("late"))
        // GitHub has that version on the branch now; the next push asks again, and tells it from what the branch changes.
        commit(".github/workflows/own.yml", "on: push")
        assertContains(ok("factory_push_branch"), "Not done yet")
        assertEquals(".github/workflows/own.yml", waiting().single().details.single { it.label == "Protected files" }.value)
        assertEquals(2, waiting().single().warnings.size)
        // Another file becomes outdated while the person is asked: that is not what was confirmed.
        remote.commit("test-org/demo-app", mapOf(".github/actions/a/action.yml" to "name: b\n"))
        assertEquals(ConfirmationStatus.LAPSED, confirm().status)
        assertEquals(a, tip("late"))
    }

    @Test
    fun `a branch with main's current workflows is pushed at once, also when it is behind on other files`() {
        tightened()
        sh("git switch -qc fresh origin/main")
        val a = commit("a.txt")
        assertContains(ok("factory_push_branch"), a)
        remote.commit("test-org/demo-app", mapOf("README.md" to "# newer\n", "b.txt" to "b\n"))
        val b = commit("c.txt")
        assertContains(ok("factory_push_branch"), b)
        sh("git switch -qc behind $a")
        val c = commit("d.txt")
        assertContains(ok("factory_push_branch"), c)
        assertEquals(listOf(b, c), listOf(tip("fresh"), tip("behind")))
        assertTrue(waiting().isEmpty())
    }

    @Test
    fun `an agent's git names nothing that the server's git would follow`() {
        sh("git switch -qc evil")
        val a = commit("a.txt")
        sh("printf '#!/bin/sh\\ntouch \"${tmp}/ran\"\\n' >.git/hooks/pre-push; chmod +x .git/hooks/pre-push; " +
            "git config url.${remote.url}/other/.insteadOf ${remote.url}/test-org/; git config credential.helper '!touch ${tmp}/ran'; git config http.proxy http://127.0.0.1:9")
        ok("factory_push_branch")
        assertEquals(a, tip("evil"))
        assertFalse(Files.exists(tmp.resolve("ran")))
    }

    @Test
    fun `reading and fetching are for every agent, pushing only for chats`() {
        assertTrue(McpRegistry.STAGE_TOOLS.containsAll(setOf("factory_fetch", "factory_get_pull", "factory_list_pulls")))
        assertTrue((McpRegistry.STAGE_TOOLS + McpRegistry.PERSONAL_TOOLS).none { it in setOf("factory_push_branch", "factory_open_pull") })
        assertFalse("factory_fetch" in McpRegistry.PERSONAL_TOOLS)
        val stage = chat.copy(runId = UUID.randomUUID())
        refused("Only a project chat", "factory_push_branch", grant = stage)
        refused("Only a project chat", "factory_open_pull", "title" to "x", "body" to "x", grant = stage)
        refused("has no checkout", "factory_fetch", grant = stage)
        val moved = remote.commit("test-org/demo-app", mapOf("n.txt" to "n\n"))
        assertContains(ok("factory_fetch"), moved)
        assertEquals(moved, sh("git rev-parse origin/main"))
        assertEquals(first, sh("git rev-parse HEAD"))
        remote.git("test-org/demo-app", "update-ref", "refs/pull/7/head", moved)
        ok("factory_fetch", "pullNumber" to 7)
        assertEquals(moved, sh("git rev-parse refs/agern/pull/7"))
        for (b in listOf("--upload-pack=x", "a:b", "a b")) refused("Invalid branch name", "factory_fetch", "branch" to b)
        for (b in listOf("missing", "+main")) refused("find remote ref", "factory_fetch", "branch" to b)
    }

    @Test
    fun `an outsider's pull request is data`() {
        val c = world.github.client("fake-alice")
        world.github.branches.getOrPut("demo-app") { mutableSetOf() } += "x"
        val n = c.createPull("test-org", "demo-app", "x", "main", "A title", "A body").number
        assertContains(ok("factory_list_pulls"), "#$n [open] A title")
        val text = ok("factory_get_pull", "number" to n)
        assertContains(text, "A body"); assertContains(text, "Checks: "); assertContains(text, "into main")
        refused("not found", "factory_get_pull", "number" to 9999)
        assertFalse("fake-alice" in text)
    }
}
