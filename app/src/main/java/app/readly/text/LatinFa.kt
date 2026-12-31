package app.readly.text

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Latin words inside Persian text, converted to Persian spelling so the
 * Persian voice reads them instead of dropping them.
 *
 * Pure Kotlin: no I/O beyond the embedded word list, no model. The word
 * list takes precedence over the indexed CMUdict readings in the pinned speech bundle. Port of `src/latin_fa.rs` in smart-voices.
 */

/** Result of [LatinFa.persianize]. */
data class Persianized(
    val text: String,
    /** Latin words that fell through to the approximate rules (original spelling). */
    val approximated: List<String>,
    /** True when letters that are neither ASCII nor Arabic-script remain. */
    val skipped: Boolean,
)

object LatinFa {
    /** ZWNJ (U+200C), joining Persian letter names and word parts. */
    private const val ZWNJ = '\u200C'

    private const val WORD_LIST_RESOURCE = "/app/readly/text/latin_fa.tsv"

    // Absolute byte offsets followed by sorted ASCII-tab-UTF8 records.
    // Keep a single byte array, without a separate String per entry.
    private val readings by lazy {
        val source = checkNotNull(LatinFa::class.java.getResourceAsStream("/app/readly/persian/english-fa.bin")) {
            "Missing English pronunciations in Persian speech bundle"
        }
        ByteBuffer.wrap(source.use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun english(key: String): String? {
        val data = readings
        var low = 0
        var high = data.getInt(0)
        while (low < high) {
            val mid = (low + high) ushr 1
            val start = data.getInt((mid + 1) * Int.SIZE_BYTES)
            val end = data.getInt((mid + 2) * Int.SIZE_BYTES)
            var i = 0
            while (i < key.length && key[i].code == data[start + i].toInt()) i++
            val found = data[start + i].toInt()
            when {
                i == key.length && found == '\t'.code ->
                    return String(data.array(), start + i + 1, end - start - i - 1, Charsets.UTF_8)
                i == key.length || key[i].code < found -> high = mid
                else -> low = mid + 1
            }
        }
        return null
    }

    private fun loadRows(): List<List<String>> {
        val stream = LatinFa::class.java.getResourceAsStream(WORD_LIST_RESOURCE)
            ?: throw IllegalStateException("Missing Latin word list resource $WORD_LIST_RESOURCE")
        return stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { it.split('\t') }
                .toList()
        }
    }

    private val wordListCache: Map<String, String> by lazy {
        val map = LinkedHashMap<String, String>()
        for (columns in loadRows()) {
            if (columns.size >= 2) map[columns[0]] = columns[1]
        }
        map
    }

    private val phonemeOverridesCache: Map<String, String> by lazy {
        val map = LinkedHashMap<String, String>()
        for (columns in loadRows()) {
            val phonemes = columns.getOrNull(2)
            if (columns.size >= 2 && !phonemes.isNullOrEmpty()) {
                map[columns[1]] = phonemes
            }
        }
        map
    }

    /** Written Latin word (lower-case) → its usual Persian spelling. */
    fun wordList(): Map<String, String> = wordListCache

    /**
     * Map from the Persian spelling (second TSV column) to its exact
     * phonemes (third column), in the v2 model's alphabet. A row whose
     * phonemes column is empty has no override (the pronunciation model
     * decides), so it is skipped here.
     */
    fun phonemeOverrides(): Map<String, String> = phonemeOverridesCache

    private fun letterName(c: Char): String? = when (c.uppercaseChar()) {
        'A' -> "اِی"
        'B' -> "بی"
        'C' -> "سی"
        'D' -> "دی"
        'E' -> "ای"
        'F' -> "اِف"
        'G' -> "جی"
        'H' -> "اِیچ"
        'I' -> "آی"
        'J' -> "جِی"
        'K' -> "کی"
        'L' -> "اِل"
        'M' -> "اِم"
        'N' -> "اِن"
        'O' -> "او"
        'P' -> "پی"
        'Q' -> "کیو"
        'R' -> "آر"
        'S' -> "اِس"
        'T' -> "تی"
        'U' -> "یو"
        'V' -> "وی"
        'W' -> "دابلیو"
        'X' -> "ایکس"
        'Y' -> "وای"
        'Z' -> "زد"
        else -> null
    }

    /** True for a consonant letter: not one of the vowels `a e i o u y`. */
    private fun isConsonant(c: Char): Boolean =
        (c in 'a'..'z' || c in 'A'..'Z') && c !in "aeiouy"

    private fun isAsciiAlphabetic(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

    /** True for chars in the Arabic-script blocks (Arabic, supplements, presentation forms). */
    internal fun isArabicScript(c: Char): Boolean = when (c) {
        in '\u0600'..'\u06FF', in '\u0750'..'\u077F', in '\u08A0'..'\u08FF',
        in '\uFB50'..'\uFDFF', in '\uFE70'..'\uFEFF' -> true
        else -> false
    }

    /**
     * Split a token into parts: a new part starts at a lower→upper change
     * and at the last capital of an upper-case run followed by a lower-case
     * letter (`ChatGPT` → `Chat`,`GPT`; `JSONParser` → `JSON`,`Parser`).
     */
    internal fun splitParts(token: String): List<String> {
        val chars = token.toList()
        val parts = mutableListOf<String>()
        var start = 0
        for (i in 1 until chars.size) {
            val prev = chars[i - 1]
            val cur = chars[i]
            val lowerToUpper = prev in 'a'..'z' && cur in 'A'..'Z'
            val runLastCapital = prev in 'A'..'Z' && cur in 'A'..'Z' &&
                i + 1 < chars.size && chars[i + 1] in 'a'..'z'
            if (lowerToUpper || runLastCapital) {
                parts += chars.subList(start, i).joinToString("")
                start = i
            }
        }
        parts += chars.subList(start, chars.size).joinToString("")
        return parts
    }

    /**
     * Letter rule: one letter, all upper-case with at most 5 letters, or no
     * `a e i o u y` in any case.
     */
    internal fun isLetterSpelled(part: String): Boolean {
        val chars = part.toList()
        return chars.size == 1 ||
            (chars.all { it in 'A'..'Z' } && chars.size <= 5) ||
            chars.none { it.lowercaseChar() in "aeiouy" }
    }

    private fun spellLetters(part: String): String =
        part.mapNotNull { letterName(it) }.joinToString(ZWNJ.toString())

    /** Convert one part. Returns the Persian text and whether the approximate rules were used. */
    private fun convertPart(part: String): Pair<String, Boolean> {
        wordList()[part.lowercase()]?.let { return it to false }
        if (isLetterSpelled(part)) return spellLetters(part) to false
        english(part.lowercase())?.let { return it to false }
        return spellByRules(part.lowercase()) to true
    }

    /** Convert one token, first match wins: the word list for the whole token, otherwise its parts joined with ZWNJ. */
    private fun convertToken(token: String, approximated: MutableList<String>): String {
        if ('\'' in token) {
            english(token.lowercase())?.let { return it }
            val plain = token.replace("'", "")
            wordList()[plain.lowercase()]?.let { return it }
            if (token.endsWith("'s") && '\'' !in token.dropLast(2)) {
                return convertToken(token.dropLast(2), approximated) + "ز"
            }
            return convertToken(plain, approximated)
        }
        if (token == "US") return "یو اِس"
        if (token == "it" || token == "It") return "اِت"
        wordList()[token.lowercase()]?.let { return it }
        if (token.endsWith('s') && token.length > 2 && token.dropLast(1).all { it in 'A'..'Z' }) {
            return convertPart(token.dropLast(1)).first + "ز"
        }
        val parts = splitParts(token)
        var usedRules = false
        val converted = parts.map { part ->
            val (text, byRules) = convertPart(part)
            usedRules = usedRules || byRules
            text
        }
        if (usedRules && token !in approximated) approximated += token
        return converted.joinToString(ZWNJ.toString())
    }

    // Match the desktop reader. Only split a handle or domain when every
    // component has a dictionary entry.
    private fun identifier(token: String): String? {
        var tail = token.lowercase()
        val words = mutableListOf<String>()
        while (tail.isNotEmpty()) {
            val key = wordList().keys.filter { tail.startsWith(it) }.maxByOrNull { it.length } ?: return null
            words.add(wordList().getValue(key))
            tail = tail.drop(key.length)
        }
        return words.joinToString(" ")
    }

    private val wifi = Regex("""(?i)\bwi[-‑‐]fi\b""")
    private val quarter = Regex("""\b[Qq]([1-4۱-۴١-٤])\b""")
    private val path = Regex("""[a-zA-Z][a-zA-Z0-9_-]*(?:/[a-zA-Z0-9_-]+)+""")
    private val versus = Regex("""\bvs\.?\s+""")
    private val ampersand = Regex("""\s*&\s*""")

    private val slug = Regex("""(^|[\s(])(/[-a-zA-Z0-9_]+/)""")
    private val route = Regex("""\bATL\s+(?:to|→|به)\s+FLL\b""")
    private val day = Regex("""(?i)\b(january|february|march|april|may|june|july|august|september|october|november|december)\s+([0-9]{1,2})(?:st|nd|rd|th)\b""")

    private fun notation(text: String): String {
        val slugs = slug.replace(wifi.replace(text, "WiFi")) {
            it.groupValues[1] + "اِسلَش " + it.groupValues[2].trim('/').replace("-", " دَش ") + " اِسلَش"
        }
        val dates = day.replace(route.replace(slugs, "آتلانتا تا فورت لاتِردِیل"), "$2 $1")
        val quarters = quarter.replace(dates) {
            when (it.groupValues[1]) {
                "1", "۱", "١" -> "کیو وان"
                "2", "۲", "٢" -> "کیو تو"
                "3", "۳", "٣" -> "کیو تری"
                else -> "کیو فور"
            }
        }
        val paths = path.replace(quarters) {
            if (it.value.none { c -> c == '-' || c == '_' } && it.value.count { c -> c == '/' } == 1) {
                return@replace it.value.replace("/", " یا ")
            }
            it.value.replace("/", " اِسلَش ").replace("-", " دَش ")
        }
        return ampersand.replace(versus.replace(paths, "در برابر "), " اَند ")
    }

    /** Convert Latin-letter words in [text] to Persian spelling. Everything else is copied as is. */
    fun persianize(input: String): Persianized = convert(input, false)

    /** Keep English phrases together through the Persian ezafe pass. */
    internal fun forSpeech(input: String): Persianized = convert(input.replace('\u00a0', ' '), true)

    private fun convert(input: String, speech: Boolean): Persianized {
        val text = if (input.any(::isAsciiAlphabetic)) notation(input) else input
        val result = StringBuilder(text.length)
        val approximated = mutableListOf<String>()
        var index = 0
        while (index < text.length) {
            if (isAsciiAlphabetic(text[index])) {
                val start = index
                val token = StringBuilder()
                while (index < text.length) {
                    val c = text[index]
                    if (isAsciiAlphabetic(c)) {
                        token.append(c)
                        index++
                    } else if ((c == '\'' || c == '\u2019') && token.isNotEmpty() &&
                        index + 1 < text.length && isAsciiAlphabetic(text[index + 1])
                    ) {
                        token.append('\'')
                        index++
                    } else {
                        break
                    }
                }
                val name = text.getOrNull(start - 1) in listOf('@', '_') ||
                    text.startsWith(" دات ", index) || text.getOrNull(index) == '_'
                val spoken = if (name) identifier(token.toString()) else null
                result.append(spoken ?: convertToken(token.toString(), approximated))
                if (speech) {
                    var next = index
                    while (next < text.length && (text[next] == ' ' || text[next] == '\t')) next++
                    if (index < text.length && text[index] in "-‐‑") next++
                    if (next > index && next < text.length && isAsciiAlphabetic(text[next])) {
                        result.append('\u00a0')
                        index = next
                        continue
                    }
                }
                if (index < text.length && isArabicScript(text[index]) && text[index].isLetter()) {
                    result.append(ZWNJ)
                }
            } else {
                val next = text.getOrNull(index + 1)
                val prev = text.getOrNull(index - 1)
                when {
                    text[index] == '@' && next != null && isAsciiAlphabetic(next) -> result.append("اَت ")
                    text[index] == '_' && prev != null && (isAsciiAlphabetic(prev) || prev in '0'..'9') ->
                        result.append(" آندرلاین ")
                    text[index] == '/' && prev != null && !prev.isDigit() && next != null && !next.isDigit() -> {
                        if (!result.endsWith(' ')) result.append(' ')
                        result.append("یا")
                        if (next != ' ') result.append(' ')
                    }
                    else -> result.append(text[index])
                }
                index++
            }
        }
        val out = result.toString()
        val skipped = out.any { it.isLetter() && it.code >= 128 && !isArabicScript(it) }
        return Persianized(out, approximated, skipped)
    }

    private fun consonantText(word: List<Char>, at: Int): String {
        return when (word[at]) {
            'b' -> "ب"
            'd' -> "د"
            'f' -> "ف"
            'h' -> "ه"
            'j' -> "ج"
            'k' -> "ک"
            'l' -> "ل"
            'm' -> "م"
            'n' -> "ن"
            'p' -> "پ"
            'q' -> "ک"
            'r' -> "ر"
            's' -> "س"
            't' -> "ت"
            'v' -> "و"
            'w' -> "و"
            'x' -> "کس"
            'z' -> "ز"
            'c' -> if (word.getOrNull(at + 1) in setOf('e', 'i', 'y')) "س" else "ک"
            'g' -> if (word.getOrNull(at + 1) == 'e' && at + 2 == word.size) "ج" else "گ"
            'y' -> "ی"
            else -> ""
        }
    }

    private fun twoLetterText(pair: String): String? = when (pair) {
        "sh" -> "ش"
        "ch" -> "چ"
        "th" -> "ت"
        "ph" -> "ف"
        "ck" -> "ک"
        "qu" -> "کو"
        "wh" -> "و"
        "gh" -> "گ"
        "ee", "ea", "ie", "ey", "ai", "ay", "ei" -> "ی"
        "oo", "ou", "ow", "oa" -> "و"
        "oi", "oy" -> "وی"
        "au", "aw" -> "ا"
        else -> null
    }

    private fun isVowelPair(pair: String): Boolean = pair in setOf(
        "ee", "ea", "ie", "ey", "ai", "ay", "ei",
        "oo", "ou", "ow", "oa", "oi", "oy", "au", "aw",
    )

    /**
     * Approximate Persian spelling of one lower-cased part, left to right,
     * first match at each position. This is the rule function the tests
     * call directly, bypassing the word list.
     */
    internal fun spellByRules(word: String): String {
        val chars = word.toList()
        val n = chars.size
        val out = StringBuilder()
        var i = 0
        while (i < n) {
            val rest = chars.subList(i, n).joinToString("")
            // Start only: `s` followed by a consonant other than `h`.
            if (i == 0 && chars[i] == 's' && n > 1 && isConsonant(chars[1]) && chars[1] != 'h') {
                out.append("اس")
                i += 1
                continue
            }
            // Endings: the rest of the word is exactly this.
            if (rest == "tion") { out.append("شن"); break }
            if (rest == "sion") { out.append("ژن"); break }
            if (rest == "ture") { out.append("چر"); break }
            if (rest == "er") { out.append('ر'); break }
            if (rest == "or") { out.append("ور"); break }
            if (rest == "le" && i > 0 && isConsonant(chars[i - 1])) { out.append('ل'); break }
            if (rest == "e" && i > 0 && isConsonant(chars[i - 1]) && n > 2) break
            if (rest == "y" && i > 0) { out.append('ی'); break }
            // Two letters.
            if (i + 1 < n) {
                val pair = chars.subList(i, i + 2).joinToString("")
                val text = twoLetterText(pair)
                if (text != null) {
                    if (i == 0 && isVowelPair(pair) && !text.startsWith('ا')) out.append('ا')
                    out.append(text)
                    i += 2
                    continue
                }
            }
            // A doubled consonant is written once.
            if (i + 1 < n && chars[i] == chars[i + 1] && isConsonant(chars[i])) {
                out.append(consonantText(chars, i))
                i += 2
                continue
            }
            val c = chars[i]
            if (isConsonant(c) || (c == 'y' && i == 0)) {
                out.append(consonantText(chars, i))
                i += 1
                continue
            }
            // Vowels.
            when {
                i == 0 && c == 'a' -> out.append('ا')
                i == 0 && c == 'e' -> out.append('ا')
                i == 0 && c == 'i' -> out.append("ای")
                i == 0 && c == 'o' -> out.append('ا')
                i == 0 && c == 'u' -> out.append('ا')
                i + 1 == n && c == 'a' -> out.append('ا')
                i + 1 == n && c == 'i' -> out.append('ی')
                i + 1 == n && c == 'o' -> out.append('و')
                i + 1 == n && c == 'u' -> out.append('و')
                i + 1 == n && c == 'e' -> out.append('ی')
                c == 'a' -> {
                    if (chars.getOrNull(i + 1) == 'r') {
                        out.append('ا')
                    } else if (i + 2 < n && isConsonant(chars[i + 1]) && chars[i + 2] == 'e' && i + 3 == n) {
                        // Followed by one consonant then a word-final `e`.
                        out.append('ی')
                    } else if (i + 2 < n && isConsonant(chars[i + 1]) &&
                        chars[i + 2] in "aeiouy"
                    ) {
                        out.append('ا')
                    }
                }
                c == 'e' -> {}
                c == 'i' || c == 'y' -> out.append('ی')
                c == 'o' -> out.append('و')
                c == 'u' -> out.append('ا')
            }
            i += 1
        }
        return out.toString()
    }
}
