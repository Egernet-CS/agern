package dk.egernet.factory.pipeline

import dk.egernet.factory.Config
import dk.egernet.factory.REVIEWER_ROLES
import dk.egernet.factory.agent.Screenshots
import dk.egernet.factory.db.NewScreenshot
import dk.egernet.factory.db.ScreenshotMeta
import dk.egernet.factory.db.StageRecord
import java.util.UUID

/**
 * Before/after screenshot pairs (docs/ARCHITECTURE.md §6 "Screenshots"): the spec's `## Reproduce in the UI` section,
 * the pairing rule and the pull request comment. Pure; the web's `components/screenshots/model.ts` implements the same
 * pairing rule.
 *
 * Pairing rule: pair ids are scoped to (run, role). An `after` in a stage of role R and round N belongs with the
 * `before` of role R and the same pair id whose stage round is the greatest one ≤ N; ties go to the later stage row.
 */
object ScreenshotPairs {
    /** The branch of the pull request's repository the images of the comment are uploaded to. */
    const val BRANCH = "agern-screenshots"
    const val COMMENT_TITLE = "**Agern: before/after screenshots**"
    const val IMAGE_WIDTH = 420

    private val HEADING = Regex("""^##\s+Reproduce in the UI\s*$""", RegexOption.IGNORE_CASE)
    private val FENCE = Regex("""^\s{0,3}(```|~~~)""")
    private val SAFE_REF = Regex("""^[A-Za-z0-9._/+-]+$""")

    /** Whether [spec] has a `## Reproduce in the UI` heading outside fenced code blocks. */
    fun hasReproSection(spec: String?): Boolean {
        var inFence = false
        for (line in spec?.lines() ?: return false) {
            if (FENCE.containsMatchIn(line)) { inFence = !inFence; continue }
            if (!inFence && HEADING.matches(line.trim())) return true
        }
        return false
    }

    /** One round of a pair: its [after] (null: not captured) with the [before] it pairs with. */
    data class Round(val round: Int, val before: ScreenshotMeta, val after: ScreenshotMeta?)

    /** A pair of [role] with its [rounds] in round order: one per round with an after, or the latest before alone. */
    data class Pair(val role: String, val id: String, val rounds: List<Round>) {
        /** The round the run page and the comment show: the latest with an after, else the before alone. */
        val latest: Round get() = rounds.last()
    }

    private data class Placed(val shot: ScreenshotMeta, val round: Int, val stageIndex: Int, val order: Int)

    /**
     * The pairs of a run: ux pairs first, then ui-design (reviewer order), each in the order its first `before` was
     * attached. [shots] are in attach order, [stages] in the order of [dk.egernet.factory.db.RunStore.stages].
     */
    fun pairs(stages: List<StageRecord>, shots: List<ScreenshotMeta>): List<Pair> {
        val stageAt = stages.withIndex().associate { (i, s) -> s.id to (s to i) }
        val placed = shots.withIndex().mapNotNull { (i, m) ->
            if (m.pair == null || m.side == null) return@mapNotNull null
            val (st, idx) = stageAt[m.stageId] ?: return@mapNotNull null
            st.role to Placed(m, st.round, idx, i)
        }
        return REVIEWER_ROLES.flatMap { role ->
            val mine = placed.filter { it.first == role }.map { it.second }
            val ids = mine.filter { it.shot.side == NewScreenshot.BEFORE }.map { it.shot.pair!! }.distinct()
            ids.map { id ->
                val befores = mine.filter { it.shot.pair == id && it.shot.side == NewScreenshot.BEFORE }
                val afters = mine.filter { it.shot.pair == id && it.shot.side == NewScreenshot.AFTER }
                // The latest after of each round, with its before by the pairing rule.
                val rounds = afters.groupBy { it.round }.toSortedMap().mapNotNull { (round, list) ->
                    val after = list.maxWith(compareBy({ it.stageIndex }, { it.order }))
                    matchBefore(befores, after.round)?.let { Round(round, it.shot, after.shot) }
                }
                val alone = befores.maxWith(compareBy({ it.round }, { it.stageIndex }, { it.order }))
                Pair(role, id, rounds.ifEmpty { listOf(Round(alone.round, alone.shot, null)) })
            }
        }
    }

