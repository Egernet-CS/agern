package dk.egernet.factory.pipeline

import dk.egernet.factory.AppJson
import dk.egernet.factory.BlockerState
import dk.egernet.factory.EscalationBlockerDto
import dk.egernet.factory.FindingDto
import dk.egernet.factory.RunBlockerDto
import dk.egernet.factory.RunEscalationDto
import dk.egernet.factory.StageDetailsDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

/**
 * A verdict of a reviewer or the approver (docs/ARCHITECTURE.md §6 "Verdicts"). [verdict], [summary] and [findings] are
 * the old format; the rest is optional structure: [headline] (one sentence), [checked] (reviewers: verified and fine),
 * and for the approver [blockers], [evidence] and [notes].
 */
data class Verdict(
    val verdict: String, val summary: String, val findings: List<FindingDto>,
    val headline: String? = null,
    val checked: List<String> = emptyList(),
    val blockers: List<EscalationBlockerDto> = emptyList(),
    val evidence: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
) {
    /** An approver verdict that creates an escalation with blockers: `ESCALATE` with a headline or a blocker. */
    val structuredEscalation: Boolean get() = verdict == "ESCALATE" && (headline != null || blockers.isNotEmpty())

    /** What `stages.details` stores for this verdict; null when it has no structure. */
    fun details(): StageDetailsDto? =
        if (headline == null && checked.isEmpty() && blockers.isEmpty() && evidence.isEmpty() && notes.isEmpty()) null
        else StageDetailsDto(headline, checked, blockers, evidence, notes)

    /** The run's escalation for a [structuredEscalation], every blocker open; null otherwise. */
    fun escalation(): RunEscalationDto? = if (!structuredEscalation) null else RunEscalationDto(
        headline = headline ?: blockers.first().title,
        evidence = evidence, notes = notes,
        blockers = blockers.map { RunBlockerDto(it.title, it.why, it.resolve, it.commands, it.decision) },
    )
}

/**
 * Parsing and rendering of structured verdicts: the schemas handed to `--json-schema`, the parser with its caps, the
 * composed finding text, the diff anchor, and the Markdown of an escalation for GitHub. Pure.
 */
object Verdicts {
    const val HEADLINE_CAP = 300
    const val MAX_BLOCKERS = 10
    const val TITLE_CAP = 200
    const val BLOCKER_TEXT_CAP = 1000
    const val MAX_COMMANDS = 5
    const val COMMAND_CAP = 1000
    const val MAX_LINES = 20
    const val LINE_CAP = 500
    const val PROBLEM_CAP = 500
    const val FINDING_TEXT_CAP = 2000
    const val MAX_STEPS = 10
    const val STEP_CAP = 2000
    const val MAX_LINE_NUMBER = 10_000_000

    /** The owner's note on a blocker, or a decision's text. */
    const val NOTE_CAP = 2000

    /** The stored output tail of one command of a blocker check. */
    const val CHECK_OUTPUT_CAP = 4000

    private const val LIST = """{"type":"array","items":{"type":"string"}}"""

    val REVIEW = """{"type":"object","additionalProperties":false,"properties":{""" +
        """"verdict":{"type":"string","enum":["PASS","CHANGES"]},""" +
        """"summary":{"type":"string"},""" +
        """"headline":{"type":"string"},""" +
        """"checked":$LIST,""" +
        """"findings":{"type":"array","items":{"type":"object","additionalProperties":false,"properties":{""" +
        """"severity":{"type":"string","enum":["blocker","major","minor","nit"]},""" +
        """"file":{"type":["string","null"]},""" +
        """"line":{"type":["integer","null"]},"endLine":{"type":["integer","null"]},""" +
        """"problem":{"type":"string"},"impact":{"type":"string"},"reproduce":$LIST,"fix":{"type":"string"},""" +
        """"previous":{"type":["integer","null"]},""" +
        """"detail":{"type":"string"}},"required":["severity"]}}},""" +
        """"required":["verdict","summary","findings"]}"""

    val APPROVAL = """{"type":"object","additionalProperties":false,"properties":{""" +
        """"verdict":{"type":"string","enum":["APPROVE","ESCALATE"]},"summary":{"type":"string"},""" +
        """"headline":{"type":"string"},""" +
        """"blockers":{"type":"array","items":{"type":"object","additionalProperties":false,"properties":{""" +
        """"title":{"type":"string"},"why":{"type":"string"},"resolve":{"type":"string"},"commands":$LIST,""" +
        """"decision":{"type":"boolean"}},"required":["title"]}},""" +
        """"evidence":$LIST,"notes":$LIST},""" +
        """"required":["verdict","summary"]}"""

