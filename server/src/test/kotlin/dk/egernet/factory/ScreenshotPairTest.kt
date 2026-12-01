package dk.egernet.factory

import dk.egernet.factory.db.NewScreenshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.util.Base64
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

/** Before/after screenshot pairs (docs/ARCHITECTURE.md §6 "Screenshots"): the tool, the review prompts and the pull request comment. */
class ScreenshotPairTest {
    private val worlds = CopyOnWriteArrayList<TestWorld>()
    private fun world(tweak: (Config) -> Config = { it }) = TestWorld(twoFactor = false, tweak = tweak).also { worlds += it }

    @AfterTest fun tearDown() = worlds.forEach { it.close() }

    private val head = "0000000000000000000000000000000000000001"
    private val mergeBase = "00000000000000000000000000000000000000b0"

    private fun token(p: FakeProcess): String = AppJson.parseToJsonElement(p.spec.mcpConfigJson).jsonObject["mcpServers"]!!.jsonObject["factory"]!!
        .jsonObject["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content.removePrefix("Bearer ")

    private data class Answer(val isError: Boolean, val text: String)

    /** The stage's own screenshot directory (`.agern-run/screenshots/<role>/`), the only place it may attach from. */
    private fun shotDir(p: FakeProcess) =
        p.spec.workDir.resolve(dk.egernet.factory.agent.Screenshots.hostDir(p.spec.kind)).also { Files.createDirectories(it) }

    private fun attach(w: TestWorld, p: FakeProcess, name: String, bytes: ByteArray, caption: String, pair: String? = null, side: String? = null): Answer {
        Files.write(shotDir(p).resolve(name), bytes)
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            putJsonObject("params") {
                put("name", "factory_attach_screenshot")
                putJsonObject("arguments") {
                    put("path", name); put("caption", caption)
                    pair?.let { put("pair", it) }; side?.let { put("side", it) }
                }
            }
        }
        val res = AppJson.parseToJsonElement(runBlocking { w.services.mcp.handle(token(p), body.toString()) }.second!!).jsonObject
        val r = res["result"]?.jsonObject ?: error("JSON-RPC error instead of a tool result: $res")
        return Answer(r["isError"]?.jsonPrimitive?.booleanOrNull == true, r["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    private val reproSpec = "## Summary\nFix it.\n\n## Reproduce in the UI\nOpen the run page at 390 px, dark theme.\n"

    /** Every stage passes unless [changes] says otherwise; [reviewer] runs inside each reviewer stage before it answers. */
    private fun script(
        w: TestWorld,
        spec: String = reproSpec,
        changes: (String, Int) -> Boolean = { _, _ -> false },
        prompts: MutableMap<String, String> = ConcurrentHashMap(),
        reviewer: (String, Int, FakeProcess) -> Unit = { _, _, _ -> },
    ) {
        w.launcher.stage = { p ->
            when (val role = p.spec.kind) {
                "spec-writer" -> { p.init(); p.result(spec); p.exit(0) }
                "builder" -> { p.init(); p.result("Built it."); p.exit(0) }
                "approver" -> { p.init(); p.result(null, buildJsonObject { put("verdict", "APPROVE"); put("summary", "ok") }); p.exit(0) }
                else -> {
                    val round = Regex("after fix round (\\d+)").find(p.spec.prompt ?: "")?.groupValues?.get(1)?.toInt() ?: 0
                    prompts["$role:$round"] = p.spec.prompt ?: ""
                    reviewer(role, round, p)
                    p.init()
                    val c = changes(role, round)
                    p.result(null, buildJsonObject {
                        put("verdict", if (c) "CHANGES" else "PASS"); put("summary", "$role ok")
                        put("findings", buildJsonArray {
                            if (c) add(buildJsonObject { put("severity", "major"); put("file", "a.kt"); put("detail", "fix it") })
                        })
                    })
                    p.exit(0)
                }
            }
        }
    }

    private fun runToEnd(w: TestWorld): RunDto {
        val run = runBlocking { w.services.orchestrator.start(w.user("alice"), "demo-app", 1, null) }
        val done = w.awaitRun(run.id, RunStatus.TERMINAL + RunStatus.NEEDS_HUMAN)
        assertEquals(RunStatus.MERGED, done.status, done.error)
        return w.services.runs.toDto(done)
    }

    /** The only run of the world (the tests start one). */
    private fun currentRun(w: TestWorld) = w.services.runs.get(
        w.services.db.queryOne("SELECT id FROM runs") { it.getObject("id", UUID::class.java) }!!,
    )!!

    private fun RunDto.stage(role: String, round: Int = 0) = stages.single { it.role == role && it.round == round }

    private fun prComments(w: TestWorld, run: RunDto): List<String> =
        w.services.access.client(w.services.users.byUsername("alice")!!)!!.listComments("test-org", run.repo, run.prNumber!!).map { it.body.orEmpty() }

    private fun pairComments(w: TestWorld, run: RunDto) = prComments(w, run).filter { it.startsWith("**Agern: before/after screenshots**") }

    // ---------------------------------------------------------------- the tool

    @Test
    fun `a before and an after are linked and labelled by the server`() {
        val w = world()
        val answers = ConcurrentHashMap<String, Answer>()
        script(w, reviewer = { role, _, p ->
            if (role != "ux") return@script
            answers["before"] = attach(w, p, "b.png", png(40, 20), "Run page, 390 px, dark", "run-page", "before")
            answers["after"] = attach(w, p, "a.png", png(40, 20), "Run page, 390 px, dark", "run-page", "after")
        })
        val run = runToEnd(w)
        val b = answers.getValue("before"); val a = answers.getValue("after")
        assertFalse(b.isError, b.text); assertFalse(a.isError, a.text)
        assertTrue(b.text.startsWith("Attached screenshot 1 of at most 12 for this stage: \"Run page, 390 px, dark\""), b.text)
        assertTrue(b.text.endsWith(" Pair \"run-page\": before."), b.text)
        assertTrue(a.text.endsWith(" Pair \"run-page\": after, paired with the before of build."), a.text)
        assertFalse(a.text.contains("Note:"), a.text)

        val (before, after) = run.stage("ux").screenshots
        assertEquals(listOf("run-page", "before", mergeBase, "main"), listOf(before.pair, before.side, before.commit, before.ref))
        assertEquals("after", after.side)
        assertEquals(head, after.commit)
        assertEquals(run.branch, after.ref)
    }

    @Test
    fun `invalid pair arguments, duplicate sides and an after without a before are refused`() {
        val w = world()
        val answers = ConcurrentHashMap<String, Answer>()
        script(w, reviewer = { role, _, p ->
            if (role != "ux") return@script
            val img = png(8, 8)
            answers["only pair"] = attach(w, p, "x.png", img, "c", pair = "a")
            answers["only side"] = attach(w, p, "x.png", img, "c", side = "before")
            answers["bad side"] = attach(w, p, "x.png", img, "c", "a", "middle")
            answers["bad pair"] = attach(w, p, "x.png", img, "c", "Bad_Pair", "before")
            answers["long pair"] = attach(w, p, "x.png", img, "c", "a".repeat(41), "before")
            answers["hyphen first"] = attach(w, p, "x.png", img, "c", "-a", "before")
            answers["no before"] = attach(w, p, "x.png", img, "c", "lonely", "after")
            answers["before"] = attach(w, p, "x.png", img, "c", "a", "before")
            answers["before again"] = attach(w, p, "x.png", img, "c", "a", "before")
            answers["after"] = attach(w, p, "x.png", img, "c", "a", "after")
            answers["after again"] = attach(w, p, "x.png", img, "c", "a", "after")
        })
        val run = runToEnd(w)
        fun err(label: String, text: String) {
            val a = answers.getValue(label)
            assertTrue(a.isError, "$label: $a"); assertEquals(text, a.text, label)
        }
        val together = "pair and side go together: give both, or neither"
        err("only pair", together); err("only side", together)
        err("bad side", "side must be \"before\" or \"after\"")
        val pairText = "pair must be 1–40 characters: lowercase letters, digits and hyphens, starting with a letter or digit"
        err("bad pair", pairText); err("long pair", pairText); err("hyphen first", pairText)
        err("no before", "Pair \"lonely\" has no \"before\" screenshot yet: attach the before first, or attach this one without pair and side")
        err("before again", "This stage already has a \"before\" screenshot for pair \"a\"")
        err("after again", "This stage already has a \"after\" screenshot for pair \"a\"")
        assertFalse(answers.getValue("before").isError); assertFalse(answers.getValue("after").isError)
        assertEquals(listOf("before", "after"), run.stage("ux").screenshots.map { it.side })
    }

    @Test
    fun `parallel attaches store one side of a pair once`() {
        val w = world()
        val answers = CopyOnWriteArrayList<Answer>()
        script(w, reviewer = { role, _, p ->
            if (role != "ux") return@script
            Files.write(shotDir(p).resolve("p.png"), png(6, 6))
            (1..6).map { i -> Thread { answers += attachExisting(w, p, "p.png", "shot $i") }.also { it.start() } }.forEach { it.join() }
        })
        val run = runToEnd(w)
        assertEquals(1, answers.count { !it.isError }, answers.toString())
        assertTrue(answers.filter { it.isError }.all { it.text == "This stage already has a \"before\" screenshot for pair \"p\"" }, answers.toString())
        assertEquals(1, run.stage("ux").screenshots.size)
    }

    private fun attachExisting(w: TestWorld, p: FakeProcess, name: String, caption: String): Answer {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            putJsonObject("params") {
                put("name", "factory_attach_screenshot")
                putJsonObject("arguments") { put("path", name); put("caption", caption); put("pair", "p"); put("side", "before") }
            }
        }
        val r = AppJson.parseToJsonElement(runBlocking { w.services.mcp.handle(token(p), body.toString()) }.second!!).jsonObject["result"]!!.jsonObject
        return Answer(r["isError"]?.jsonPrimitive?.booleanOrNull == true, r["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a fix round's after pairs with the build round's before, never with another role's, and notes a different viewport`() {
        val w = world()
        val answers = ConcurrentHashMap<String, Answer>()
        script(w, changes = { role, round -> role == "code" && round == 0 }, reviewer = { role, round, p ->
            when {
                role == "ux" && round == 0 -> {
                    attach(w, p, "b.png", png(40, 20), "Run page", "shared", "before")
                    attach(w, p, "a.png", png(40, 20), "Run page", "shared", "after")
                }
                // Distinct file names: both reviewers run in parallel in the same work directory.
                role == "ux" && round == 1 -> answers["ux after"] = attach(w, p, "ux-a.png", png(30, 20), "Run page", "shared", "after")
                role == "ui-design" && round == 1 -> answers["ui after"] = attach(w, p, "ui-a.png", png(40, 20), "Run page", "shared", "after")
            }
        })
        val run = runToEnd(w)
        val ux = answers.getValue("ux after")
        assertFalse(ux.isError, ux.text)
        assertTrue(ux.text.contains(" Pair \"shared\": after, paired with the before of build."), ux.text)
        assertTrue(ux.text.endsWith(" Note: the before is 40×20 and this image is 30×20; a pair should use the same viewport."), ux.text)
        assertEquals(
            "Pair \"shared\" has no \"before\" screenshot yet: attach the before first, or attach this one without pair and side",
            answers.getValue("ui after").text,
        )
        assertEquals(listOf("after"), run.stage("ux", 1).screenshots.map { it.side })
    }

    @Test
    fun `a pair counts as two towards the per-stage limit`() {
        val w = world { it.copy(screenshotMaxCount = 2) }
        val answers = CopyOnWriteArrayList<Answer>()
        script(w, reviewer = { role, _, p ->
            if (role != "ux") return@script
            answers += attach(w, p, "b.png", png(8, 8), "c", "a", "before")
            answers += attach(w, p, "a.png", png(8, 8), "c", "a", "after")
            answers += attach(w, p, "x.png", png(8, 8), "plain")
        })
        runToEnd(w)
        assertEquals(listOf(false, false, true), answers.map { it.isError })
        assertEquals("This stage already has 2 screenshots (the maximum)", answers[2].text)
    }

    // ---------------------------------------------------------------- review prompts

    @Test
    fun `the ux task asks for the pair exactly when the spec has the section, and later rounds list the pairs`() {
        val w = world()
        val prompts = ConcurrentHashMap<String, String>()
        script(w, prompts = prompts, changes = { role, round -> role == "code" && round == 0 }, reviewer = { role, round, p ->
            if (role == "ux" && round == 0) {
                attach(w, p, "b.png", png(8, 8), "Run page, 390 px", "run-page", "before")
                attach(w, p, "a.png", png(8, 8), "Run page, 390 px", "run-page", "after")
            }
        })
        val run = runToEnd(w)
        val ux0 = prompts.getValue("ux:0")
        assertTrue(ux0.contains("Before/after pair: the spec has a \"Reproduce in the UI\" section."), ux0)
        assertTrue(ux0.contains("first on the base commit `$mergeBase` of `main`"), ux0)
        val dir = "/tmp/agern-base-${run.id.take(8)}"
        assertTrue(ux0.contains("`mkdir -p $dir && git archive $mergeBase | tar -x -C $dir`"), ux0)
        assertTrue(ux0.contains("this never changes your verdict"), ux0)
        val ui0 = prompts.getValue("ui-design:0")
        assertTrue(ui0.contains("The ux reviewer attaches the before/after pair"), ui0)
        assertFalse(ui0.contains("git archive"), ui0)
        for (role in listOf("security", "code")) assertFalse(prompts.getValue("$role:0").contains("before/after", ignoreCase = true), role)

        val ux1 = prompts.getValue("ux:1")
        assertTrue(ux1.contains("Before/after pairs of earlier rounds:\n- `run-page` — \"Run page, 390 px\" (8×8)"), ux1)
        assertTrue(ux1.contains("Re-capture the **after** of each"), ux1)
        assertFalse(ux1.contains("git archive"), ux1)
        // ui-design has no pair of its own: still only the pointer at the ux reviewer.
        assertTrue(prompts.getValue("ui-design:1").contains("The ux reviewer attaches the before/after pair"))
    }

    @Test
    fun `a spec without the section gives no before-after text and no pair comment`() {
        val w = world()
        val prompts = ConcurrentHashMap<String, String>()
        script(w, spec = "## Summary\nA bug in the server.\n\n```\n## Reproduce in the UI\n```\n", prompts = prompts, reviewer = { role, _, p ->
            if (role == "ux") attach(w, p, "x.png", png(8, 8), "Plain shot")
        })
        val run = runToEnd(w)
        for ((k, v) in prompts) assertFalse(v.contains("before/after", ignoreCase = true), k)
        assertTrue(pairComments(w, run).isEmpty())
        assertEquals(1, prComments(w, run).count { it.startsWith("**Agern: screenshots**") })
    }

    @Test
    fun `a reviewer that cannot reproduce the state keeps its verdict and the run merges without a pair`() {
        val w = world()
        script(w, reviewer = { role, _, p ->
            if (role == "ux") attach(w, p, "x.png", png(8, 8), "Run page after the fix (the base did not start)")
        })
        val run = runToEnd(w)
        assertEquals("PASS", run.stage("ux").verdict)
        assertTrue(run.stages.flatMap { it.screenshots }.none { it.pair != null })
        assertTrue(pairComments(w, run).isEmpty())
    }

    // ---------------------------------------------------------------- pull request comment

    @Test
    fun `one pair comment is created after the build and edited after a fix round, with uploaded images`() {
        val w = world { it.copy(publicUrl = "https://agern.example.com") }
        val commentIds = CopyOnWriteArrayList<Long?>()
        script(w, changes = { role, round -> role == "code" && round == 0 }, reviewer = { role, round, p ->
            if (role == "ux" && round == 0) {
                attach(w, p, "b.png", png(8, 8), "Run page | <b>@octocat</b> `x`", "run-page", "before")
                attach(w, p, "a.png", png(8, 8), "Run page | <b>@octocat</b> `x`", "run-page", "after")
            }
            if (role == "ux" && round == 1) {
                commentIds += currentRun(w).screenshotsCommentId
                attach(w, p, "a.png", png(8, 8), "Run page | <b>@octocat</b> `x`", "run-page", "after")
            }
        })
        val run = runToEnd(w)
        val comments = pairComments(w, run)
        assertEquals(1, comments.size, comments.toString())
        val body = comments.single()
        assertTrue(body.startsWith("**Agern: before/after screenshots** — 1 pair, as of fix round 1. Full size and earlier rounds: " +
            "https://agern.example.com/p/demo-app/runs/${run.id}#screenshots.\n\n"), body)
        assertTrue(body.contains("**Run page \\| &lt;b&gt;@​octocat&lt;/b&gt; \\`x\\`** · ux"), body)
        assertTrue(body.contains("| Before (`main` @ `${mergeBase.take(7)}`) | After (`${run.branch}` @ `${head.take(7)}`) |\n| --- | --- |\n"), body)
        assertFalse(Regex("@[a-z]").containsMatchIn(body.replace("@​", "")), body)
        // Each image of the latest round, uploaded at a commit-sha URL on the screenshots branch.
        val after1 = w.services.runs.toDto(w.services.runs.get(UUID.fromString(run.id))!!).stage("ux", 1).screenshots.single()
        assertTrue(body.contains("<img src=\"https://github.com/test-org/demo-app/blob/sha-upload-2/${run.id}/${after1.id}.png?raw=true\" width=\"420\" " +
            "alt=\"After: Run page &#124; &lt;b&gt;@​octocat&lt;/b&gt; `x`\">"), body)
        val stored = w.services.runs.get(UUID.fromString(run.id))!!.screenshotsCommentId
        assertNotNull(stored)
        assertEquals(listOf<Long?>(stored), commentIds, "the same comment is edited")
        assertEquals(1, w.github.actions.count { it == "edit-comment demo-app $stored" })
        assertEquals(listOf("upload demo-app agern-screenshots 2 file(s)", "upload demo-app agern-screenshots 1 file(s)"),
            w.github.actions.filter { it.startsWith("upload ") })
        assertEquals(3, w.github.uploads.getValue("demo-app:agern-screenshots").size)
        assertTrue(w.github.uploads.keys.none { it.endsWith(":${run.branch}") || it.endsWith(":main") })
        // Rounds with only paired screenshots get no caption note.
        assertTrue(prComments(w, run).none { it.startsWith("**Agern: screenshots**") })
    }

    @Test
    fun `a deleted pair comment is created again`() {
        val w = world()
        script(w, changes = { role, round -> role == "code" && round == 0 }, reviewer = { role, round, p ->
            if (role != "ux") return@script
            if (round == 0) attach(w, p, "b.png", png(8, 8), "Shot", "s", "before")
            else assertTrue(w.github.deleteComment("demo-app", currentRun(w).screenshotsCommentId!!))
            attach(w, p, "a.png", png(8, 8), "Shot", "s", "after")
        })
        val run = runToEnd(w)
        assertEquals(1, pairComments(w, run).size)
        assertTrue(pairComments(w, run).single().contains("as of fix round 1"))
    }

    @Test
    fun `without image uploads, or when the upload fails, the comment points at the run page and the run merges`() {
        for (failing in listOf(true, false)) {
            val w = world { it.copy(screenshotPrImages = failing) }
            w.github.failUpload = failing
            script(w, reviewer = { role, _, p ->
                if (role == "ux") attach(w, p, "b.png", png(8, 8), "Shot", "s", "before")
            })
            val run = runToEnd(w)
            val body = pairComments(w, run).single()
            assertTrue(body.contains("| see the run page | not captured |"), body)
            assertFalse(body.contains("<img"), body)
            assertTrue(w.github.uploads.isEmpty())
            if (!failing) assertTrue(w.github.actions.none { it.startsWith("upload ") })
        }
    }

    // ---------------------------------------------------------------- release page

    @Test
    fun `a release issue row counts its run's screenshots`() {
        val w = world()
        val alice = w.user("alice")
        val store = w.services.releaseStore
        val rel = store.create("demo-app", "1.0", "", alice.id)
        store.assign("demo-app", rel.id, listOf(dk.egernet.factory.db.IssueToAssign(1, "One", "bug"), dk.egernet.factory.db.IssueToAssign(2, "Two", "bug")),
            dk.egernet.factory.db.ReleaseActor(alice.id, false))
        val run = w.services.runs.createIfNoActive("demo-app", 1, "One", "bug", 2, alice.id, null)!!
        val st = w.services.runs.createStage(run.id, "ux", 0, "sonnet")
        repeat(2) { w.services.screenshotStore.insert(run.id, st.id, NewScreenshot("s", "image/png", png(4, 4), "x", 4, 4), 12) }
        store.setIssue(rel.id, 1, ReleaseIssueState.RUNNING, null, run.id)
        val issues = store.get(rel.id)!!.toDto().issues
        assertEquals(listOf(2, 0), issues.map { it.screenshots })
    }

    // ---------------------------------------------------------------- configuration

    @Test
    fun `image uploads are switched by FACTORY_SCREENSHOT_PR_IMAGES`() {
        val base = mapOf("FACTORY_MASTER_KEY" to Base64.getEncoder().encodeToString(ByteArray(32)), "FACTORY_GITHUB_ORG" to "o")
        assertTrue(Config.fromEnv(base).screenshotPrImages)
        assertFalse(Config.fromEnv(base + ("FACTORY_SCREENSHOT_PR_IMAGES" to "false")).screenshotPrImages)
        assertTrue(Config.fromEnv(base + ("FACTORY_SCREENSHOT_PR_IMAGES" to "true")).screenshotPrImages)
        val e = assertFailsWith<IllegalArgumentException> { Config.fromEnv(base + ("FACTORY_SCREENSHOT_PR_IMAGES" to "maybe")) }
        assertTrue(e.message!!.contains("FACTORY_SCREENSHOT_PR_IMAGES"))
    }

    @Test
    fun `store refuses mismatched pair and side`() {
        assertFailsWith<IllegalArgumentException> { NewScreenshot("c", "image/png", ByteArray(1), "x", 1, 1, pair = "a") }
        assertNull(NewScreenshot("c", "image/png", ByteArray(1), "x", 1, 1).pair)
    }
}
