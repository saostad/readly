package app.readly.text

/** Route complete Latin-script passages only. A product name, number or
 * acronym inside a Persian sentence must never cause a mid-sentence switch. */
object MixedReading {
    fun english(text: String): Boolean =
        text.any { it in 'a'..'z' || it in 'A'..'Z' } &&
            text.none { it.isLetter() && it.code >= 128 && it !in '\u00C0'..'\u024F' }

    // A quoted English sentence may contain several stops. Isolate the
    // whole quotation before sentence splitting, leaving names in context.
    private val quotation = Regex("""«[^«»\n]+»|“[^“”\n]+”|"[^"\n]+""" + '"')
    private val clause = Regex("""(?i)\b(you|we|they|needs?|review|have|has|is|are|was|were|please)\b""")

    fun passages(paragraph: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var start = 0
        if (paragraph.any { it.isLetter() && LatinFa.isArabicScript(it) }) {
            for (m in quotation.findAll(paragraph)) {
                val quoted = m.value
                if (!english(quoted) || !quoted.any(Char::isWhitespace) ||
                    (quoted[quoted.lastIndex - 1] !in ".!?" && !clause.containsMatchIn(quoted))
                ) continue
                if (m.range.first > start && paragraph.substring(start, m.range.first).any(Char::isLetterOrDigit)) {
                    ranges.add(start until m.range.first)
                    start = m.range.first
                }
                var end = m.range.last + 1
                while (end < paragraph.length && paragraph[end] in "،,؛;:!?.؟") end++
                ranges.add(start until end)
                start = end
            }
        }
        if (start < paragraph.length) ranges.add(start until paragraph.length)
        return ranges
    }

    private val detached = Regex("""(?<![a-zA-Z])['‘’]|['‘’](?![a-zA-Z])""")

    fun englishSurface(text: String): String = detached.replace(text, "").map { ch ->
        when (ch) {
            '«' -> '“'
            '»' -> '”'
            '•', '·', '▪', '◦' -> '—'
            '،' -> ','
            '؛' -> ';'
            '؟' -> '?'
            '٪' -> '%'
            '٫' -> '.'
            '٬' -> ','
            in '۰'..'۹', in '٠'..'٩' -> ch.digitToInt().digitToChar()
            else -> ch
        }
    }.joinToString("")
}
