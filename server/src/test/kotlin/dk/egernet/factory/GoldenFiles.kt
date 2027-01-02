package dk.egernet.factory

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Replaces what differs between two runs of the same scenario by placeholders, numbered in the order they first appear.
 * One instance covers one scenario: the same id gets the same placeholder in everything it is applied to.
 * [runIds]: the runs in the order they were created (`<run-1>`, …).
 */
internal class GoldenNormalizer(private val runIds: List<UUID>, private val dataDir: Path? = null) {
    private val ids = LinkedHashMap<String, String>()
    private val shas = LinkedHashMap<String, String>()

    fun apply(text: String): String {
        var t = text
        if (dataDir != null) t = t.replace(dataDir.toString(), "<data>")
        t = TEMP_DIR.replace(t, "<tmp>")
        t = MCP_TOKEN.replace(t, "<token>")
        t = UNTRUSTED_TAG.replace(t, "untrusted_<random>")
        t = TIMESTAMP.replace(t, "<time>")
        t = UUID_RE.replace(t) { m ->
            val run = runIds.indexOfFirst { it.toString() == m.value }
            if (run >= 0) "<run-${run + 1}>" else ids.getOrPut(m.value) { "<id-${ids.size + 1}>" }
        }
        runIds.forEachIndexed { i, id ->
            t = t.replace(Regex("(?<![0-9a-f])${id.toString().take(8)}(?![0-9a-f])"), "<run-${i + 1}-short>")
        }
        t = SHA.replace(t) { m -> shas.getOrPut(m.value) { "<sha-${shas.size + 1}>" } }
        // Only the abbreviations of a commit that is known, and of one only: other hexadecimal words stay as they are.
        t = HEX_WORD.replace(t) { m -> shas.keys.singleOrNull { it.startsWith(m.value) }?.let(shas::getValue) ?: m.value }
        return t
    }

    companion object {
        /** The random directory of [Files.createTempDirectory], without what is inside it. */
        val TEMP_DIR = Regex(Regex.escape(System.getProperty("java.io.tmpdir").trimEnd('/')) + "/[A-Za-z_.-]*[0-9]{6,}[A-Za-z0-9_-]*")
        val MCP_TOKEN = Regex("agern_mcp_[A-Za-z0-9_-]+")
        val UNTRUSTED_TAG = Regex("untrusted_[0-9a-f]{24}")
        val TIMESTAMP = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2}(\\.[0-9]+)?)?(Z|[+-][0-9]{2}:?[0-9]{2})")
        val UUID_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA = Regex("(?<![0-9a-zA-Z])[0-9a-f]{40}(?![0-9a-zA-Z])")
        private val HEX_WORD = Regex("(?<![0-9a-zA-Z])[0-9a-f]{7,39}(?![0-9a-zA-Z])")
    }
}

/**
 * The golden files below [root]: `<scenario>.txt`, and what scenarios share (`system/`, `schema/`), which a scenario file
 * names as `golden/<path>`. With [update] they are rewritten instead of compared (server/README.md "Golden files").
 */
internal class GoldenFiles(private val root: Path, private val update: Boolean) {
    /** The shared files the scenarios of this JVM produced: path to (scenario, content). */
    private val shared = ConcurrentHashMap<String, Pair<String, String>>()

    /** Compares (or rewrites) [files], path to content, as produced by [scenario]. Every problem is in the one error thrown. */
    fun check(scenario: String, files: Map<String, String>) {
        val problems = mutableListOf<String>()
        for ((path, content) in files) {
            leaks(content).takeIf { it.isNotEmpty() }?.let {
                problems += "$root/$path would contain ${it.joinToString(", ")}. An update does not help: " +
                    "let GoldenNormalizer replace the value, or keep it out of the recording."
            }
            if (path == "$scenario.txt") continue
            val (other, before) = shared.putIfAbsent(path, scenario to content) ?: continue
            if (before != content) {
                problems += "The scenarios '$other' and '$scenario' produce different content for the shared file $root/$path:\n" +
                    unifiedDiff("$path ($other)", "$path ($scenario)", before, content) +
                    "\nAn update does not help: if both are right, give the variant a file name of its own in GoldenRecorder."
            }
        }
        // Only files that are missing or differ can be put right by an update.
        val updatable = problems.isEmpty()
        if (updatable) for ((path, content) in files) {
            val file = root.resolve(path)
            val before = if (Files.exists(file)) Files.readString(file) else null
            when {
                before == content -> {}
                update -> { Files.createDirectories(file.parent); Files.writeString(file, content) }
                before == null -> problems += "The golden file $file does not exist."
                else -> problems += "The pipeline no longer does what $file says:\n" + unifiedDiff("$file (golden)", "$file (now)", before, content)
            }
        }
        if (problems.isNotEmpty()) {
            val hint = if (updatable) "\n\nOnly if the change is intended, update the files with:\n  $UPDATE_COMMAND" else ""
            throw AssertionError("Golden scenario '$scenario':\n\n${problems.joinToString("\n\n")}$hint")
        }
    }