    /**
     * The first candidate of [structuredOutput] and [resultText] (whole, then its first `{…}`) whose `verdict` is in
     * [allowed]; null when there is none. Structured fields never make a verdict invalid: wrong types are ignored,
     * invalid list entries dropped, long text cut. [previousCount]: how many findings the review prompt listed as the
     * role's previous findings (a `previous` outside 1..that is dropped).
     */
    fun parse(structuredOutput: JsonElement?, resultText: String?, allowed: Set<String>, previousCount: Int = 0): Verdict? {
        val candidates = mutableListOf<JsonElement>()
        structuredOutput?.let { candidates += it }
        resultText?.let { t ->
            runCatching { candidates += AppJson.parseToJsonElement(t.trim()) }
            Regex("\\{[\\s\\S]*}").find(t)?.let { m -> runCatching { candidates += AppJson.parseToJsonElement(m.value) } }
        }
        for (c in candidates) {
            val o = c as? JsonObject ?: continue
            val verdict = str(o["verdict"])?.uppercase() ?: continue
            if (verdict !in allowed) continue
            val summary = (o["summary"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            val findings = (o["findings"] as? JsonArray)?.mapNotNull { finding(it, previousCount) }.orEmpty()
            val blockers = (o["blockers"] as? JsonArray)?.mapNotNull { blocker(it) }.orEmpty().take(MAX_BLOCKERS)
            return Verdict(
                verdict, summary, findings,
                headline = text(o["headline"], HEADLINE_CAP),
                checked = lines(o["checked"], MAX_LINES, LINE_CAP),
                blockers = blockers,
                evidence = lines(o["evidence"], MAX_LINES, LINE_CAP),
                notes = lines(o["notes"], MAX_LINES, LINE_CAP),
            )
        }
        return null
    }

    private fun finding(e: JsonElement, previousCount: Int): FindingDto? {
        val o = e as? JsonObject ?: return null
        val problem = text(o["problem"], PROBLEM_CAP)
        val legacy = text(o["detail"], null)
        if (problem == null && legacy == null) return null
        val impact = text(o["impact"], FINDING_TEXT_CAP)
        val reproduce = lines(o["reproduce"], MAX_STEPS, STEP_CAP)
        val fix = text(o["fix"], FINDING_TEXT_CAP)
        val file = text(o["file"], null)
        val line = int(o["line"])
        val endLine = int(o["endLine"])?.takeIf { line != null && it >= line }
        val previous = int(o["previous"])?.takeIf { it in 1..previousCount }
        return FindingDto(
            severity = text(o["severity"], null) ?: "minor",
            file = file,
            detail = legacy ?: composeDetail(problem, impact, reproduce, fix),
            line = line, endLine = endLine, problem = problem, impact = impact, reproduce = reproduce, fix = fix,
            previous = previous, diffAnchor = file?.let { diffAnchor(it) },
        )
    }

    private fun blocker(e: JsonElement): EscalationBlockerDto? {
        val o = e as? JsonObject ?: return null
        val title = text(o["title"], TITLE_CAP) ?: return null
        val commands = (o["commands"] as? JsonArray)?.mapNotNull { c ->
            str(c)?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it }?.let { cap(it, COMMAND_CAP) }
        }.orEmpty().take(MAX_COMMANDS)
        val decision = (o["decision"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false
        return EscalationBlockerDto(title, text(o["why"], BLOCKER_TEXT_CAP), text(o["resolve"], BLOCKER_TEXT_CAP), commands, decision)
    }

    /** A JSON string's content, or null for anything else. */
    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** A trimmed, non-blank string capped at [cap] (null: no cap); null when absent, blank or not a string. */
    private fun text(e: JsonElement?, cap: Int?): String? {
        val t = str(e)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (cap == null) t else cap(t, cap)
    }

    /** The valid entries of a string list, at most [max], each capped at [cap]. */
    private fun lines(e: JsonElement?, max: Int, cap: Int): List<String> =
        (e as? JsonArray)?.mapNotNull { text(it, cap) }.orEmpty().take(max)

    /** An integer in 1..[MAX_LINE_NUMBER], or null. */
    private fun int(e: JsonElement?): Int? {
        val p = (e as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
        val n = p.longOrNull ?: return null
        return n.takeIf { it in 1..MAX_LINE_NUMBER }?.toInt()
    }

    /** [s] cut to at most [max] characters, ending with `…` when cut. */
    fun cap(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1).trimEnd() + "…"

    /** The free text of a structured finding, for every consumer of [FindingDto.detail]. */
    fun composeDetail(problem: String?, impact: String?, reproduce: List<String>, fix: String?): String = buildList {
        problem?.let { add(it) }
        impact?.let { add("**Why it matters:** $it") }
        if (reproduce.isNotEmpty()) add("**How to reproduce:**\n" + reproduce.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n"))
        fix?.let { add("**Suggested fix:** $it") }
    }.joinToString("\n\n")

    /** GitHub's anchor of [path] in a pull request's files view: `diff-` and the hex SHA-256 of the path. */
    fun diffAnchor(path: String): String =
        "diff-" + MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Where a finding is: `file`, `file:line`, `file:line-endLine`, or `(general)`. */
    fun location(f: FindingDto): String {
        val file = f.file ?: return "(general)"
        val line = f.line ?: return file
        return if (f.endLine != null && f.endLine != line) "$file:$line-${f.endLine}" else "$file:$line"
    }

    /** One finding as the agents' prompts list it: `- [sev] <location>: <detail>`. */
    fun findingLine(f: FindingDto): String = "- [${f.severity}] ${location(f)}: ${f.detail}\n"

    /** A reviewer's verdict in the agents' prompts: the headline (when there is one), the summary, then the findings. */
    fun reviewBlock(heading: String, headline: String?, summary: String?, findings: List<FindingDto>): String = buildString {
        append(heading).append('\n')
        headline?.let { append(it).append('\n') }
        append(summary.orEmpty()).append('\n')
        findings.forEach { append(findingLine(it)) }
    }

    /** The numbered list of a role's previous findings in a review prompt; `(none)` when there are none. */
    fun previousFindings(findings: List<FindingDto>): String = buildString {
        append("<your_previous_findings>\n")
        if (findings.isEmpty()) append("(none)\n")
        findings.forEachIndexed { i, f ->
            val what = f.problem ?: f.detail.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            append("${i + 1}. [${f.severity}] ${location(f)} — ${cap(what, PROBLEM_CAP)}\n")
        }
        append("</your_previous_findings>\n")
        append("For each finding that is the same problem as one of these, set `previous` to its number. Leave `previous` out ")
        append("for new problems. Do not repeat findings that are fixed.\n")
    }

    /** The order of the severities, most severe first; anything else after them. */
    fun severityRank(s: String): Int = when (s) { "blocker" -> 0; "major" -> 1; "minor" -> 2; "nit" -> 3; else -> 4 }

    /** A code fence for [lines]: backticks one longer than the longest backtick run in them, at least three. */
    fun fence(lines: List<String>): String {
        val longest = lines.maxOfOrNull { l -> Regex("`+").findAll(l).maxOfOrNull { it.value.length } ?: 0 } ?: 0
        return "`".repeat(maxOf(3, longest + 1))
    }

    /** The Markdown block of an escalation for GitHub: numbered blockers with their commands, evidence, minor notes. */
    fun escalationMarkdown(e: RunEscalationDto): String {
        val parts = mutableListOf<String>()
        if (e.blockers.isNotEmpty()) parts += buildString {
            append("**Blockers**\n")
            e.blockers.forEachIndexed { i, b ->
                append("${i + 1}. **${oneLine(b.title)}**")
                if (b.decision) append(" (decision)")
                b.why?.let { append(" — ").append(oneLine(it)) }
                append('\n')
                b.resolve?.let { append("   To resolve: ").append(oneLine(it)).append('\n') }
                if (b.commands.isNotEmpty()) {
                    val f = fence(b.commands)
                    append("   ").append(f).append("sh\n")
                    b.commands.forEach { c -> c.lines().forEach { append("   ").append(it).append('\n') } }
                    append("   ").append(f).append('\n')
                }
            }
        }.trimEnd()
        if (e.evidence.isNotEmpty()) parts += "**Evidence**\n" + e.evidence.joinToString("\n") { "- ${oneLine(it)}" }
        if (e.notes.isNotEmpty()) parts += "**Minor notes**\n" + e.notes.joinToString("\n") { "- ${oneLine(it)}" }
        return parts.joinToString("\n\n")
    }

    /** The pull request comment after a human-approved merge of a run with blockers. */
    fun mergeComment(approver: String, e: RunEscalationDto): String = buildString {
        append("**Agern:** merged with the approval of @$approver after the approver escalated. Blockers:\n")
        e.blockers.forEachIndexed { i, b ->
            val note = b.note?.let { ": ${oneLine(it)}" }.orEmpty()
            val line = when (b.state) {
                BlockerState.RESOLVED -> "✅ **${oneLine(b.title)}** — resolved by @${b.by ?: "?"}$note"
                BlockerState.CONFIRMED -> "✅ **${oneLine(b.title)}** — decision confirmed by @${b.by ?: "?"}$note"
                else -> "⚠️ **${oneLine(b.title)}** — open when merged"
            }
            append("${i + 1}. ").append(line)
            if (b.check?.state == dk.egernet.factory.BlockerCheckState.PASSED) append(" (commands passed in the sandbox)")
            append('\n')
        }
    }.trimEnd()

    /** Text kept on one list line: line breaks become spaces. */
    private fun oneLine(s: String): String = s.replace(Regex("\\s*\\r?\\n\\s*"), " ").trim()
}
