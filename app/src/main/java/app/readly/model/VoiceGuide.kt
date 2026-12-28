package app.readly.model

import java.util.Locale

/** One comparison across the language picker, voice sheet and model cards. */
data class VoiceGuide(
    val voice: String,
    val sound: String,
    val speed: String,
    val detail: String,
) {
    val summary: String get() = listOf(voice, sound, speed).filter(String::isNotEmpty).joinToString(" · ")

    companion object {
        private const val RAVI = "pokka-ravi"

        // Pixel 11 Pro, Readly 0.24.0 at normal playback speed. One warm-up,
        // then the same four Persian prompts. The timings include generation retries.
        private data class Reading(
            val voice: String, val sound: String, val audioMs: Int, val computeMs: Int,
        ) {
            val rate: Double get() = audioMs.toDouble() / computeMs
        }

        private val benchmark = mapOf(
            RAVI to Reading("Male", "Most natural", 16360, 10863),
            "pokka-ravi-mini" to Reading("Male", "Natural, brisk", 15630, 5123),
            "pokka-mana" to Reading("Female", "Soft, expressive", 16260, 9559),
            "tiny-ava-v2" to Reading("Female", "Clear, even tone", 16257, 870),
            "tiny-ava-v2-parisa" to Reading("Female", "Bright, flatter tone", 15811, 914),
            "tiny-ava-v2-dariush" to Reading("Male", "Light, robotic", 16188, 873),
            "tiny-ava-v2-dariush-neural" to Reading("Male", "Fuller, slightly flat", 15777, 3477),
            "pocket-farsi-v2" to Reading("Female", "Smooth, relaxed", 15204, 6041),
            "pocket-v2-dariush" to Reading("Male", "Deep, dramatic", 18770, 7752),
            "piper-fa-haaniye-low" to Reading("Female", "Light, robotic", 18947, 775),
            "piper-fa_en-rezahedayatfar-ibrahimwalk-medium" to Reading("Male", "Deep, deliberate", 20112, 1038),
            "piper-fa_IR-amir-medium" to Reading("Male", "Clear, brisk", 15066, 706),
            "piper-fa_IR-amir-medium-compact" to Reading("Male", "Brisk, less clear", 14674, 2133),
            "piper-fa_IR-ganji-medium" to Reading("Male", "Warm, steady", 16483, 1040),
            "piper-fa_IR-ganji-medium-compact" to Reading("Male", "Warm, less crisp", 16690, 2511),
            "piper-fa_IR-ganji_adabi-medium" to Reading("Male", "Deep, formal", 19428, 849),
            "piper-fa_IR-ganji_adabi-medium-compact" to Reading("Male", "Formal, less crisp", 19748, 2841),
            "piper-fa_IR-gyro-medium" to Reading("Male", "Bright, even tone", 14344, 840),
            "piper-fa_IR-gyro-medium-compact" to Reading("Male", "Bright, flatter tone", 14009, 1928),
            "piper-fa_IR-reza_ibrahim-medium" to Reading("Male", "Deep, measured", 20027, 921),
            "piper-fa_IR-reza_ibrahim-medium-compact" to Reading("Male", "Deep, less crisp", 20600, 3146),
        )

        private fun decimal(n: Double) = String.format(Locale.US, "%.1f", n).removeSuffix(".0")

        private val persian = benchmark.mapValues { (id, sample) ->
            val speed = if (id == RAVI) "1× baseline"
            else "≈${decimal(sample.rate / benchmark.getValue(RAVI).rate)}× Ravi"
            val seconds = decimal(10 / sample.rate)
            VoiceGuide(sample.voice, sample.sound, speed, "Pixel 11 Pro · Generates 10 s of speech in ≈$seconds s")
        }

        fun forPack(pack: VoicePack, speaker: Int): VoiceGuide {
            persian[pack.id]?.let { return it }
            val name = pack.speakers.getOrNull(speaker).orEmpty()
            val voice = when {
                name.endsWith(", female)") -> "Female"
                name.endsWith(", male)") -> "Male"
                pack.speakers.size > 1 -> "${pack.speakers.size} voices"
                else -> ""
            }
            val sound = when (pack.family) {
                VoiceFamily.KOKORO -> if (pack.id == "kokoro-en") "Natural" else "Compact"
                VoiceFamily.PHONON -> "Natural"
                VoiceFamily.SUPERTONIC -> if (pack.id == "supertonic-3") "More natural" else "Fast"
                VoiceFamily.KITTEN -> "Lightweight"
                else -> pack.variant
            }
            val speed = pack.rtfNote.substringBefore(" on a Pixel")
                .replace("About real time", "≈1× real time")
                .replace("About ", "≈").replace(" faster than real time", " real time")
            return VoiceGuide(voice, sound, speed, listOfNotNull(pack.about, pack.rtfNote).joinToString(" · "))
        }

        /** Exclude the comparison reference so searching for Ravi still finds only Ravi voices. */
        fun searchTerms(pack: VoicePack): String {
            val sample = benchmark[pack.id] ?: return ""
            val kind = if (sample.voice == "Male") "مرد مردانه" else "زن زنانه"
            return "${sample.voice} ${sample.sound} $kind"
        }
    }
}