    /** Every file below [root], as a path relative to it. */
    fun all(): List<String> = if (!Files.isDirectory(root)) emptyList()
        else Files.walk(root).use { s -> s.filter { Files.isRegularFile(it) }.map { root.relativize(it).joinToString("/") }.sorted().toList() }

    fun read(path: String): String = Files.readString(root.resolve(path))

    /** The files that belong to none of [scenarios]: neither a scenario's own nor named in the file of one. */
    fun unused(scenarios: Collection<String>): List<String> {
        val own = scenarios.map { "$it.txt" }
        val present = all()
        val named = own.filter { it in present }.flatMap { f -> REFERENCE.findAll(read(f)).map { it.groupValues[1] }.toList() }
        return present - own.toSet() - named.toSet()
    }

    companion object {
        const val UPDATE_COMMAND = "GOLDEN_UPDATE=true ./gradlew :server:test --tests '*GoldenPipelineTest' --rerun"
        private val REFERENCE = Regex("golden/((?:system|schema)/[a-z-]+\\.(?:txt|json))")

        /** The files in the source tree (Gradle runs the tests in `server/`), not the copies among the test's resources. */
        val project = GoldenFiles(Path.of("src/test/resources/golden"), System.getenv("GOLDEN_UPDATE") == "true")

        /** What must never be in a committed file. */
        private val FORBIDDEN = mapOf(
            "a UUID" to GoldenNormalizer.UUID_RE, "a timestamp" to GoldenNormalizer.TIMESTAMP,
            "a path in the temp directory" to GoldenNormalizer.TEMP_DIR, "an MCP token" to Regex("agern_mcp_"),
            "a Claude credential" to Regex("sk-ant-"), "a GitHub token" to Regex("\\bfake-(alice|bob|root)\\b"),
        )
        fun leaks(text: String): List<String> = FORBIDDEN.filterValues { it.containsMatchIn(text) }.keys.toList()
    }
}

/** A line of a diff: kept (' '), only in the old text ('-') or only in the new one ('+'). */
private class DiffLine(val tag: Char, val text: String)

/** More cells than this are not compared line by line: the whole changed part is shown as replaced. */
private const val MAX_DIFF_CELLS = 25_000_000L

private fun diffLines(a: List<String>, b: List<String>): List<DiffLine> {
    var start = 0
    while (start < a.size && start < b.size && a[start] == b[start]) start++
    var end = 0
    while (end < a.size - start && end < b.size - start && a[a.size - 1 - end] == b[b.size - 1 - end]) end++
    val x = a.subList(start, a.size - end)
    val y = b.subList(start, b.size - end)
    val middle = mutableListOf<DiffLine>()
    if (x.size.toLong() * y.size > MAX_DIFF_CELLS) {
        x.mapTo(middle) { DiffLine('-', it) }
        y.mapTo(middle) { DiffLine('+', it) }
    } else {
        // common[i][j]: the length of the longest common subsequence of x from i and y from j.
        val common = Array(x.size + 1) { IntArray(y.size + 1) }
        for (i in x.indices.reversed()) for (j in y.indices.reversed()) {
            common[i][j] = if (x[i] == y[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
        var i = 0
        var j = 0
        while (i < x.size || j < y.size) {
            when {
                i < x.size && j < y.size && x[i] == y[j] -> { middle += DiffLine(' ', x[i]); i++; j++ }
                i < x.size && (j == y.size || common[i + 1][j] >= common[i][j + 1]) -> middle += DiffLine('-', x[i++])
                else -> middle += DiffLine('+', y[j++])
            }
        }
    }
    return a.take(start).map { DiffLine(' ', it) } + middle + a.takeLast(end).map { DiffLine(' ', it) }
}

/** A unified diff with three lines of context, cut after [maxLines] lines with a note. */
internal fun unifiedDiff(oldName: String, newName: String, old: String, new: String, maxLines: Int = 200): String {
    val context = 3
    val lines = diffLines(old.lines(), new.lines())
    val out = mutableListOf("--- $oldName", "+++ $newName")
    var oldLine = 1
    var newLine = 1
    var i = 0
    while (i < lines.size) {
        val change = (i until lines.size).firstOrNull { lines[it].tag != ' ' } ?: break
        val from = maxOf(i, change - context)
        var last = change
        for (k in change until lines.size) {
            if (lines[k].tag != ' ') last = k else if (k - last > 2 * context) break
        }
        val to = minOf(lines.size, last + context + 1)
        oldLine += from - i
        newLine += from - i
        val hunk = lines.subList(from, to)
        val oldCount = hunk.count { it.tag != '+' }
        val newCount = hunk.count { it.tag != '-' }
        out += "@@ -$oldLine,$oldCount +$newLine,$newCount @@"
        hunk.mapTo(out) { "${it.tag}${it.text}" }
        oldLine += oldCount
        newLine += newCount
        i = to
    }
    if (out.size <= maxLines) return out.joinToString("\n")
    return (out.take(maxLines) + "… (${out.size - maxLines} more lines of the diff left out)").joinToString("\n")
}
