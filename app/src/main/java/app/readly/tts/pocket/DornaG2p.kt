package app.readly.tts.pocket

import java.io.IOException
import org.json.JSONObject

/**
 * Smart Voices' Persian reading step (persian.rs). The base model still supplies
 * ordinary words, word boundaries and ezafe. Both local Persian voices consume
 * these same corrected phone groups before their own tokenizers.
 */
internal object DornaG2p {
    private fun resource(name: String): String {
        val stream = javaClass.getResourceAsStream("/app/readly/persian/$name")
            ?: throw IOException("Persian pronunciation data is missing. Reinstall the Readly update.")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private val model by lazy { JSONObject(resource("context.json")) }
    private fun lexicon(name: String) = resource(name).lineSequence().filter { it.isNotBlank() }
        .associate { row -> row.substringBefore('\t') to row.substringAfter('\t') }

    private val marked by lazy { lexicon("marked.tsv").mapKeys { NormalizeFa.normalize(it.key, keepMarks = true) } }
    private val phrases by lazy {
        // An article has no track artist field. Only full names are unambiguous here.
        // In particular معین on its own must remain a context decision.
        val names = lexicon("artists.tsv").filterKeys { ' ' in it }
        (names + lexicon("phrases.tsv")).map { (written, phones) ->
            val words = written.split(' ')
            val groups = phones.split(' ')
            require(words.size == groups.size) { "Invalid Persian pronunciation dictionary." }
            words to groups
        }.sortedByDescending { it.first.size }.groupBy { it.first.first() }
    }

    private fun predict(words: List<String>, i: Int): String? {
        val entry = model.getJSONObject("words").optJSONObject(words[i]) ?: return null
        val weights = entry.getJSONObject("features")
        val prior = entry.getJSONArray("prior")
        val scores = DoubleArray(prior.length()) { prior.getDouble(it) }
        val radius = model.getInt("radius")
        val features = sortedSetOf<String>()
        for (j in maxOf(0, i - radius)..minOf(words.lastIndex, i + radius)) {
            if (j == i) continue
            features.add("*" + words[j])
            if (j == i - 1) features.add("<" + words[j])
            if (j == i + 1) features.add(">" + words[j])
        }
        // Pair features must agree with Smart Voices' Persian trainer.
        if (i >= 2) features.add("[${words[i - 2]} ${words[i - 1]}")
        if (i + 2 < words.size) features.add("]${words[i + 1]} ${words[i + 2]}")
        if (i > 0 && i < words.lastIndex) features.add("=${words[i - 1]} ${words[i + 1]}")
        if (i == 0) features.add("^")
        if (i == words.lastIndex) features.add("$")
        for (key in features) {
            val w = weights.optJSONArray(key) ?: continue
            for (k in scores.indices) scores[k] += w.getDouble(k)
        }
        val best = scores.indices.maxBy { scores[it] }
        val second = scores.indices.filterNot { it == best }.maxOf { scores[it] }
        return if (scores[best] - second >= model.getDouble("min_margin")) {
            entry.getJSONArray("labels").getString(best)
        } else null
    }

    private fun bind(phones: String) = when {
        phones.endsWith('1') -> phones
        phones.last() in "aeoAiu" -> phones + "ye1"
        else -> phones + "e1"
    }

    // A written vowel beats the contextual reading. Align consonants before
    // replacing a vowel so unmarked syllables retain the base pronunciation.
    private val letters = mapOf(
        'ا' to "?A", 'آ' to "A", 'ب' to "b", 'پ' to "p", 'ت' to "t", 'ط' to "t",
        'ث' to "s", 'س' to "s", 'ص' to "s", 'ج' to "j", 'چ' to "C", 'ح' to "h",
        'ه' to "h", 'خ' to "x", 'د' to "d", 'ر' to "r", 'ذ' to "z", 'ز' to "z",
        'ض' to "z", 'ظ' to "z", 'ژ' to ";Z", 'ش' to "S", 'ع' to "?", 'ئ' to "?",
        'غ' to "q", 'ق' to "q", 'ف' to "f", 'ک' to "k", 'گ' to "g", 'ل' to "l",
        'م' to "m", 'ن' to "n", 'و' to "vuo", 'ی' to "yi",
    )

    internal fun vowels(word: String, base: String): String {
        val raw = word.removeSuffix("ِ")
        val result = marked[raw] ?: run {
            val phones = StringBuilder(base.removeSuffix("ye1").removeSuffix("e1"))
            var pos = 0
            var aligned = false
            for (c in raw) {
                if (c !in NormalizeFa.MARKS) {
                    val symbols = letters[c].orEmpty()
                    val found = (pos until phones.length).firstOrNull { phones[it] in symbols }
                    aligned = found != null
                    if (found != null) pos = found + 1
                } else if (aligned && c == 'ّ') {
                    if (phones.getOrNull(pos) != phones[pos - 1]) {
                        phones.insert(pos, phones[pos - 1])
                        pos++
                    }
                } else if (aligned) {
                    if (pos < phones.length && phones[pos] in "aAoe") phones.deleteCharAt(pos)
                    if (c != 'ْ') phones.insert(pos, when (c) { 'َ' -> 'a'; 'ِ' -> 'e'; else -> 'o' })
                }
            }
            phones.toString()
        }
        return if (raw != word || base.endsWith('1')) bind(result) else result
    }

    internal data class Reading(val phones: List<String>, val counts: List<Int>?)

    // A fused conjunction (بیست و → bisto) need not cost the surrounding
    // words their original reading. Only accept a complete one-to-one repair.
    private fun separateNumbers(fa: List<String>, ph: List<String>): List<String> {
        if (ph.size >= fa.size) return ph
        val repaired = ArrayList<String>(fa.size)
        for (word in ph) {
            val i = repaired.size
            if (fa.getOrNull(i + 1) == "و" && NormalizeFa.numberPrefix(fa[i]) &&
                word.endsWith('o') && word != "o" && word != "?o"
            ) {
                repaired.add(word.dropLast(1).trimEnd('?'))
                repaired.add("?o")
            } else {
                repaired.add(word)
            }
        }
        return if (repaired.size == fa.size) repaired else ph
    }

    /** If the base model merges spaces, recover boundaries before attaching a
     * correction to a word. Otherwise one missing word could move every later name. */
    private fun aligned(
        plain: String, phonemise: (String) -> String, override: (String) -> String?,
        recover: Boolean,
    ): Reading {
        val fa = PocketTextV2.faWords(plain)
        val raw = phonemise(PocketTextV2.cleanSentenceForG2p(plain))
        val translated = PocketTextV2.splitWords(PocketTextV2.translatePhonemes(raw))
        val ph = separateNumbers(fa, PocketTextV2.dedupeRepeats(fa, translated))
        val counts = PocketTextV2.alignWords(fa, ph)
        if (counts != null) {
            val result = PocketTextV2.applyOverrides(fa, ph, counts, override)
            return Reading(result.phonemeWords, result.counts)
        }
        if (!recover || fa.isEmpty()) return Reading(ph, null)
        if (fa.size == 1) {
            if (ph.isEmpty()) throw IOException("A Persian word could not be pronounced. Check its spelling.")
            return Reading(listOf(ph.joinToString("")), listOf(1))
        }
        val cut = (fa.indexOfFirst { it.endsWith('،') } + 1).takeIf { it in 1 until fa.size } ?: (fa.size / 2)
        val left = aligned(fa.take(cut).joinToString(" "), phonemise, override, true)
        val right = aligned(fa.drop(cut).joinToString(" "), phonemise, override, true)
        return Reading(left.phones + right.phones, checkNotNull(left.counts) + checkNotNull(right.counts))
    }

    internal data class Window(
        val text: String,
        val written: List<String>,
        val fixed: List<String?>,
        val predicted: List<String?>,
    )

    /** Apply phrase and context rules before the neural model's window cuts.
     * A real punctuation boundary still separates adjacent names. */
    fun prepare(windows: List<String>): List<Window> {
        val parts = windows.map(PocketTextV2::faWords)
        val tokens = parts.flatten()
        val written = tokens.map { word ->
            word.trim { it !in NormalizeFa.PERSIAN_LETTERS && it !in NormalizeFa.MARKS }
        }
        val words = written.map { word -> word.filterNot { it in NormalizeFa.MARKS } }
        val fixed = MutableList<String?>(words.size) { null }
        var i = 0
        while (i < words.size) {
            val match = phrases[words[i]]?.firstOrNull { (key, _) ->
                key.indices.all { j ->
                    words.getOrNull(i + j) == key[j] &&
                        (j == 0 || tokens[i + j - 1].last() !in "،؛:,.!؟?")
                }
            }
            if (match == null) i++ else for (reading in match.second) fixed[i++] = reading
        }
        val speech = DornaSpeech.source()
        val predicted = words.indices.map {
            if (fixed[it] == null) speech.words[words[it]] ?: predict(words, it) else null
        }
        var start = 0
        return windows.mapIndexed { index, window ->
            val end = start + parts[index].size
            Window(
                window, written.subList(start, end), fixed.subList(start, end), predicted.subList(start, end),
            ).also { start = end }
        }
    }

    fun pronounce(window: String, phonemise: (String) -> String, override: (String) -> String?): Reading =
        pronounce(prepare(listOf(window)).single(), phonemise, override)

    fun pronounce(input: Window, phonemise: (String) -> String, override: (String) -> String?): Reading {
        val (window, written, fixed, predicted) = input
        val needsAlignment = written.any { w -> w.any { it in NormalizeFa.MARKS } } ||
            fixed.any { it != null } || predicted.any { it != null }
        val base = aligned(window.filterNot { it in NormalizeFa.MARKS }, phonemise, override, needsAlignment)
        if (!needsAlignment || base.counts == null) return base
        val phones = mutableListOf<String>()
        val counts = mutableListOf<Int>()
        var at = 0
        for ((j, count) in base.counts.withIndex()) {
            val group = base.phones.subList(at, at + count)
            at += count
            val hint = fixed[j] ?: predicted[j]?.let { if (group.last().endsWith('1')) bind(it) else it }
            if (written[j].any { it in NormalizeFa.MARKS }) phones += vowels(written[j], hint ?: group.joinToString(""))
            else if (hint != null) phones += hint
            else {
                phones.addAll(group)
                counts += count
                continue
            }
            counts += 1
        }
        return Reading(phones, counts)
    }
}
