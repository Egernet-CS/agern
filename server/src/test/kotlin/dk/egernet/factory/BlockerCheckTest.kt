package dk.egernet.factory

import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.sandbox.ExecResult
import dk.egernet.factory.sandbox.SandboxDefinitions
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** "Run in sandbox" for an escalation's blocker (docs/ARCHITECTURE.md §6 "Escalation blockers"), with the fake sandbox runtime. */
class BlockerCheckTest {
    private val world = TestWorld(twoFactor = false, sandbox = true)
    private val s = world.services
    private val alice = world.user("alice")
    private val rt = world.sandboxRuntime
    private val definition = "image: docker.io/library/debian:12\n"

    /** Released by a test to let a blocking `hang` command end. */
    private val gate = CountDownLatch(1)

    @AfterTest fun tearDown() {
        gate.countDown()
        world.close()
    }

    init {
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo it.")
                "builder" -> p.result("Built it.")
                "approver" -> p.result(null, buildJsonObject {
                    put("verdict", "ESCALATE"); put("summary", "Look at it."); put("headline", "Checks are needed.")
                    putJsonArray("blockers") {
                        addJsonObject { put("title", "A"); putJsonArray("commands") { add(JsonPrimitive("echo build ok")); add(JsonPrimitive("echo e2e ok")) } }
                        addJsonObject { put("title", "B"); put("decision", true) }
                        addJsonObject {
                            put("title", "C")
                            putJsonArray("commands") { add(JsonPrimitive("echo before")); add(JsonPrimitive("exit 3")); add(JsonPrimitive("echo never")) }
                        }
                        addJsonObject { put("title", "D"); putJsonArray("commands") { add(JsonPrimitive("hang")) } }
                    }
                })
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "ok"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
        rt.onExec = { _, cmd, _ ->
            when (cmd) {
                "exit 3" -> ExecResult(3, "failing\n", false, false, 7)
                "hang" -> { gate.await(20, TimeUnit.SECONDS); ExecResult(0, "late\n", false, false, 9) }
                else -> ExecResult(0, "ran: $cmd\n", false, false, 5)
            }
        }
        world.sandboxFile(definition)
        runBlocking { s.sandboxes.approve(world.user("root", admin = true), "demo-app", SandboxDefinitions.sha256(definition)) }
    }

    private fun needsHuman(): RunRecord {
        val run = runBlocking { s.orchestrator.start(alice, "demo-app", 1, null) }
        val r = world.awaitRun(run.id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN)
        assertEquals(RunStatus.NEEDS_HUMAN, r.status, r.error)
        assertEquals(0, s.sandboxes.inUse())
        return r
    }

    private fun code(block: suspend () -> Unit): Pair<Int, String> = assertFailsWith<ApiException> { runBlocking { block() } }.let { it.status.value to it.code }

    private fun check(run: RunRecord, n: Int) = s.runs.get(run.id)!!.escalation!!.blockers[n - 1].check

