package dk.egernet.factory

import dk.egernet.factory.pipeline.Verdicts
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Structured verdicts (docs/ARCHITECTURE.md §6 "Verdicts", "Escalation blockers"): parsing and rendering, pure. */
class VerdictsTest {
    private val approval = setOf("APPROVE", "ESCALATE")
    private val review = setOf("PASS", "CHANGES")

    private fun parse(json: String, allowed: Set<String> = approval, previous: Int = 0) =
        Verdicts.parse(AppJson.parseToJsonElement(json), null, allowed, previous)

    @Test
    fun `a full structured escalation is parsed`() {
        val v = parse(
            """{"verdict":"ESCALATE","summary":"Two reasons.","headline":"  Tests did not run; a decision is needed.  ",
               "blockers":[{"title":"Tests did not run","why":"initdb fails","resolve":"Run them","commands":["./gradlew build","cd web && npm run e2e"]},
                           {"title":"New capability","why":"writes to GitHub","resolve":"Confirm it","decision":true}],
               "evidence":["A: 4 of 4 passed"],"notes":["raw messages"]}""",
        )!!
        assertEquals("ESCALATE", v.verdict)
        assertEquals("Two reasons.", v.summary)
        assertEquals("Tests did not run; a decision is needed.", v.headline)
        assertEquals(2, v.blockers.size)
        assertEquals(listOf("./gradlew build", "cd web && npm run e2e"), v.blockers[0].commands)
        assertFalse(v.blockers[0].decision)
        assertTrue(v.blockers[1].decision)
        assertEquals(listOf("A: 4 of 4 passed"), v.evidence)
        assertEquals(listOf("raw messages"), v.notes)
        assertTrue(v.structuredEscalation)
        val e = v.escalation()!!
        assertEquals("Tests did not run; a decision is needed.", e.headline)
        assertTrue(e.blockers.all { it.state == BlockerState.OPEN && it.check == null })
        assertEquals(2, e.openCount)
    }

