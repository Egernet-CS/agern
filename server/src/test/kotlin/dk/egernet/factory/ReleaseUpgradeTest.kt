package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A building release stops between two issues for an automatic upgrade, survives the restart into the new version and
 * continues; a failed upgrade leaves it paused for a person (docs/ARCHITECTURE.md §9 "Automatic upgrades").
 */
class ReleaseUpgradeTest {
    private val clock = MutableClock(Instant.now())
    private val world = TestWorld(twoFactor = false, clock = clock)
    private val s = world.services
    private val alice = world.user("alice")
    private val extraServices = CopyOnWriteArrayList<Services>()

    @AfterTest fun tearDown() {
        gates.keys.forEach { gates[it] = true }
        extraServices.forEach { it.stop() }
        runBlocking {
            for (svc in extraServices) withTimeoutOrNull(10_000) { svc.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        }
        world.close()
    }

    /** `gate` issues: the builder waits until its gate opens; everything else builds and passes at once. */
    private val behaviour = ConcurrentHashMap<String, String>()
    private val gates = ConcurrentHashMap<String, Boolean>()

    init {
        world.launcher.stage = { p ->
            val title = Regex("Issue #\\d+: (.+)").find(p.spec.prompt ?: "")?.groupValues?.get(1)?.trim() ?: ""
            val role = p.spec.kind
            when {
                role == "builder" && behaviour[title] == "gate" -> {
                    p.init()
                    while (!p.killed && gates[title] != true) Thread.sleep(10)
                    if (!p.killed) { p.result("Built it."); p.exit(0) }
                }
                role == "spec-writer" -> { p.init(); p.result("## Spec\nDo the thing."); p.exit(0) }
                role == "builder" -> { p.init(); p.result("Built it."); p.exit(0) }
                role == "approver" -> {
                    p.init()
                    p.result(null, kotlinx.serialization.json.buildJsonObject { put("verdict", kotlinx.serialization.json.JsonPrimitive("APPROVE")); put("summary", kotlinx.serialization.json.JsonPrimitive("ok")) })
                    p.exit(0)
                }
                else -> {
                    p.init()
                    p.result(null, kotlinx.serialization.json.buildJsonObject {
                        put("verdict", kotlinx.serialization.json.JsonPrimitive("PASS")); put("summary", kotlinx.serialization.json.JsonPrimitive("fine"))
                        put("findings", kotlinx.serialization.json.JsonArray(emptyList()))
                    })
                    p.exit(0)
                }
            }
        }
    }

    private fun issue(title: String, b: String = "ok"): Int {
        behaviour[title] = b
        return world.github.addIssue("demo-app", title, "body").number
    }

    private fun release(name: String, issues: List<Int>): ReleaseRecord = runBlocking {
        val r = s.releases.create(alice, "demo-app", name, "")
        s.releases.assign(alice, "demo-app", issues, r.id)
        s.releaseStore.get(r.id)!!
    }

    private fun start(id: UUID) = runBlocking { s.releases.start(alice, id) }

    private fun awaitRelease(id: UUID, what: String, services: Services = s, cond: (ReleaseRecord) -> Boolean): ReleaseRecord = runBlocking {
        withTimeout(15_000) {
            while (true) {
                val r = services.releaseStore.get(id)!!
                if (cond(r)) return@withTimeout r
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE") error(what)
        }
    }

    private fun ReleaseRecord.issue(n: Int) = issues.single { it.number == n }
    private fun awaitStates(id: UUID, vararg states: Pair<Int, String>, services: Services = s) =
        awaitRelease(id, "states ${states.toList()}", services) { r -> states.all { (n, st) -> r.issue(n).state == st } }

    private fun awaitBuilder(title: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (world.launcher.byRole("builder").none { (it.spec.prompt ?: "").contains(title) && !it.killed }) {
            check(System.currentTimeMillis() < deadline) { "no builder for $title" }
            Thread.sleep(10)
        }
    }

    private fun report(event: String, version: String? = null, message: String? = null, gate: UpgradeGate = s.upgradeGate) =
        gate.report(UpgradeReportReq(event, version, "stable", message))

    private fun accepted(event: String, version: String? = null, message: String? = null) =
        report(event, version, message)["accepted"]!!.jsonPrimitive.boolean

    /**
     * A release of two issues whose first issue is running when version 9.9.9 is reported; after it merges the release
     * waits for the upgrade. Returns the release, the two issue numbers and the first issue's run.
     */
    private fun pausedForUpgrade(name: String): Pair<ReleaseRecord, Triple<Int, Int, UUID>> {
        val a = issue("$name one", "gate")
        val b = issue("$name two")
        val r = release(name, listOf(a, b))
        start(r.id)
        val running = awaitStates(r.id, a to "running")
        awaitBuilder("$name one")
        assertTrue(accepted("available", "9.9.9"))
        gates["$name one"] = true
        val paused = awaitRelease(r.id, "paused for the upgrade") { it.status == ReleaseStatus.PAUSED }
        return paused to Triple(a, b, running.issue(a).runId!!)
    }

    private fun secondServices(version: String = s.upgradeGate.runningVersion): Services {
        val s2 = Services(world.cfg, s.db, world.github, world.git, world.launcher, clock = clock, runningVersion = version)
        extraServices += s2
        s2.orchestrator.checksSettleSeconds = 0
        return s2
    }

    // ------------------------------------------------------------ the restart in the gap

    @Test
    fun `a release pauses between two issues, survives the restart into the new version and continues`() {
        val (paused, numbers) = pausedForUpgrade("up")
        val (a, b, firstRun) = numbers
        assertEquals(PauseReason.UPGRADE, paused.pauseReason)
        assertEquals("Waiting for Agern to upgrade to version 9.9.9.", paused.pauseNote)
        val wait = Duration.between(clock.instant(), paused.resumeAt!!)
        assertTrue(wait > Duration.ofMinutes(19) && wait <= Duration.ofMinutes(20), wait.toString())
        assertEquals("merged", paused.issue(a).state)
        assertEquals("waiting", paused.issue(b).state)
        assertNull(paused.issue(b).runId)
        // Idle for the upgrade service, and asked to come now.
        assertEquals(0, s.runs.countInProgress())
        assertTrue(Files.exists(world.cfg.dataDir.resolve("upgrade-request")))
        val status = s.upgradeGate.status()
        assertEquals("available", status.state)
        assertEquals(listOf("up"), status.pausedReleases.map { it.name })
        assertEquals("the upgrade service to install it; release up of demo-app is paused for it", status.waitingFor)

        assertTrue(accepted("installing", "9.9.9"))
        val installing = s.releaseStore.get(paused.id)!!
        assertNull(installing.resumeAt)
        assertEquals(UpgradeGate.installingNote("9.9.9"), installing.pauseNote)
        assertEquals("installing", s.upgradeGate.status().state)

        s.stop()
        val s2 = secondServices("9.9.9")
        s2.start()
        val done = awaitStates(paused.id, a to "merged", b to "merged", services = s2)
        assertEquals(firstRun, done.issue(a).runId)
        val after = s2.upgradeGate.status()
        assertNull(after.availableVersion)
        assertNull(after.installingVersion)
        assertNull(after.failure)
        assertTrue(after.pausedReleases.isEmpty())
    }

    @Test
    fun `a restart into the old version leaves the release paused until someone resumes it`() {
        val (paused, numbers) = pausedForUpgrade("fail")
        val (a, b, _) = numbers
        assertTrue(accepted("installing", "9.9.9"))
        s.stop()
        val s2 = secondServices()
        s2.start()
        Thread.sleep(300)
        val r = s2.releaseStore.get(paused.id)!!
        assertEquals(ReleaseStatus.PAUSED, r.status)
        assertEquals(PauseReason.UPGRADE, r.pauseReason)
        assertNull(r.resumeAt)
        assertTrue(r.pauseNote!!.contains("failed"), r.pauseNote)
        assertTrue(r.pauseNote!!.contains(UpgradeGate.RESTART_FAILURE), r.pauseNote)
        assertEquals("waiting", r.issue(b).state)
        assertNull(r.issue(b).runId)
        assertEquals(0, s2.runs.countInProgress())
        assertEquals("9.9.9", s2.upgradeGate.status().failure?.version)

        runBlocking { s2.releases.resume(alice, paused.id) }
        awaitStates(paused.id, a to "merged", b to "merged", services = s2)
    }

    @Test
    fun `a reported failure leaves the release paused, and resuming it builds without waiting for that version`() {
        val (paused, numbers) = pausedForUpgrade("rep")
        val (a, b, _) = numbers
        assertTrue(accepted("installing", "9.9.9"))
        assertTrue(accepted("failed", "9.9.9", "apt said \"no\"\nat all"))
        val r = s.releaseStore.get(paused.id)!!
        assertEquals(ReleaseStatus.PAUSED, r.status)
        assertNull(r.resumeAt)
        assertEquals(
            "The upgrade to version 9.9.9 failed: apt said no at all. Agern still runs version ${s.upgradeGate.runningVersion}. " +
                "Resume the release when you are ready.",
            r.pauseNote,
        )
        assertEquals("waiting", r.issue(b).state)
        // New work may start again.
        assertNull(s.upgradeGate.status().installingVersion)

        runBlocking { s.releases.resume(alice, paused.id) }
        awaitStates(paused.id, a to "merged", b to "merged")
    }

    @Test
    fun `an install that does not finish within 30 minutes counts as failed`() {
        val (paused, _) = pausedForUpgrade("slow")
        assertTrue(accepted("installing", "9.9.9"))
        clock.now = clock.now.plus(Duration.ofMinutes(29))
        s.upgradeGate.checkInstallTimeout()
        assertEquals("installing", s.upgradeGate.status().state)
        clock.now = clock.now.plus(Duration.ofMinutes(2))
        s.upgradeGate.checkInstallTimeout()
        val r = s.releaseStore.get(paused.id)!!
        assertEquals(ReleaseStatus.PAUSED, r.status)
        assertNull(r.resumeAt)
        assertTrue(r.pauseNote!!.contains("failed: it did not finish within 30 minutes."), r.pauseNote)
        assertEquals("it did not finish within 30 minutes.", s.upgradeGate.status().failure?.message)
    }

    @Test
    fun `when the wait runs out the release continues although the version is still available`() {
        val (paused, numbers) = pausedForUpgrade("late")
        val (a, b, _) = numbers
        runBlocking { s.releaseBuilder.resumeDue(paused.resumeAt!!.plusSeconds(1)) }
        awaitStates(paused.id, a to "merged", b to "merged")
        assertEquals("available", s.upgradeGate.status().state)
    }

    // ------------------------------------------------------------ no pause

    /** The release builds both issues without ever pausing. */
    private fun buildsThrough(name: String) {
        val a = issue("$name one")
        val b = issue("$name two")
        val r = release(name, listOf(a, b))
        start(r.id)
        val done = awaitRelease(r.id, "ready") { it.status == ReleaseStatus.READY || it.status == ReleaseStatus.PAUSED }
        assertEquals(ReleaseStatus.READY, done.status, done.pauseNote)
        assertEquals(listOf("merged", "merged"), done.issues.map { it.state })
    }

    @Test
    fun `another run in progress keeps the release going`() {
        s.runs.createIfNoActive("private-lab", 1, "Elsewhere", "task", 2, alice.id, null)!!
        assertTrue(accepted("available", "9.9.9"))
        buildsThrough("busy")
    }

    @Test
    fun `a stale report keeps the release going`() {
        val now = clock.now
        clock.now = now.minus(Duration.ofMinutes(46))
        assertTrue(accepted("available", "9.9.9"))
        clock.now = now
        assertEquals("unknown", s.upgradeGate.status().state)
        buildsThrough("stale")
    }

    @Test
    fun `the running version is not waited for`() {
        assertTrue(accepted("available", s.upgradeGate.runningVersion))
        assertEquals("none", s.upgradeGate.status().state)
        buildsThrough("same")
    }

    @Test
    fun `a version that failed is not waited for`() {
        assertTrue(accepted("available", "9.9.9"))
        assertTrue(accepted("installing", "9.9.9"))
        assertTrue(accepted("failed", "9.9.9", "broken"))
        assertTrue(accepted("available", "9.9.9"))
        buildsThrough("failed")
    }

    // ------------------------------------------------------------ installing

    @Test
    fun `installing is refused while work is in progress and blocks new runs once accepted`() {
        val run = s.runs.createIfNoActive("private-lab", 1, "Elsewhere", "task", 2, alice.id, null)!!
        val refused = report("installing", "9.9.9")
        assertFalse(refused["accepted"]!!.jsonPrimitive.boolean)
        assertEquals(1, refused["activeRuns"]!!.jsonPrimitive.int)
        assertEquals(0, refused["busyAgents"]!!.jsonPrimitive.int)
        assertNull(s.upgradeGate.status().installingVersion)

        s.runs.setStatus(run.id, RunStatus.MERGED)
        assertTrue(accepted("installing", "9.9.9"))
        val n = issue("Blocked")
        val e = assertFailsWith<ApiException> { runBlocking { s.orchestrator.start(alice, "demo-app", n, null) } }
        assertEquals("upgrade_in_progress", e.code)
        assertEquals(409, e.status.value)
        assertEquals("Agern is installing version 9.9.9 and restarts in a moment. Try again in a few minutes.", e.message)
        assertNotNull(s.upgradeGate.status().installingSince)
    }
}
