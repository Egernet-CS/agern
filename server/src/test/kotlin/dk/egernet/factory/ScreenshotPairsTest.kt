package dk.egernet.factory

import dk.egernet.factory.db.ScreenshotMeta
import dk.egernet.factory.db.StageRecord
import dk.egernet.factory.pipeline.ScreenshotPairs
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure parts of before/after pairs: the spec section, the pairing rule and the comment text. */
class ScreenshotPairsTest {
    private val runId = UUID.fromString("11111111-2222-3333-4444-555555555555")

    private fun stage(role: String, round: Int) =
        StageRecord(UUID.randomUUID(), runId, role, round, "m", "done", "PASS", null, emptyList(), null, null, null)

    private fun shot(st: StageRecord, pair: String?, side: String?, caption: String = "Run page", ref: String? = "main", sha: String? = "abcdef0123456789") =
        ScreenshotMeta(UUID.randomUUID(), runId, st.id, caption, "image/png", 10, "x", 8, 8, Instant.EPOCH, pair, side, sha, ref)

    @Test
    fun `the section is found by its heading, outside code fences`() {
        assertTrue(ScreenshotPairs.hasReproSection("# Spec\n## Reproduce in the UI\nx"))
        assertTrue(ScreenshotPairs.hasReproSection("##  reproduce in the ui  \nx"))
        assertFalse(ScreenshotPairs.hasReproSection("### Reproduce in the UI\n"))
        assertFalse(ScreenshotPairs.hasReproSection("## Reproduce in the UI please\n"))
        assertFalse(ScreenshotPairs.hasReproSection("```\n## Reproduce in the UI\n```\n"))
        assertFalse(ScreenshotPairs.hasReproSection(null))
    }

    @Test
    fun `the pairing rule matches each after with the latest before at or below its round, per role`() {
        val ux0 = stage("ux", 0); val ux1 = stage("ux", 1); val ux2 = stage("ux", 2); val ui0 = stage("ui-design", 0)
        val b0 = shot(ux0, "p", "before"); val a0 = shot(ux0, "p", "after")
        val a1 = shot(ux1, "p", "after")
        val b2 = shot(ux2, "p", "before"); val a2 = shot(ux2, "p", "after")
        val uiB = shot(ui0, "p", "before")
        val q = shot(ux1, "q", "before")
        val plain = shot(ux0, null, null)
        val stages = listOf(ux0, ui0, ux1, ux2)
        val pairs = ScreenshotPairs.pairs(stages, listOf(uiB, b0, a0, plain, a1, q, b2, a2))
        assertEquals(listOf("ux" to "p", "ux" to "q", "ui-design" to "p"), pairs.map { it.role to it.id })
        val p = pairs[0]
        assertEquals(listOf(0, 1, 2), p.rounds.map { it.round })
        assertEquals(listOf(b0, b0, b2), p.rounds.map { it.before })
        assertEquals(listOf(a0, a1, a2), p.rounds.map { it.after })
        assertEquals(q, pairs[1].latest.before); assertNull(pairs[1].latest.after)
        assertEquals(uiB, pairs[2].latest.before); assertNull(pairs[2].latest.after)
    }

    private val cfg = Config(masterKey = ByteArray(32), githubOrg = "o", publicUrl = "https://agern.example.com")

    @Test
    fun `the comment has a table per pair with labels, escaping and fallbacks`() {
        val ux0 = stage("ux", 0)
        val caption = "A | <b> `code` @someone [x]"
        val b = shot(ux0, "p", "before", caption)
        val a = shot(ux0, "p", "after", caption, ref = "factory/issue-1", sha = null)
        val lone = shot(ux0, "q", "before", "Lone", ref = null, sha = null)
        val pairs = ScreenshotPairs.pairs(listOf(ux0), listOf(b, a, lone))
        val text = ScreenshotPairs.commentText(cfg, "demo", runId, 0, pairs, mapOf(b.id to "https://github.com/o/demo/blob/s/x.png?raw=true"))
        assertTrue(text.startsWith("**Agern: before/after screenshots** — 2 pairs, as of build. Full size and earlier rounds: " +
            "https://agern.example.com/p/demo/runs/$runId#screenshots.\n\n"), text)
        assertTrue(text.contains("**A \\| &lt;b&gt; \\`code\\` @​someone \\[x\\]** · ux\n\n" +
            "| Before (`main` @ `abcdef0`) | After (`factory/issue-1`) |\n| --- | --- |\n" +
            "| <img src=\"https://github.com/o/demo/blob/s/x.png?raw=true\" width=\"420\" alt=\"Before: A &#124; &lt;b&gt; `code` @​someone [x]\"> | see the run page |"), text)
        assertTrue(text.contains("**Lone** · ux\n\n| Before | After |\n| --- | --- |\n| see the run page | not captured |"), text)
        // Every table row has exactly three unescaped pipes.
        text.lines().filter { it.startsWith("| ") }.forEach { assertEquals(3, Regex("(?<!\\\\)\\|").findAll(it.replace("&#124;", "")).count(), it) }
        assertEquals(1, ScreenshotPairs.commentText(cfg, "demo", runId, 2, pairs.take(1), emptyMap()).let { Regex("1 pair, as of fix round 2").findAll(it).count() })
    }

    @Test
    fun `an internal address is never published`() {
        val internal = cfg.copy(publicUrl = "http://localhost:8080")
        val ux0 = stage("ux", 0)
        val text = ScreenshotPairs.commentText(internal, "demo", runId, 0, ScreenshotPairs.pairs(listOf(ux0), listOf(shot(ux0, "p", "before"))), emptyMap())
        assertFalse(text.contains("localhost"), text)
        assertTrue(text.contains("the page of run `$runId` in Agern"), text)
    }

    @Test
    fun `the role prompts describe the pair rules`() {
        fun prompt(name: String) = javaClass.getResource("/prompts/$name.md")!!.readText()
        val spec = prompt("spec-writer")
        assertTrue(spec.contains("## Reproduce in the UI"))
        assertTrue(spec.contains("For an issue of kind **bug**, decide whether the bug is visible in a UI"))
        for (role in listOf("ux", "ui-design")) {
            val text = prompt(role)
            assertTrue(text.contains("### Before/after pairs"), role)
            assertTrue(text.contains("`factory_attach_screenshot { path, caption, pair, side }`"), role)
        }
    }
}
