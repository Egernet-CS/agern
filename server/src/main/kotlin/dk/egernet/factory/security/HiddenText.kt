package dk.egernet.factory.security

/**
 * Characters a person cannot see, or that change the order other characters are shown in. What a person confirms must read
 * as what is done (docs/ARCHITECTURE.md §7 "Confirmations"). `web/src/lib/hiddenText.ts` knows the same characters.
 */
object HiddenText {
    /** Invisible, but neither control nor format characters by category: fillers, blanks, variation selectors, unassigned ignorables. */
    private val OTHER = listOf(
        0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x180B..0x180F, 0x2065..0x2065, 0x2800..0x2800, 0x3164..0x3164,
        0xFE00..0xFE0F, 0xFFA0..0xFFA0, 0xFFF0..0xFFF8, 0xE0000..0xE0FFF,
    )

    /** Every control (tab and newline too), format and private character, every space but the plain one, and [OTHER]. */
    fun hidden(cp: Int): Boolean = cp != 0x20 && when (Character.getType(cp).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
        Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
        else -> OTHER.any { cp in it }
    }

    /** The first hidden character of [text] other than those in [allowed], as `U+202E at character 5`; null for none. */
    fun find(text: String, allowed: String = ""): String? {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (hidden(cp) && allowed.none { it.code == cp }) return "${name(cp)} at character ${text.codePointCount(0, i) + 1}"
            i += Character.charCount(cp)
        }
        return null
    }

    /** [text] on one line with every hidden character written out, e.g. `⟨U+202E⟩`. */
    fun escape(text: String): String = buildString {
        text.codePoints().forEach { if (hidden(it)) append('⟨').append(name(it)).append('⟩') else appendCodePoint(it) }
    }

    /** At most [max] characters of [text]; says so when there are more. */
    fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val end = if (Character.isHighSurrogate(text[max - 1])) max - 1 else max
        return text.take(end) + "… (${text.length - end} more characters not shown)"
    }

    private fun name(cp: Int) = "U+%04X".format(cp)
}