    @Test
    fun `a full structured review is parsed, with the composed detail and the diff anchor`() {
        val v = parse(
            """{"verdict":"CHANGES","summary":"s","headline":"One problem.","checked":["routes are admin-only"],
               "findings":[{"severity":"major","file":"src/A.kt","line":120,"endLine":134,"problem":"It leaks.","impact":"Tokens get out.",
                            "reproduce":["Run `curl /x`","See the token"],"fix":"Scrub it.","previous":2}]}""",
            review, previous = 2,
        )!!
        assertEquals("One problem.", v.headline)
        assertEquals(listOf("routes are admin-only"), v.checked)
        val f = v.findings.single()
        assertEquals(120, f.line)
        assertEquals(134, f.endLine)
        assertEquals(2, f.previous)
        assertEquals(
            "It leaks.\n\n**Why it matters:** Tokens get out.\n\n**How to reproduce:**\n1. Run `curl /x`\n2. See the token\n\n**Suggested fix:** Scrub it.",
            f.detail,
        )
        val sha = MessageDigest.getInstance("SHA-256").digest("src/A.kt".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals("diff-$sha", f.diffAnchor)
        assertEquals("- [major] src/A.kt:120-134: ${f.detail}\n", Verdicts.findingLine(f))
        assertFalse(v.structuredEscalation)
    }

    @Test
    fun `the old format is accepted as before`() {
        val a = parse("""{"verdict":"ESCALATE","summary":"Unsure."}""")!!
        assertNull(a.headline)
        assertTrue(a.blockers.isEmpty())
        assertFalse(a.structuredEscalation)
        assertNull(a.escalation())
        assertNull(a.details())
        val r = parse("""{"verdict":"CHANGES","summary":"s","findings":[{"severity":"major","file":"a.kt","detail":"fix it"}]}""", review)!!
        val f = r.findings.single()
        assertEquals(FindingDto("major", "a.kt", "fix it", diffAnchor = Verdicts.diffAnchor("a.kt")), f)
        assertEquals("- [major] a.kt: fix it\n", Verdicts.findingLine(f))
        assertEquals("- [minor] (general): x\n", Verdicts.findingLine(FindingDto("minor", null, "x")))
        // From the result text, as before.
        assertNotNull(Verdicts.parse(null, "Here it is: {\"verdict\":\"PASS\",\"summary\":\"ok\",\"findings\":[]}", review))
        assertNull(parse("""{"verdict":"MAYBE","summary":"s"}"""))
    }

    @Test
    fun `wrong types and long values never make a verdict invalid`() {
        val long = "x".repeat(5000)
        val v = parse(
            """{"verdict":"ESCALATE","summary":"s","headline":42,"evidence":"not a list","notes":[1,"  ","ok",null,"$long"],
               "blockers":[{"title":"   "},{"why":"no title"},"text",{"title":"$long","why":7,"decision":"yes",
                 "commands":["", "echo a\u0000b", 5, "echo ok", "a","b","c","d","e"]}]}""",
        )!!
        assertNull(v.headline)
        assertTrue(v.evidence.isEmpty())
        assertEquals(2, v.notes.size)
        assertEquals(Verdicts.LINE_CAP, v.notes[1].length)
        assertTrue(v.notes[1].endsWith("…"))
        val b = v.blockers.single()
        assertEquals(Verdicts.TITLE_CAP, b.title.length)
        assertNull(b.why)
        assertFalse(b.decision)
        assertEquals(listOf("echo ok", "a", "b", "c", "d"), b.commands)
        // Blockers without a headline: the first blocker's title is the headline.
        assertEquals(b.title, v.escalation()!!.headline)
        val many = parse("""{"verdict":"ESCALATE","summary":"s","blockers":[${(1..15).joinToString(",") { "{\"title\":\"t$it\"}" }}]}""")!!
        assertEquals(Verdicts.MAX_BLOCKERS, many.blockers.size)
    }

    @Test
    fun `finding rules - endLine before line, previous out of range, no problem and no detail`() {
        val v = parse(
            """{"verdict":"CHANGES","summary":"s","findings":[
                 {"severity":"minor","file":"a","line":10,"endLine":5,"problem":"p","previous":3},
                 {"severity":"minor","endLine":5,"problem":"q","previous":0,"line":"7"},
                 {"severity":"nit","file":"b"},
                 {"severity":"major","line":20000000,"detail":"legacy","problem":"   "}]}""",
            review, previous = 2,
        )!!
        assertEquals(3, v.findings.size)
        assertEquals(10, v.findings[0].line)
        assertNull(v.findings[0].endLine)
        assertNull(v.findings[0].previous)
        assertNull(v.findings[1].line)
        assertNull(v.findings[1].endLine)
        assertNull(v.findings[1].previous)
        assertNull(v.findings[1].diffAnchor)
        assertEquals("q", v.findings[1].detail)
        assertEquals("legacy", v.findings[2].detail)
        assertNull(v.findings[2].line)
        assertNull(v.findings[2].problem)
    }

    @Test
    fun `the escalation Markdown block numbers blockers, fences commands and leaves out what is empty`() {
        val e = RunEscalationDto(
            "Head.", evidence = listOf("ran it"), notes = listOf("small thing"),
            blockers = listOf(
                RunBlockerDto("Tests", "they did not run", "run them", listOf("./gradlew build", "npm test")),
                RunBlockerDto("Decide", resolve = "confirm", decision = true),
                RunBlockerDto("Fence", commands = listOf("echo ```x```")),
            ),
        )
        assertEquals(
            "**Blockers**\n" +
                "1. **Tests** — they did not run\n   To resolve: run them\n   ```sh\n   ./gradlew build\n   npm test\n   ```\n" +
                "2. **Decide** (decision)\n   To resolve: confirm\n" +
                "3. **Fence**\n   ````sh\n   echo ```x```\n   ````\n\n" +
                "**Evidence**\n- ran it\n\n**Minor notes**\n- small thing",
            Verdicts.escalationMarkdown(e),
        )
        assertEquals("", Verdicts.escalationMarkdown(RunEscalationDto("Only a headline.")))
        assertEquals("```", Verdicts.fence(listOf("no backticks")))
    }

    @Test
    fun `the merge comment lists each blocker with its state`() {
        val passed = BlockerCheckDto(BlockerCheckState.PASSED, "alice", "t")
        val e = RunEscalationDto(
            "Head.",
            blockers = listOf(
                RunBlockerDto("A", state = BlockerState.RESOLVED, note = "ran them", by = "alice", check = passed),
                RunBlockerDto("B", decision = true, state = BlockerState.CONFIRMED, note = "intended", by = "alice"),
                RunBlockerDto("C"),
                RunBlockerDto("D", state = BlockerState.RESOLVED, by = "bob"),
            ),
        )
        assertEquals(
            "**Agern:** merged with the approval of @alice after the approver escalated. Blockers:\n" +
                "1. ✅ **A** — resolved by @alice: ran them (commands passed in the sandbox)\n" +
                "2. ✅ **B** — decision confirmed by @alice: intended\n" +
                "3. ⚠️ **C** — open when merged\n" +
                "4. ✅ **D** — resolved by @bob",
            Verdicts.mergeComment("alice", e),
        )
    }

    @Test
    fun `previous findings are numbered for the review prompt`() {
        val text = Verdicts.previousFindings(
            listOf(FindingDto("major", "a.kt", "first line\nmore", line = 120), FindingDto("minor", null, "d", problem = "The problem.")),
        )
        assertTrue(text.contains("1. [major] a.kt:120 — first line\n2. [minor] (general) — The problem.\n"), text)
        assertTrue(Verdicts.previousFindings(emptyList()).contains("<your_previous_findings>\n(none)\n</your_previous_findings>"))
    }
}
