package dk.egernet.factory

import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.sandbox.ExecResult
import dk.egernet.factory.sandbox.SandboxDefinitions
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Run in sandbox" for a workspace run's blocker (docs/ARCHITECTURE.md §6 "Workspace runs", "Escalation blockers"):
 * the commands run in the target member's root, and the approver is told to write them that way.
 */
class WorkspaceBlockerCheckTest {
    private val world = TestWorld(twoFactor = false, sandbox = true)
    private val s = world.services
    private val alice = world.user("alice")
    private val rt = world.sandboxRuntime
    private val ws = "demo-workspace"
    private val definition = "image: docker.io/library/debian:12\n"
    private val commands = listOf("./scripts/build.sh", "python3 scripts/tool.py changes . HEAD 20")

    @AfterTest fun tearDown() = world.close()

    init {
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo it.")
                "builder" -> p.result("Built it.")
                "approver" -> p.result(null, buildJsonObject {
                    put("verdict", "ESCALATE"); put("summary", "Look at it."); put("headline", "Checks are needed.")
                    putJsonArray("blockers") {
                        addJsonObject {
                            put("title", "Build script")
                            put("resolve", "Run the build; inspect `git -C app diff origin/dev...HEAD -- scripts/build.sh`.")
                            putJsonArray("commands") { commands.forEach { add(JsonPrimitive(it)) } }
                        }
                    }
                })
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "ok"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
        rt.onExec = { _, cmd, _ -> ExecResult(0, "ran: $cmd\n", false, false, 5) }
        world.sandboxFile(definition, repo = "demo-ws-app")
        runBlocking { s.sandboxes.approve(world.user("root", admin = true), "demo-ws-app", SandboxDefinitions.sha256(definition)) }
    }

    private fun needsHuman(): RunRecord {
        val run = runBlocking { s.orchestrator.start(alice, ws, 1, null) }
        val r = world.awaitRun(run.id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN)
        assertEquals(RunStatus.NEEDS_HUMAN, r.status, r.error)
        assertEquals("approved", s.runs.toDto(r).sandbox?.state, s.runs.toDto(r).sandbox.toString())
        assertEquals(0, s.sandboxes.inUse())
        return r
    }

    private fun awaitCheckEnd(run: RunRecord, n: Int): BlockerCheckDto {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val c = s.runs.get(run.id)!!.escalation!!.blockers[n - 1].check
            if (c != null && c.state != BlockerCheckState.RUNNING && !s.orchestrator.checkRunning(run.id)) return c
            kotlin.check(System.currentTimeMillis() < deadline) { "check did not end: $c" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `a workspace run's blocker commands run unchanged in the member's sandbox`() {
        val run = needsHuman()
        assertEquals(commands, s.runs.get(run.id)!!.escalation!!.blockers[0].commands)
        val startedBefore = rt.started.size
        val execsBefore = rt.execs.size
        runBlocking { s.factory.startRunBlockerCheck(alice, run.id, 1) }
        val c = awaitCheckEnd(run, 1)
        assertEquals(BlockerCheckState.PASSED, c.state, c.message)
        assertEquals(commands, c.results.map { it.command })
        assertEquals(commands, rt.execs.drop(execsBefore).map { it.second })

        val container = rt.started.drop(startedBefore).single { c2 -> c2.mounts.any { it.target == "/workspace" } }
        val workspace = container.mounts.single { it.target == "/workspace" }
        val root = s.workspaces.runDir("alice", ws, run.id).toString()
        assertTrue(workspace.source.endsWith("/runs/${run.id}/app"), workspace.source)
        assertEquals("$root/app", workspace.source)
        assertTrue(container.mounts.none { it.target == "/workspace" && it.source == root }, container.mounts.toString())
        assertEquals(0, s.sandboxes.inUse())
    }

    @Test
    fun `the approver of a workspace run is told where blocker commands run`() {
        val run = needsHuman()
        val prompt = world.launcher.byRole("approver").single().spec.prompt!!
        assertTrue(prompt.contains("only the target member is mounted"), prompt)
        assertTrue(prompt.contains("`/workspace` there is the root of `app`"), prompt)
        assertTrue(prompt.contains("no `cd app`, no `git -C app`, no `app/` path prefix"), prompt)
        assertTrue(prompt.contains("git does not work in the sandbox: never put a git command in `commands`"), prompt)
        assertTrue(prompt.contains("name it in `resolve` instead (e.g. `git -C app diff origin/dev...HEAD -- <path>`"), prompt)
        // Directly after the inspection line, before the blank line that precedes the issue.
        assertTrue(
            prompt.contains("`git -C app diff origin/dev...HEAD`. You cannot edit files.\nBlocker `commands` do not run here"),
            prompt,
        )
        assertTrue(prompt.contains("in their own checkout).\n\n"), prompt)
        assertEquals(RunStatus.NEEDS_HUMAN, s.runs.get(run.id)!!.status)
    }
}