    private fun awaitCheckEnd(run: RunRecord, n: Int): BlockerCheckDto {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val c = check(run, n)
            if (c != null && c.state != BlockerCheckState.RUNNING && !s.orchestrator.checkRunning(run.id)) return c
            kotlin.check(System.currentTimeMillis() < deadline) { "check did not end: $c" }
            Thread.sleep(10)
        }
    }

    private fun awaitExec(command: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (rt.execs.none { it.second == command }) {
            kotlin.check(System.currentTimeMillis() < deadline) { "$command did not start" }
            Thread.sleep(10)
        }
    }

    private fun sandboxEvents(run: RunRecord): List<JsonObject> {
        val sid = s.runs.stages(run.id).last { it.role == "approver" }.sessionId!!
        return s.events.list(sid, 0, 10_000).filter { it.type == "system" }.mapNotNull { (it.payload as JsonObject)["sandbox"] as? JsonObject }
    }

    @Test
    fun `passing commands run in order in a fresh sandbox, are logged on the approver and leave nothing behind`() {
        val run = needsHuman()
        val started = runBlocking { s.factory.startRunBlockerCheck(alice, run.id, 1) }
        assertEquals(BlockerCheckState.RUNNING, started.escalation!!.blockers[0].check!!.state)
        val c = awaitCheckEnd(run, 1)
        assertEquals(BlockerCheckState.PASSED, c.state, c.message)
        assertEquals("alice", c.by)
        assertNotNull(c.endedAt)
        assertEquals(listOf("echo build ok", "echo e2e ok"), c.results.map { it.command })
        assertTrue(c.results.all { it.exitCode == 0 && !it.timedOut })
        assertEquals("ran: echo build ok\n", c.results[0].output)
        assertEquals(listOf("echo build ok", "echo e2e ok"), sandboxEvents(run).map { (it["command"] as JsonPrimitive).content })
        // Only a workspace run's approver gets the paragraph about the member's sandbox.
        val prompt = world.launcher.byRole("approver").single().spec.prompt!!
        assertTrue(!prompt.contains("only the target member is mounted"), prompt)
        assertTrue(prompt.contains("`git diff origin/main...HEAD`. You cannot edit files.\n\n"), prompt)
        assertEquals(0, s.sandboxes.inUse())
        assertTrue(rt.containers.keys.none { it.contains(run.id.toString()) }, rt.containers.toString())
        // A check never changes the blocker's state; the commands count on the run's sandbox.
        val after = s.runs.toDto(s.runs.get(run.id)!!)
        assertEquals(BlockerState.OPEN, after.escalation!!.blockers[0].state)
        assertTrue(after.sandbox!!.commands.isNotEmpty() || after.sandbox!!.commandCount > 0, after.sandbox.toString())
    }

    @Test
    fun `a failing command stops the sequence`() {
        val run = needsHuman()
        runBlocking { s.factory.startRunBlockerCheck(alice, run.id, 3) }
        val c = awaitCheckEnd(run, 3)
        assertEquals(BlockerCheckState.FAILED, c.state)
        assertEquals(listOf(0, 3), c.results.map { it.exitCode })
        assertTrue(rt.execs.none { it.second == "echo never" })
        assertEquals(0, s.sandboxes.inUse())
    }

    @Test
    fun `refusals - no commands, a check already running, talk during a check, then stop`() {
        val run = needsHuman()
        assertEquals(409 to "blocker_has_no_commands", code { s.factory.startRunBlockerCheck(alice, run.id, 2) })
        runBlocking { s.factory.startRunBlockerCheck(alice, run.id, 4) }
        awaitExec("hang")
        assertEquals(409 to "check_running", code { s.factory.startRunBlockerCheck(alice, run.id, 1) })
        assertEquals(409 to "check_running", code { s.factory.talkToRun(alice, run.id, "hello") })
        assertEquals(409 to "check_not_running", code { s.factory.stopRunBlockerCheck(alice, run.id, 1) })
        val stopped = runBlocking { s.factory.stopRunBlockerCheck(alice, run.id, 4) }.escalation!!.blockers[3].check!!
        assertEquals(BlockerCheckState.STOPPED, stopped.state)
        assertEquals("Stopped by alice", stopped.message)
        assertEquals(0, s.sandboxes.inUse())
    }

    @Test
    fun `an approval during a check ends it stopped and still merges`() {
        val run = needsHuman()
        runBlocking { s.factory.startRunBlockerCheck(alice, run.id, 4) }
        awaitExec("hang")
        val merged = runBlocking { s.orchestrator.approve(alice, run.id) }
        assertEquals(RunStatus.MERGED, merged.status, merged.error)
        val c = check(run, 4)!!
        assertEquals(BlockerCheckState.STOPPED, c.state)
        assertEquals("The run's sandbox was removed", c.message)
        assertEquals(0, s.sandboxes.inUse())
    }

    @Test
    fun `sandbox_unavailable when the run's decision is not approved`() {
        val run = needsHuman()
        s.runs.setSandbox(run.id, RunSandboxDto("unapproved", "It is not approved.", null, null))
        val e = assertFailsWith<ApiException> { runBlocking { s.factory.startRunBlockerCheck(alice, run.id, 1) } }
        assertEquals("sandbox_unavailable", e.code)
        assertEquals("This run has no sandbox: It is not approved.", e.message)
    }

    @Test
    fun `a restart stops checks that were running`() {
        val run = needsHuman()
        val esc = s.runs.get(run.id)!!.escalation!!
        val running = BlockerCheckDto(BlockerCheckState.RUNNING, "alice", "2026-01-01T00:00:00Z")
        s.runs.setEscalation(run.id, esc.copy(blockers = esc.blockers.mapIndexed { i, b -> if (i == 0) b.copy(check = running) else b }))
        s.runs.recoverConversationsAfterRestart()
        val c = check(run, 1)!!
        assertEquals(BlockerCheckState.STOPPED, c.state)
        assertEquals("The server restarted", c.message)
        assertNotNull(c.endedAt)
    }
}
