package dk.egernet.factory.security

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Takes secrets out of text before it is stored, sent to a browser or logged (docs/ARCHITECTURE.md §4 "Redaction"): the
 * values in use ([register]), plain and in the encodings they usually travel in, and anything that looks like a well-known
 * kind of token or a private key. A safety net, not a boundary: an agent that wants to can write a secret in a form nothing
 * here knows. What an agent must not have, it must not be given.
 *
 * One pass over the text: a table tells from three characters whether anything can start there, so large output costs little.
 */
class Redactor {
    private sealed interface Rule { val start: String }
    /** Exactly [start]; [encoded]: a piece of base64, whose neighbours belong to it. */
    private class Known(override val start: String, val encoded: Boolean) : Rule
    /** [start] followed by at least [min] characters of [chars], [dots] of them dots. [word]: only where no other word goes on. */
    private class Shape(
        override val start: String, val min: Int, val chars: (Char) -> Boolean, val word: Boolean = false, val dots: Int = 0,
    ) : Rule

    private class Index(rules: Collection<Rule>) {
        val byStart: Map<Int, List<Rule>> = rules.groupBy { key(it.start, 0) }.mapValues { (_, v) -> v.sortedByDescending { it.start.length } }
        val possible = BooleanArray(1 shl 16).also { t -> byStart.keys.forEach { t[slot(it)] = true } }
        val longest = rules.maxOf { it.start.length }
        /** The values in use with white space in them, such as a private key. */
        val spaced = rules.filter { it is Known && it.start.any(Char::isWhitespace) }.map { it.start }
    }

    private val known = ConcurrentHashMap.newKeySet<String>()
    private val rules = ConcurrentHashMap<String, Rule>()
    @Volatile private var index = Index(SHAPES)

    /** Remembers [secret]. Too short a value, or a short plain word, is not: it would be taken out of ordinary text. */
    fun register(secret: String?) {
        if (secret == null || secret.length < MIN_LENGTH || (secret.length < 12 && secret.all { it.isLetter() }) || !known.add(secret)) return
        synchronized(this) {
            for (r in formsOf(secret)) rules[r.start] = r
            index = Index(SHAPES + rules.values)
        }
    }

    /** [bytes] as they are usually written: base64 and hexadecimal. */
    fun register(bytes: ByteArray) {
        register(Base64.getEncoder().encodeToString(bytes))
        val hex = bytes.joinToString("") { "%02x".format(it) }
        register(hex)
        register(hex.uppercase())
    }

    fun redact(text: String): String {
        if (text.length < 3) return text
        val ix = index
        var out: StringBuilder? = null
        var from = 0
        var i = 0
        while (i <= text.length - 3) {
            val k = key(text, i)
            val found = if (ix.possible[slot(k)]) ix.byStart[k]?.let { match(it, text, i, from) } else null
            if (found == null) { i++; continue }
            out = (out ?: StringBuilder(text.length)).append(text, from, found.first).append(MARK)
            from = found.last + 1
            i = from
        }
        return out?.append(text, from, text.length)?.toString() ?: text
    }

    /** What to take out for the first of [rules] that applies at [i], looking back no further than [from]. */
    private fun match(rules: List<Rule>, text: String, i: Int, from: Int): IntRange? {
        for (r in rules) {
            if (!text.startsWith(r.start, i)) continue
            var end = i + r.start.length
            when (r) {
                is Known -> {
                    // The characters around an encoded value hold some of its bits.
                    if (r.encoded) { var n = 0; while (n < 4 && end < text.length && base64(text[end])) { end++; n++ } }
                    return i until end
                }
                is Shape -> when (r.start) {
                    PEM -> {
                        val header = text.indexOf("-----", end).takeIf { it in end..end + 40 } ?: continue
                        if (!text.substring(end, header).endsWith("PRIVATE KEY")) continue
                        val close = text.indexOf("-----END", header + 5)
                        val last = if (close < 0) -1 else text.indexOf("-----", close + 8)
                        return i until if (last < 0) text.length else last + 5
                    }
                    URL -> {
                        // scheme://user:password@host: the password.
                        var colon = -1
                        while (end < text.length && end - i < 600 && text[end].let { it != '/' && it != '@' && it != '"' && !it.isWhitespace() }) {
                            if (text[end] == ':' && colon < 0) colon = end
                            end++
                        }
                        if (end >= text.length || text[end] != '@' || colon < 0 || end - colon < 2) continue
                        return if (text.startsWith(MARK, colon + 1)) null else colon + 1 until end
                    }
                    else -> {
                        if (r.word && i > 0 && text[i - 1].isLetterOrDigit() && !(i > 1 && text[i - 2] == '\\')) continue
                        while (end < text.length && r.chars(text[end])) end++
                        if (end - i - r.start.length < r.min || (r.dots > 0 && (i until end).count { text[it] == '.' } < r.dots)) continue
                        // `Bearer ` and `Basic ` say what follows; only that is secret.
                        return (if (r.start.endsWith(' ')) i + r.start.length else i) until end
                    }
                }
            }
        }
        return null
    }