    private fun matchBefore(befores: List<Placed>, round: Int): Placed? =
        befores.filter { it.round <= round }.maxWithOrNull(compareBy({ it.round }, { it.stageIndex }, { it.order }))

    /** The column label: `Before (<ref> @ <sha7>)`, `Before (<ref>)` without a commit, `Before` without both. */
    fun label(side: String, shot: ScreenshotMeta?, code: Boolean = false): String {
        val name = if (side == NewScreenshot.BEFORE) "Before" else "After"
        val ref = shot?.refName ?: return name
        val r = if (code) codeOrText(ref) else ref
        val sha = shot.commitSha?.take(7)
        return if (sha == null) "$name ($r)" else "$name ($r @ ${if (code) "`$sha`" else sha})"
    }

    private fun codeOrText(s: String) = if (SAFE_REF.matches(s)) "`$s`" else escape(s)

    /**
     * [s] for Markdown text in a table: HTML special characters as entities, Markdown special characters (`|`
     * included) backslash-escaped, and a zero-width space after every `@`, so nobody is mentioned.
     */
    fun escape(s: String): String = buildString {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '@' -> append("@​")
                '\\', '`', '*', '_', '[', ']', '#', '!', '|', '~' -> append('\\').append(c)
                else -> append(c)
            }
        }
    }

    /** [s] inside a double-quoted HTML attribute within a table cell. */
    fun attr(s: String): String = buildString {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '"' -> append("&quot;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '|' -> append("&#124;")
                '@' -> append("@​")
                else -> append(c)
            }
        }
    }

    /** The screenshots the comment shows for [pairs]: each pair's latest after and its before. */
    fun shown(pairs: List<Pair>): List<ScreenshotMeta> = pairs.flatMap { listOfNotNull(it.latest.before, it.latest.after) }

    /**
     * The pull request comment for [pairs] as of review [round]: one caption line and two-column table per pair. [urls]
     * maps a screenshot to its uploaded image; one without shows "see the run page". The run page is named with
     * [Config.pageRef], so an internal address is never published.
     */
    fun commentText(cfg: Config, repo: String, runId: UUID, round: Int, pairs: List<Pair>, urls: Map<UUID, String>): String {
        val ref = cfg.pageRef("p/$repo/runs/$runId#screenshots", "the page of run `$runId`")
        val n = pairs.size
        fun cell(side: String, shot: ScreenshotMeta?, caption: String): String = when {
            shot == null -> "not captured"
            urls[shot.id] != null ->
                "<img src=\"${attr(urls.getValue(shot.id))}\" width=\"$IMAGE_WIDTH\" alt=\"${attr("${label(side, null)}: $caption")}\">"
            else -> "see the run page"
        }
        val blocks = pairs.joinToString("\n\n") { p ->
            val r = p.latest
            val caption = r.before.caption
            "**${escape(caption)}** · ${escape(p.role)}\n\n" +
                "| ${label(NewScreenshot.BEFORE, r.before, code = true)} | ${label(NewScreenshot.AFTER, r.after, code = true)} |\n" +
                "| --- | --- |\n" +
                "| ${cell(NewScreenshot.BEFORE, r.before, caption)} | ${cell(NewScreenshot.AFTER, r.after, r.after?.caption ?: caption)} |"
        }
        return "$COMMENT_TITLE — $n ${if (n == 1) "pair" else "pairs"}, as of ${Screenshots.roundName(round)}. " +
            "Full size and earlier rounds: $ref.\n\n$blocks"
    }

    /** Where an image of [runId] is uploaded on [BRANCH]. */
    fun uploadPath(runId: UUID, shot: ScreenshotMeta) = "$runId/${shot.id}.${Screenshots.extension(shot.mediaType)}"
}
