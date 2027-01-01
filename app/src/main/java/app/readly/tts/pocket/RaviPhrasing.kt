package app.readly.tts.pocket

import kotlin.math.abs

/** Keep a single reader sentence and speaker. Give the native Ravi reviewer
 * shorter takes so a rejected ending cannot delay the whole sentence. */
internal object RaviPhrasing {
    private val punctuation = Regex("""(?<=[،,؛;:؟!])\s+""")
    private val clause = Regex("""\s+(?=(?:که|چون|اما|ولی|زیرا|اگر|بنابراین|هرچند|همچنین)\s)""")
    // Bare "و" is common inside numbers, dates and names. Only take it after a verb.
    private val afterVerb = Regex("""(?<=\s(?:دارند|دارد|است|بود|شد|کرد|می‌کند|می‌کنند))\s+(?=و\s)""")

    fun split(text: String, target: Int): List<String> {
        if (target <= 0 || text.length <= target) return listOf(text)
        val middle = text.length / 2
        // Prefer punctuation. Keep both sides near the midpoint to avoid
        // turning a short introduction or trailing attribution into its own take.
        fun nearest(breaks: Sequence<MatchResult>) = breaks
            .filter { it.range.first >= middle / 2 && text.length - it.range.last - 1 >= middle / 2 }
            .minByOrNull { abs(it.range.first - middle) }
        val cut = nearest(punctuation.findAll(text))
            ?: nearest(clause.findAll(text) + afterVerb.findAll(text))
            ?: return listOf(text)
        return split(text.substring(0, cut.range.first), target) +
            split(text.substring(cut.range.last + 1), target)
    }
}