    /** [e] with every string in it redacted, the same instance when nothing was found; its structure never changes. */
    fun redact(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> redact(e)
        is JsonArray -> {
            val items = e.map { redact(it) }
            if (items.indices.all { items[it] === e[it] }) e else JsonArray(items)
        }
        is JsonPrimitive -> if (!e.isString) e else redact(e.content).let { if (it == e.content) e else JsonPrimitive(it) }
    }

    fun redact(o: JsonObject): JsonObject {
        var changed = false
        val out = LinkedHashMap<String, JsonElement>(o.size * 2)
        for ((k, v) in o) {
            val k2 = redact(k)
            val v2 = redact(v)
            if (k2 != k || v2 !== v) changed = true
            out[k2] = v2
        }
        return if (changed) JsonObject(out) else o
    }

    /** Redacts text that arrives in pieces ([Stream]). */
    fun stream() = Stream()

    /**
     * Text in pieces, a secret possibly split over several: what could still become one is held back until the word it is in
     * ends, or the text does ([end]).
     */
    inner class Stream {
        private val held = StringBuilder()
        private var inKey = false

        /** The next [piece]; returns what may be shown now. */
        fun next(piece: String): String {
            held.append(piece)
            if (inKey) {
                // A private key without its end yet: nothing of it is shown.
                val close = held.indexOf("-----END").takeIf { it >= 0 }?.let { held.indexOf("-----", it + 8) } ?: -1
                if (close < 0) { if (held.length > 200) held.delete(0, held.length - 100); return "" }
                held.delete(0, close + 5)
                inKey = false
            }
            var cut = wordStart(held.length)
            // A value in use with spaces in it may have begun some words ago; `Bearer ` says what comes next.
            while (true) cut = wordStart(spacedAcross(cut) ?: break)
            SCHEMES.firstOrNull { cut >= it.length && held.startsWith(it, cut - it.length, ignoreCase = true) }?.let { cut -= it.length }
            val key = held.lastIndexOf(PEM)
            if (key >= 0) {
                val header = held.indexOf("-----", key + PEM.length)
                if (header < 0 && held.length - key < 60) cut = minOf(cut, key)
                else if (header >= 0 && held.substring(key, header).endsWith("PRIVATE KEY")) {
                    val close = held.indexOf("-----END", header + 5)
                    if (close < 0 || held.indexOf("-----", close + 8) < 0) {
                        val shown = redact(held.substring(0, key)) + MARK
                        held.delete(0, header + 5)
                        inKey = true
                        return shown
                    }
                }
            }
            // One endless word: keep only what a secret could still need.
            val keep = maxOf(index.longest, 512)
            if (held.length - cut > 8 * keep) {
                val whole = redact(held.toString())
                val shown = whole.substring(0, whole.length - keep)
                held.setLength(0)
                held.append(whole, whole.length - keep, whole.length)
                return shown
            }
            if (cut == 0) return ""
            val shown = redact(held.substring(0, cut))
            held.delete(0, cut)
            return shown
        }

        /** Where a value with spaces starts that goes on after [cut], or would if more of it comes. */
        private fun spacedAcross(cut: Int): Int? = index.spaced.mapNotNull { v ->
            (maxOf(0, cut - v.length + 1) until cut).firstOrNull { held.regionMatches(it, v, 0, minOf(v.length, held.length - it)) }
        }.minOrNull()

        /** Where the word that reaches [end] starts. */
        private fun wordStart(end: Int): Int {
            var i = end
            while (i > 0 && !held[i - 1].isWhitespace()) i--
            return i
        }

        /** The text is over: the rest of it. */
        fun end(): String = (if (inKey) "" else redact(held.toString())).also { held.setLength(0); inKey = false }
    }

