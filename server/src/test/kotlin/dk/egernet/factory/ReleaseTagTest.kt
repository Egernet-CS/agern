package dk.egernet.factory

import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.db.UserRecord
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The tag and GitHub release after a release is merged (docs/ARCHITECTURE.md §6 "Tag and GitHub release"). */
class ReleaseTagTest {
    private val world = TestWorld(twoFactor = false)
    private val s = world.services
    private val gh = world.github
    private val alice = world.user("alice")
    private val root = world.user("root", admin = true)
    private val extraServices = CopyOnWriteArrayList<Services>()

    @AfterTest fun tearDown() {
        extraServices.forEach { it.stop() }
        runBlocking {
            for (svc in extraServices) withTimeoutOrNull(10_000) { svc.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        }
        world.close()
    }

    init {
        s.releaseMerger.mergeablePollMillis = 20
        s.releaseMerger.checksSettleSeconds = 0
        world.launcher.stage = { p ->
            p.init()
            when (p.spec.kind) {
                "spec-writer" -> p.result("## Spec\nDo the thing.")
                "builder" -> p.result("Built it.")
                "approver" -> p.result(null, buildJsonObject { put("verdict", "APPROVE"); put("summary", "ok") })
                else -> p.result(null, buildJsonObject { put("verdict", "PASS"); put("summary", "fine"); put("findings", buildJsonArray { }) })
            }
            p.exit(0)
        }
    }

    // ------------------------------------------------------------ helpers

    private fun settings(tag: Boolean = true, pattern: String = "v{name}", mode: String = GitHubReleaseMode.OFF) =
        s.projectSettings.put("demo-app", ProjectSettingsDto(releaseTag = tag, releaseTagPattern = pattern, githubRelease = mode), root.id)

    private fun awaitRelease(id: UUID, what: String, services: Services = s, cond: (ReleaseRecord) -> Boolean): ReleaseRecord = runBlocking {
        withTimeoutOrNull(15_000) {
            while (true) {
                val r = services.releaseLocks.of(id).withLock { services.releaseStore.get(id)!! }
                if (cond(r)) return@withTimeoutOrNull r
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE") null
        } ?: error("not reached: $what (${services.releaseStore.get(id)})")
    }

    private fun readyRelease(name: String, vararg titles: String, mode: String? = null, by: UserRecord = alice): ReleaseRecord {
        val nums = titles.map { gh.addIssue("demo-app", it, "body").number }
        val r = runBlocking {
            val created = s.releases.create(by, "demo-app", name, "", mode)
            s.releases.assign(by, "demo-app", nums, created.id)
            s.releases.start(by, created.id)
            created
        }
        if (mode == ReleaseMode.AUTOMATIC) return awaitRelease(r.id, "released") { it.status == ReleaseStatus.RELEASED && !it.cleanupPending }
        return awaitRelease(r.id, "ready") { it.status == ReleaseStatus.READY && it.prNumber != null && it.mergeState != ReleaseMergeState.UNKNOWN }
    }

    private fun approve(id: UUID) = runBlocking { s.releases.approve(alice, id) }
    private fun retry(id: UUID, by: UserRecord = alice) = runBlocking { s.releases.retryTag(by, id) }
    private fun code(block: () -> Unit): String = assertFailsWith<ApiException> { block() }.code
    private fun tagActions() = gh.actions.filter { it.startsWith("tag ") }
    private fun releaseActions() = gh.actions.filter { it.startsWith("release ") }
    private fun kinds(r: ReleaseRecord) = r.events.map { it.kind }

    // ------------------------------------------------------------ tagging

    @Test
    fun `by default an approval tags the merge commit v name`() {
        val r = readyRelease("1.0", "Alpha")
        val done = approve(r.id)
        assertEquals(ReleaseStatus.RELEASED, done.status)
        val dto = done.toDto()
        assertNotNull(dto.mergeCommit)
        assertEquals(ReleaseTagDto("v1.0", ReleaseTagState.CREATED, dto.mergeCommit, null, null), dto.tag)
        assertNull(dto.githubRelease, "GitHub release is off by default")
        assertEquals(listOf("tag demo-app v1.0 ${dto.mergeCommit}"), tagActions())
        assertEquals(dto.mergeCommit, gh.tags["demo-app:v1.0"])
        val tagged = done.events.single { it.kind == ReleaseEventKind.TAGGED }
        assertEquals("Tag `v1.0` created at `${dto.mergeCommit!!.take(12)}`.", tagged.text)
        assertNull(tagged.actor)
        // Tagged before the clean-up closed the issues.
        assertTrue(gh.actions.indexOf(tagActions().single()) < gh.actions.indexOf("close demo-app#${r.issues.single().number}"), gh.actions.toString())
        assertTrue(releaseActions().isEmpty())
        assertEquals("release_tag_nothing_to_do", code { retry(r.id) })
    }

    @Test
    fun `tagging off makes no tag call and records nothing`() {
        settings(tag = false)
        val r = readyRelease("off", "Alpha")
        val dto = approve(r.id).toDto()
        assertNull(dto.tag)
        assertNull(dto.githubRelease)
        assertTrue(tagActions().isEmpty())
        assertEquals("release_tag_nothing_to_do", code { retry(r.id) })
    }

    @Test
    fun `a custom pattern gives that tag`() {
        settings(pattern = "release/{name}")
        val r = readyRelease("2.1", "Alpha")
        val dto = approve(r.id).toDto()
        assertEquals("release/2.1", dto.tag!!.name)
        assertEquals(ReleaseTagState.CREATED, dto.tag!!.state)
        assertEquals(dto.mergeCommit, gh.tags["demo-app:release/2.1"])
        assertEquals("https://github.com/test-org/demo-app/releases/tag/release/2.1", gh.tagUrl("test-org", "demo-app", "release/2.1"))
    }

    @Test
    fun `a tag already at the merge commit is left alone`() {
        val r = readyRelease("same", "Alpha")
        // The fake's merge commit after a rebase of one commit onto main: main gets a second commit.
        gh.tags["demo-app:vsame"] = "sha-main-2"
        val done = approve(r.id)
        assertEquals("sha-main-2", done.mergeSha)
        assertEquals(ReleaseTagState.EXISTED, done.tagState)
        assertEquals("sha-main-2", done.tagSha)
        assertTrue(tagActions().isEmpty())
        assertEquals("Tag `vsame` already existed at the merge commit `sha-main-2`.", done.events.single { it.kind == ReleaseEventKind.TAGGED }.text)
    }

    @Test
    fun `a tag at another commit is never moved, the release is still cleaned up, and try again after it was removed creates it`() {
        settings(mode = GitHubReleaseMode.AGERN)
        val r = readyRelease("conflict", "Alpha")
        gh.tags["demo-app:vconflict"] = "sha-elsewhere"
        val done = approve(r.id)
        assertEquals(ReleaseStatus.RELEASED, done.status)
        assertEquals(ReleaseTagState.CONFLICT, done.tagState)
        assertEquals("sha-elsewhere", done.tagSha)
        assertEquals("sha-elsewhere", gh.tags["demo-app:vconflict"], "the tag did not move")
        assertTrue(tagActions().isEmpty())
        // No GitHub release while the tag is not at the merge commit.
        assertEquals(ReleaseTagState.PENDING, done.githubReleaseState)
        assertTrue(releaseActions().isEmpty())
        val problem = done.events.single { it.kind == ReleaseEventKind.TAG_PROBLEM }
        assertEquals(
            "Tag `vconflict` already exists at `sha-elsewher`, not at the merge commit `${done.mergeSha!!.take(12)}`. Agern did not move it.",
            problem.text,
        )
        // Cleaned up all the same.
        assertTrue("close demo-app#${r.issues.single().number}" in gh.actions)
        assertTrue("delete-branch demo-app release/conflict" in gh.actions)
        assertNull(done.notice)

        // Same outcome again: no second event.
        val again = retry(r.id)
        assertEquals(ReleaseTagState.CONFLICT, again.tagState)
        assertEquals(1, kinds(again).count { it == ReleaseEventKind.TAG_PROBLEM })

        // The owner removed the tag on GitHub.
        gh.tags.remove("demo-app:vconflict")
        val fixed = retry(r.id)
        assertEquals(ReleaseTagState.CREATED, fixed.tagState)
        assertEquals(fixed.mergeSha, gh.tags["demo-app:vconflict"])
        assertEquals(ReleaseTagState.CREATED, fixed.githubReleaseState)
        assertEquals(listOf("release demo-app vconflict"), releaseActions())
        assertEquals("release_tag_nothing_to_do", code { retry(r.id) })
    }

    @Test
    fun `a failing tag creation is recorded and try again succeeds once GitHub works`() {
        val r = readyRelease("fail", "Alpha")
        gh.createTagFailure = 502
        val done = approve(r.id)
        assertEquals(ReleaseStatus.RELEASED, done.status)
        assertEquals(ReleaseTagState.FAILED, done.tagState)
        assertNotNull(done.tagDetail)
        assertTrue(done.tagDetail!!.length <= 500)
        assertTrue(done.events.single { it.kind == ReleaseEventKind.TAG_PROBLEM }.text.startsWith("Tag `vfail` could not be created: "))
        assertTrue(!done.cleanupPending && "delete-branch demo-app release/fail" in gh.actions)
        val stillFailing = retry(r.id)
        assertEquals(1, kinds(stillFailing).count { it == ReleaseEventKind.TAG_PROBLEM }, "the same outcome adds nothing")
        gh.createTagFailure = null
        val ok = retry(r.id)
        assertEquals(ReleaseTagState.CREATED, ok.tagState)
        assertNull(ok.tagDetail)
        assertEquals("release_tag_nothing_to_do", code { retry(r.id) })
    }

    @Test
    fun `tags listed in the checks file of the default branch exist for the fake (e2e)`() {
        val r = readyRelease("race", "Alpha")
        val dir = java.nio.file.Files.createTempDirectory("tags")
        try {
            gh.checksDir = dir
            java.nio.file.Files.createDirectories(dir.resolve("demo-app"))
            java.nio.file.Files.writeString(dir.resolve("demo-app/main.json"), """{"tags": {"vrace": "@main"}}""")
            val done = approve(r.id)
            assertEquals(ReleaseTagState.EXISTED, done.tagState)
            assertEquals(done.mergeSha, done.tagSha)
            java.nio.file.Files.writeString(dir.resolve("demo-app/main.json"), """{"tags": {"vother": "sha-elsewhere"}}""")
            assertEquals("sha-elsewhere", gh.client("fake-alice").tagCommit("test-org", "demo-app", "vother"))
        } finally {
            gh.checksDir = null
            dir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------ GitHub release

    @Test
    fun `agern creates the GitHub release with the merged issues in build order`() {
        settings(mode = GitHubReleaseMode.AGERN)
        val r = readyRelease("3.0", "Second <b>", "First")
        val (a, b) = r.issues.map { it.number }
        val done = approve(r.id)
        val dto = done.toDto()
        assertEquals(ReleaseTagState.CREATED, dto.tag!!.state)
        assertEquals(ReleaseGitHubReleaseDto(GitHubReleaseMode.AGERN, ReleaseTagState.CREATED, "https://github.com/test-org/demo-app/releases/tag/v3.0"), dto.githubRelease)
        val rel = gh.ghReleases["demo-app:v3.0"]!!
        assertEquals("v3.0", rel.name)
        assertEquals("- Second <b> (#$a)\n- First (#$b)", rel.body)
        assertEquals("GitHub release created: https://github.com/test-org/demo-app/releases/tag/v3.0", done.events.single { it.kind == ReleaseEventKind.GITHUB_RELEASE }.text)
    }

    @Test
    fun `an existing GitHub release is left alone and a failing one can be tried again`() {
        settings(mode = GitHubReleaseMode.AGERN)
        val r = readyRelease("ex", "Alpha")
        gh.ghReleases["demo-app:vex"] = dk.egernet.factory.github.FakeGitHub.FakeRelease(
            dk.egernet.factory.github.GhRelease("https://github.com/test-org/demo-app/releases/tag/vex"), "Mine", "hand-written",
        )
        val done = approve(r.id)
        assertEquals(ReleaseTagState.EXISTED, done.githubReleaseState)
        assertEquals("hand-written", gh.ghReleases["demo-app:vex"]!!.body)
        assertTrue(releaseActions().isEmpty())

        val r2 = readyRelease("rf", "Beta")
        gh.createReleaseFailure = 502
        val failed = approve(r2.id)
        assertEquals(ReleaseTagState.CREATED, failed.tagState)
        assertEquals(ReleaseTagState.FAILED, failed.githubReleaseState)
        assertNotNull(failed.githubReleaseDetail)
        assertTrue(failed.events.single { it.kind == ReleaseEventKind.GITHUB_RELEASE }.text.startsWith("GitHub release could not be created: "))
        gh.createReleaseFailure = null
        val ok = retry(r2.id)
        assertEquals(ReleaseTagState.CREATED, ok.githubReleaseState)
        assertEquals(1, tagActions().count { it.startsWith("tag demo-app vrf ") }, "the tag is not created twice")
    }

    @Test
    fun `workflow mode makes no release call and records the mode`() {
        settings(mode = GitHubReleaseMode.WORKFLOW)
        val r = readyRelease("wf", "Alpha")
        val dto = approve(r.id).toDto()
        assertEquals(ReleaseTagState.CREATED, dto.tag!!.state)
        assertEquals(ReleaseGitHubReleaseDto(GitHubReleaseMode.WORKFLOW), dto.githubRelease)
        assertTrue(releaseActions().isEmpty())
        assertEquals("release_tag_nothing_to_do", code { retry(r.id) })
    }

    // ------------------------------------------------------------ other ways to be released

    @Test
    fun `a release merged on GitHub and an automatic release are tagged too`() {
        val r = readyRelease("gh", "Alpha")
        gh.mergeOnGitHub(r.prNumber!!)
        val done = runBlocking { s.releases.check(alice, r.id) }
        assertEquals(ReleaseStatus.RELEASED, done.status)
        assertEquals(ReleaseTagState.CREATED, done.tagState)
        assertEquals(done.mergeSha, gh.tags["demo-app:vgh"])

        val auto = readyRelease("auto", "Beta", mode = ReleaseMode.AUTOMATIC)
        assertEquals(ReleaseTagState.CREATED, auto.tagState)
        assertEquals(auto.mergeSha, gh.tags["demo-app:vauto"])
    }

    @Test
    fun `a pending tag is processed after a restart`() {
        val r = readyRelease("restart", "Alpha")
        s.stop()
        runBlocking { withTimeout(10_000) { s.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() } }
        val sha = gh.client("fake-alice").let { c -> c.mergePull("test-org", "demo-app", r.prNumber!!, "rebase", null, null) }
        assertTrue(s.releaseStore.markReleased(r.id, "rebase", sha, alice.id, tagName = "vrestart", githubReleaseMode = GitHubReleaseMode.AGERN))
        assertEquals(listOf(r.id), s.releaseStore.tagPending())
        val s2 = Services(world.cfg, s.db, gh, world.git, world.launcher)
        extraServices += s2
        s2.start()
        val after = awaitRelease(r.id, "tagged after restart", s2) {
            it.tagState == ReleaseTagState.CREATED && it.githubReleaseState == ReleaseTagState.CREATED && !it.cleanupPending
        }
        assertEquals(sha, gh.tags["demo-app:vrestart"])
        assertEquals(sha, after.tagSha)
        assertTrue(s2.releaseStore.tagPending().isEmpty())
    }

    // ------------------------------------------------------------ HTTP

    @Test
    fun `the retry endpoint checks visibility, owner, status and work left, and the DTO carries the tag`() = testApplication {
        application { agernModule(s) }
        world.user("bob")
        val a = login("alice", "pw-a")
        val bob = login("bob", "pw-b")
        val adm = login("root", "pw-r")
        val r = readyRelease("h", "Alpha")
        val ready = json(a.get("/api/releases/${r.id}").bodyAsText())
        assertEquals("vh", ready.str("plannedTag"))
        assertEquals("release_not_released", errorCode(a.postJson("/api/releases/${r.id}/tag")))
        gh.tags["demo-app:vh"] = "sha-elsewhere"
        val res = a.postJson("/api/releases/${r.id}/approve")
        assertEquals(200, res.status.value, res.bodyAsText())
        val o = json(res.bodyAsText())
        val tag = o["tag"]!!.jsonObject
        assertEquals("conflict", tag.str("state"))
        assertEquals("sha-elsewhere", tag.str("sha"))
        assertEquals("https://github.com/test-org/demo-app/releases/tag/vh", tag.str("url"))
        assertTrue(o["plannedTag"] == null || o["plannedTag"] is kotlinx.serialization.json.JsonNull)

        assertEquals(403, bob.postJson("/api/releases/${r.id}/tag").status.value)
        assertEquals(403, adm.postJson("/api/releases/${r.id}/tag").status.value, "admins cannot use the owner's token")
        assertEquals(404, a.postJson("/api/releases/${UUID.randomUUID()}/tag").status.value)
        assertEquals(200, a.postJson("/api/releases/${r.id}/tag").status.value)
        gh.tags.remove("demo-app:vh")
        val fixed = json(a.postJson("/api/releases/${r.id}/tag").bodyAsText())
        assertEquals("created", fixed["tag"]!!.jsonObject.str("state"))
        assertEquals("release_tag_nothing_to_do", errorCode(a.postJson("/api/releases/${r.id}/tag")))

        // Tagging off: no planned tag.
        adm.put("/api/projects/demo-app/settings") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"mergePolicy":"automatic","releaseTag":false}""")
        }.let { assertEquals(200, it.status.value, it.bodyAsText()) }
        val r2 = readyRelease("h2", "Beta")
        val o2 = json(a.get("/api/releases/${r2.id}").bodyAsText())
        assertTrue(o2["plannedTag"] == null || o2["plannedTag"] is kotlinx.serialization.json.JsonNull)
    }

    // ------------------------------------------------------------ HTTP helpers

    private fun json(r: String) = AppJson.parseToJsonElement(r).jsonObject
    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun errorCode(r: HttpResponse) = runBlocking { json(r.bodyAsText())["error"]!!.jsonObject.str("code") }

    private suspend fun ApplicationTestBuilder.login(user: String, pw: String): HttpClient {
        val c = createClient { install(HttpCookies) }
        assertEquals(200, c.post("/api/auth/login") {
            header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody("""{"username":"$user","password":"$pw"}""")
        }.status.value)
        return c
    }

    private suspend fun HttpClient.postJson(path: String, body: String = "{}"): HttpResponse =
        post(path) { header("X-Factory-Request", "1"); contentType(ContentType.Application.Json); setBody(body) }
}
