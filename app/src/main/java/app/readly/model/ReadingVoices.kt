package app.readly.model

/** Shared by the language list, Settings summaries and the reading service. */
object ReadingVoices {
    val primaryLanguages = listOf("fa", "en")

    fun assigned(language: String, savedId: String?, installed: List<VoicePack>): VoicePack? =
        installed.firstOrNull { it.id == savedId && language in it.languages() }

    fun available(
        language: String,
        catalog: List<VoicePack>,
        installedIds: Set<String>,
        profileReady: (VoicePack) -> Boolean = { it.profileId == null || it.profileId in installedIds },
    ): List<VoicePack> = catalog.filter {
        language in it.languages() && (it.id in installedIds || it.downloadable && profileReady(it))
    }
        .sortedWith(compareByDescending<VoicePack> { it.id in installedIds }
            .thenBy { it.family == VoiceFamily.PIPER })

    /** The reading's detected language wins for bilingual packs. */
    fun readingLanguage(language: String, pack: VoicePack): String =
        language.ifBlank { pack.languages().singleOrNull() ?: pack.lang?.substringBefore('_') ?: "en" }

    fun speakerName(pack: VoicePack, index: Int): String =
        when (pack.family) {
            VoiceFamily.POCKET -> if (pack.id == "pocket-farsi-v2") "Dorna Radio" else pack.speakers.single()
            VoiceFamily.PIPER -> pack.voiceName.orEmpty().substringBefore(" (")
            else -> pack.speakers[index.coerceIn(pack.speakers.indices)].substringBefore(" (")
        }

    fun label(pack: VoicePack, speaker: Int): String {
        val name = VoiceCatalog.shortName(pack)
        val person = speakerName(pack, speaker)
        return if (person.isBlank() || name.contains(person, ignoreCase = true)) name else "$name · $person"
    }

    fun matches(query: String, pack: VoicePack): Boolean {
        val aliases = when (pack.family) {
            VoiceFamily.POCKET -> if (pack.id == "pocket-v2-dariush") "داریوش پاکت" else "Dorna Radio دورنا درنا پاکت"
            VoiceFamily.POKKA -> when (pack.id) {
                "pokka-ravi-mini" -> "راوی مینی پوکا پوکّا"
                "pokka-ravi" -> "راوی پوکا پوکّا"
                else -> "مانا پوکا پوکّا"
            }
            VoiceFamily.TINY_AVA -> when (pack.id) {
                "tiny-ava-v2-dariush-neural" -> "داریوش عصبی نورال آوا"
                "tiny-ava-v2-dariush" -> "داریوش سریع آوا"
                "tiny-ava-v2-parisa" -> "پریسا آوا"
                else -> "مانا آوا"
            }
            else -> ""
        }
        val description = "${VoiceCatalog.shortName(pack)} ${pack.speakers.joinToString(" ")} $aliases"
        return matches(query, "$description ${VoiceGuide.searchTerms(pack)}")
    }

    fun matches(query: String, description: String): Boolean {
        val text = description.lowercase()
        val terms = query.lowercase().split(words).filter(String::isNotBlank)
        val tokens = text.split(words).filter(String::isNotEmpty)
        return terms.all { term ->
            // "male" is a substring of "female". Match voice types as whole words.
            if (term == "male" || term == "female") term in tokens
            else text.contains(term) || (term.length > 1 && tokens.any { oneEdit(term, it) })
        }
    }

    private val words = Regex("[^\\p{L}\\p{N}]+")

    private fun oneEdit(a: String, b: String): Boolean {
        if (a.length < b.length) return oneEdit(b, a)
        if (a.length - b.length > 1) return false
        val i = a.commonPrefixWith(b).length
        if (i == b.length) return true
        if (a.length != b.length) return a.substring(i + 1) == b.substring(i)
        return a.substring(i + 1) == b.substring(i + 1) ||
            (i + 1 < a.length && a[i] == b[i + 1] && a[i + 1] == b[i] &&
                a.substring(i + 2) == b.substring(i + 2))
    }
}