    companion object {
        const val MARK = "[redacted]"
        /** The redactor of this server's log ([RedactingConverter]). */
        @Volatile var forLogs: Redactor? = null

        private const val MIN_LENGTH = 8
        private val SCHEMES = listOf("Bearer ", "Basic ")
        private const val PEM = "-----BEGIN "
        private const val URL = "://"

        private fun key(s: String, i: Int) = (s[i].code and 0x3FF shl 20) or (s[i + 1].code and 0x3FF shl 10) or (s[i + 2].code and 0x3FF)
        private fun slot(key: Int) = (key * -0x61c88647) ushr 16

        private fun word(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'
        private fun token(c: Char) = word(c) || c == '-'
        private fun base64(c: Char) = token(c) || c == '+' || c == '/' || c == '='
        private fun basic(c: Char) = base64(c) && c != '-' && c != '_'
        private fun bearer(c: Char) = base64(c) || c == '.' || c == '~'

        private val SHAPES: List<Rule> = listOf("ghp_", "gho_", "ghu_", "ghs_", "ghr_").map { Shape(it, 20, ::word) } + listOf(
            Shape("github_pat_", 20, ::word),
            Shape("sk-ant-", 16, ::token),
            Shape("sk-", 32, ::token, word = true),
            Shape("agern_pat_", 20, ::token), Shape("agern_mcp_", 20, ::token), Shape("agern_ses_", 20, ::token),
            Shape("AIza", 30, ::token, word = true),
            Shape("AKIA", 16, { it in 'A'..'Z' || it in '0'..'9' }, word = true), Shape("ASIA", 16, { it in 'A'..'Z' || it in '0'..'9' }, word = true),
            Shape("xoxb-", 20, ::token), Shape("xoxp-", 20, ::token), Shape("xoxa-", 20, ::token), Shape("xoxr-", 20, ::token), Shape("xoxs-", 20, ::token),
            Shape("glpat-", 20, ::token), Shape("npm_", 30, ::word),
            Shape("eyJ", 60, { token(it) || it == '.' }, word = true, dots = 2),
            Shape("Bearer ", 20, ::bearer), Shape("bearer ", 20, ::bearer), Shape("Basic ", 20, ::basic), Shape("basic ", 20, ::basic),
            Shape(PEM, 0, { false }), Shape(URL, 0, { false }),
        )

        /** [secret] plain, escaped as in JSON, URL-encoded, and inside base64 whatever stands before it (so also basic auth). */
        private fun formsOf(secret: String): List<Rule> {
            val forms = LinkedHashMap<String, Rule>()
            fun add(s: String, encoded: Boolean = false) { if (s.length >= MIN_LENGTH) forms.putIfAbsent(s, Known(s, encoded)) }
            add(secret)
            // As in JSON, and as in JSON within a JSON string.
            val escaped = JsonPrimitive(secret).toString().removeSurrounding("\"")
            add(escaped)
            add(JsonPrimitive(escaped).toString().removeSurrounding("\""))
            val url = URLEncoder.encode(secret, Charsets.UTF_8)
            add(url)
            add(url.replace("+", "%20"))
            add(Regex("%[0-9A-F]{2}").replace(url) { it.value.lowercase() })
            val bytes = secret.toByteArray()
            for (before in 0..2) {
                // Only the characters that depend on nothing but the secret.
                val text = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(before) + bytes)
                val first = (before * 8 + 5) / 6
                val last = (before + bytes.size) * 8 / 6
                val core = text.substring(first, last)
                add(core, encoded = true)
                add(core.replace('+', '-').replace('/', '_'), encoded = true)
            }
            return forms.values.toList()
        }
    }
}

/** Logback's `%redact(…)`: what it encloses, stack traces included, without the secrets this server knows. */
class RedactingConverter : ch.qos.logback.core.pattern.CompositeConverter<ch.qos.logback.classic.spi.ILoggingEvent>() {
    override fun transform(event: ch.qos.logback.classic.spi.ILoggingEvent, text: String): String = Redactor.forLogs?.redact(text) ?: text
}
