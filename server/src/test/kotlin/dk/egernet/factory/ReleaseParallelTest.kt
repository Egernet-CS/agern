package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.db.UserRecord
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Several releases of a project building at once (docs/ARCHITECTURE.md §6 "Building slots"): the per-project limit, the
 * held rule, the refusal message and `GET /api/releases/{id}/building`.
 */
class ReleaseParallelTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val alice = world.user("alice")
    private val bob = world.user("bob")

    /** How the agents behave for an issue, by title: `gate` (builder waits for its gate), `escalate` or `ok`. */
    private val behaviour = ConcurrentHashMap<String, String>()
    private val gates = ConcurrentHashMap<String, Boolean>()
    /** The spec the spec-writer writes for an issue, by title. */
    private val specs = ConcurrentHashMap<String, String>()

    init {
        world.launcher.stage = { p ->
            val title = Regex("Issue #\\d+: (.+)").find(p.spec.prompt ?: "")?.groupValues?.get(1)?.trim() ?: ""
            val b = behaviour[title] ?: "ok"
            when (p.spec.kind) {
                "spec-writer" -> { p.init(); p.result(specs[title] ?: "## Spec\nDo the thing."); p.exit(0) }
                "builder" -> {
                    p.init()
                    if (b == "gate") while (!p.killed && gates[title] != true) Thread.sleep(10)
                    if (!p.killed) { p.result("Built it."); p.exit(0) }
                }
                "approver" -> {
                    val v = if (b == "escalate") "ESCALATE" else "APPROVE"
                    p.init(); p.result(null, kotlinx.serialization.json.buildJsonObject {
                        put("verdict", kotlinx.serialization.json.JsonPrimitive(v)); put("summary", kotlinx.serialization.json.JsonPrimitive("says $v"))
                    }); p.exit(0)
                }
                else -> {
                    p.init()
                    p.result(null, kotlinx.serialization.json.buildJsonObject {
                        put("verdict", kotlinx.serialization.json.JsonPrimitive("PASS"))
                        put("summary", kotlinx.serialization.json.JsonPrimitive("fine"))
                        put("findings", kotlinx.serialization.json.JsonArray(emptyList()))
                    })
                    p.exit(0)
                }
            }
        }
    }

    @AfterTest fun tearDown() {
        gates.keys.forEach { gates[it] = true }
        world.close()
    }

    private fun issue(title: String, b: String = "ok", spec: String? = null): Int {
        behaviour[title] = b
        if (spec != null) specs[title] = spec
        return world.github.addIssue("demo-app", title, "body").number
    }

    private fun release(name: String, issues: List<Int>, by: UserRecord = alice): ReleaseRecord = runBlocking {
        val r = s.releases.create(by, "demo-app", name, "")
        if (issues.isNotEmpty()) s.releases.assign(by, "demo-app", issues, r.id)
        s.releaseStore.get(r.id)!!
    }

    /** A started release whose only issue's builder waits at its gate (the release stays `building`). */
    private fun building(name: String, by: UserRecord = alice, spec: String? = null): ReleaseRecord {
        val title = "Work of $name"
        val n = issue(title, "gate", spec)
        val r = release(name, listOf(n), by)
        start(r.id, by)
        awaitBuilder(title)
        return get(r.id)
    }

    private fun start(id: UUID, by: UserRecord = alice) = runBlocking { s.releases.start(by, id) }
    private fun get(id: UUID) = s.releaseStore.get(id)!!
    private fun limit(n: Int) = s.projectSettings.put("demo-app", ProjectSettingsDto(maxBuildingReleases = n), alice.id)
    private fun refusal(block: () -> Unit): ApiException = assertFailsWith<ApiException> { block() }.also {
        assertEquals("release_already_building", it.code)
        assertEquals(409, it.status.value)
    }

    private fun awaitRelease(id: UUID, what: String, cond: (ReleaseRecord) -> Boolean): ReleaseRecord = runBlocking {
        withTimeout(15_000) {
            while (true) {
                val r = get(id)
                if (cond(r)) return@withTimeout r
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE") error(what)
        }
    }

    private fun awaitBuilder(title: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (world.launcher.byRole("builder").none { (it.spec.prompt ?: "").contains(title) && !it.killed }) {
            check(System.currentTimeMillis() < deadline) { "no builder for $title" }
            Thread.sleep(10)
        }
    }

    private fun message(limit: Int, list: String, inProgress: Int = 1) =
        "This project builds at most $limit ${if (limit == 1) "release" else "releases"} at once, and $inProgress " +
            "${if (inProgress == 1) "is" else "are"} in progress: $list. Wait for one to finish, pause one, or have an admin raise " +
            "\"Releases building at once\" in the project settings (⚙ on the project page)."

    // ------------------------------------------------------------ the limit

    @Test
    fun `the default builds one release at a time, a higher limit more, and lowering it stops nothing`() {
        val a = building("1.4")
        val b = release("1.5", listOf(issue("B work", "gate")))
        assertEquals(message(1, "\"1.4\" (building)"), refusal { start(b.id) }.message)
        assertEquals(ReleaseStatus.PLANNING, get(b.id).status)

        limit(2)
        assertEquals(ReleaseStatus.BUILDING, start(b.id).status)
        val c = release("1.6", listOf(issue("C work")))
        assertEquals(message(2, "\"1.4\" (building), \"1.5\" (building)", 2), refusal { start(c.id) }.message)

        limit(1)
        assertEquals(ReleaseStatus.BUILDING, get(a.id).status)
        assertEquals(ReleaseStatus.BUILDING, get(b.id).status)
        assertEquals(message(1, "\"1.4\" (building), \"1.5\" (building)", 2), refusal { start(c.id) }.message)
        // Below the limit again once both are gone.
        runBlocking { s.releases.cancel(alice, a.id); s.releases.cancel(alice, b.id) }
        assertEquals(ReleaseStatus.BUILDING, start(c.id).status)
    }

    @Test
    fun `a release with held issues is named with their count`() {
        val esc = issue("Escalated", "escalate")
        val gated = issue("Gated", "gate")
        val h = release("1.4", listOf(esc, gated))
        start(h.id)
        awaitRelease(h.id, "one held, one running") { r -> r.issues.map { it.state } == listOf("held", "running") }
        val other = release("1.5", listOf(issue("Other")))
        assertEquals(message(1, "\"1.4\" (building; 1 held)"), refusal { start(other.id) }.message)
    }

    @Test
    fun `reopening a ready release respects the limit, by retry and by assign, all or nothing`() {
        val esc = issue("Needs a human", "escalate")
        val r = release("ready-one", listOf(esc))
        start(r.id)
        awaitRelease(r.id, "ready") { it.status == ReleaseStatus.READY }
        val other = building("busy")

        val retry = refusal { runBlocking { s.releases.retry(alice, r.id, esc, "start_over") } }
        assertEquals(message(1, "\"busy\" (building)"), retry.message)
        assertEquals(ReleaseStatus.READY, get(r.id).status)
        assertEquals("held", get(r.id).issues.single().state)

        val late = issue("Late")
        refusal { runBlocking { s.releases.assign(alice, "demo-app", listOf(late), r.id) } }
        assertEquals(ReleaseStatus.READY, get(r.id).status)
        assertEquals(listOf(esc), get(r.id).issues.map { it.number }, "nothing was added")

        limit(2)
        runBlocking { s.releases.assign(alice, "demo-app", listOf(late), r.id) }
        assertEquals(ReleaseStatus.BUILDING, get(r.id).status)
        awaitRelease(r.id, "late merged") { x -> x.issues.any { it.number == late && it.state == "merged" } }
        assertEquals(ReleaseStatus.BUILDING, get(other.id).status)
    }

    @Test
    fun `two concurrent claims with one free slot give exactly one building release`() {
        repeat(5) { round ->
            val a = release("a$round", listOf(issue("A$round")))
            val b = release("b$round", listOf(issue("B$round")))
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val results = listOf(a, b).map { r ->
                pool.submit<Any> {
                    barrier.await()
                    try { s.releaseStore.claim(r.id, alice.id, "release/${r.name}") } catch (e: ApiException) { e.code }
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(listOf(true, "release_already_building").sortedBy { it.toString() }, results.sortedBy { it.toString() })
            assertEquals(1, listOf(a, b).count { get(it.id).status == ReleaseStatus.BUILDING })
            // Free the slot for the next round.
            listOf(a, b).filter { get(it.id).status == ReleaseStatus.BUILDING }.forEach { s.releaseStore.cancel(it.id) }
        }
    }

    // ------------------------------------------------------------ held releases

    @Test
    fun `a release paused by a person occupies no slot, and its resume needs a free one`() {
        val a = building("1.4")
        runBlocking { s.releases.pause(alice, a.id) }
        val b = release("1.5", listOf(issue("B work", "gate")))
        assertEquals(ReleaseStatus.BUILDING, start(b.id).status)

        val e = refusal { runBlocking { s.releases.resume(alice, a.id) } }
        assertEquals(message(1, "\"1.5\" (building)"), e.message)
        assertEquals(ReleaseStatus.PAUSED, get(a.id).status)
        assertEquals(PauseReason.MANUAL, get(a.id).pauseReason)

        runBlocking { s.releases.cancel(alice, b.id) }
        assertEquals(ReleaseStatus.BUILDING, runBlocking { s.releases.resume(alice, a.id) }.status)
    }

    @Test
    fun `a release paused for a missing credential occupies no slot either`() {
        val a = building("1.4")
        assertTrue(s.releaseStore.pause(a.id, PauseReason.CREDENTIALS, "No token", null))
        val bIssue = issue("B work", "gate")
        val b = release("1.5", listOf(bIssue))
        assertEquals(ReleaseStatus.BUILDING, start(b.id).status)
        refusal { runBlocking { s.releases.resume(alice, a.id) } }
        assertEquals(PauseReason.CREDENTIALS, get(a.id).pauseReason)

        // Once the other one is ready (nothing left to build), it resumes.
        gates["B work"] = true
        awaitRelease(b.id, "ready") { it.status == ReleaseStatus.READY }
        assertEquals(ReleaseStatus.BUILDING, runBlocking { s.releases.resume(alice, a.id) }.status)
    }

    @Test
    fun `a release paused for a usage limit keeps its slot and always resumes`() {
        val a = building("1.4")
        val resumeAt = Instant.now().plus(2, ChronoUnit.HOURS)
        assertTrue(s.releaseStore.pause(a.id, PauseReason.USAGE_LIMIT, "Usage limit", resumeAt))
        val b = release("1.5", listOf(issue("B work", "gate")))
        assertEquals(message(1, "\"1.4\" (paused: usage limit, resumes by itself)"), refusal { start(b.id) }.message)

        limit(2)
        assertEquals(ReleaseStatus.BUILDING, start(b.id).status)
        val c = release("1.6", listOf(issue("C work")))
        refusal { start(c.id) }
        // Both slots are in use, yet the paused one resumes when it is due.
        runBlocking { s.releaseBuilder.resumeDue(resumeAt.plusSeconds(1)) }
        assertEquals(ReleaseStatus.BUILDING, get(a.id).status)

        for (reason in listOf(PauseReason.NETWORK, PauseReason.UPGRADE)) {
            assertTrue(s.releaseStore.pause(a.id, reason, "x", null))
            assertTrue(s.releaseStore.resume(a.id), reason)
        }
        assertTrue(s.releaseStore.pause(a.id, PauseReason.NETWORK, "x", null))
        assertTrue(s.releaseStore.pause(b.id, PauseReason.UPGRADE, "x", null))
        assertEquals(
            message(2, "\"1.4\" (paused: network, resumes by itself), \"1.5\" (paused: Agern upgrade, resumes by itself)", 2),
            refusal { start(c.id) }.message,
        )
    }

    // ------------------------------------------------------------ GET /api/releases/{id}/building

    @Test
    fun `the building endpoint lists the others with held, the slots in use and the files they share`() {
        limit(3)
        val a = building("a", spec = "Change `server/src/Foo.kt`, `web/src/a.ts` and `docs/ARCHITECTURE.md`.")
        val b = building("b", by = bob, spec = "Touch `server/src/Foo.kt`, `docs/ARCHITECTURE.md` and `web/src/b.ts`.")
        val c = building("c", spec = "Only `other/path.kt` here.")
        val planned = release("planned", listOf(issue("Planned work")))

        val view = runBlocking { s.releases.building(alice, a.id) }
        assertEquals(3, view.limit)
        assertEquals(3, view.inProgress)
        assertEquals(listOf("b", "c"), view.others.map { it.name })
        val vb = view.others[0]
        assertEquals(b.id.toString(), vb.id)
        assertEquals("bob", vb.owner)
        assertEquals(ReleaseStatus.BUILDING, vb.status)
        assertFalse(vb.held)
        assertEquals(listOf("docs/ARCHITECTURE.md", "server/src/Foo.kt"), vb.files)
        assertEquals(emptyList(), view.others[1].files)

        // A held release is listed, flagged, and uses no slot.
        runBlocking { s.releases.pause(alice, c.id) }
        val held = runBlocking { s.releases.building(alice, a.id) }
        assertEquals(2, held.inProgress)
        val vc = held.others.single { it.name == "c" }
        assertTrue(vc.held)
        assertEquals(ReleaseStatus.PAUSED, vc.status)
        assertEquals(PauseReason.MANUAL, vc.pauseReason)

        // A release in planning gets the others, but no files.
        val p = runBlocking { s.releases.building(alice, planned.id) }
        assertEquals(listOf("a", "b", "c"), p.others.map { it.name })
        assertTrue(p.others.all { it.files.isEmpty() })

        // Paths are compared only within the same member repository, and only for members the viewer can see.
        val runOf = { r: ReleaseRecord -> get(r.id).issues.single().runId!! }
        s.db.update("UPDATE runs SET target_repo = 'private-lab' WHERE id = ?", runOf(b))
        assertEquals(emptyList(), runBlocking { s.releases.building(alice, a.id) }.others.single { it.name == "b" }.files)
        s.db.update("UPDATE runs SET target_repo = 'private-lab' WHERE id = ?", runOf(a))
        assertEquals(
            listOf("docs/ARCHITECTURE.md", "server/src/Foo.kt"),
            runBlocking { s.releases.building(alice, a.id) }.others.single { it.name == "b" }.files,
        )
        assertEquals(emptyList(), runBlocking { s.releases.building(bob, a.id) }.others.single { it.name == "b" }.files, "bob cannot see private-lab")

        // Finished: no files.
        runBlocking { s.releases.cancel(alice, a.id) }
        assertTrue(runBlocking { s.releases.building(alice, a.id) }.others.all { it.files.isEmpty() })
    }

    @Test
    fun `the building endpoint is 404 for a release the caller cannot see`() {
        val r = release("1.4", listOf(issue("Work")))
        val dan = world.user("dan", github = false)
        assertEquals(404, assertFailsWith<ApiException> { runBlocking { s.releases.building(dan, r.id) } }.status.value)
    }
}
