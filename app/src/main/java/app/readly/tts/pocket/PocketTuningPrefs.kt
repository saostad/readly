package app.readly.tts.pocket

import app.readly.model.VoiceFamily
import app.readly.playback.ReaderService

/**
 * The stored Pocket tuning as a pure prefs-map conversion, so JVM tests
 * can drive it with a fake map: a value that is missing (or stored under
 * the wrong type) falls back to that field's default; a stored set that
 * fails [PocketTuning.validate] is not used at all.
 */
data class PocketTuningLoad(
    /** The tuning to use: the stored set when valid, else the defaults. */
    val tuning: PocketTuning,
    /** The `validate()` message when the stored set was invalid, else null. */
    val invalidReason: String?,
)

object PocketTuningPrefs {

    /** Builds the tuning from stored [values] (prefs key → stored value). */
    fun load(values: Map<String, Any?>): PocketTuningLoad {
        val defaults = PocketTuning()
        val candidate = PocketTuning(
            performance = PokkaPerformance(
                maxWorkers = intValue(values, ReaderService.KEY_POKKA_WORKERS, defaults.performance.maxWorkers),
                raviBufferMs = intValue(values, ReaderService.KEY_RAVI_BUFFER_MS, defaults.performance.raviBufferMs),
                raviPhraseChars = intValue(values, ReaderService.KEY_RAVI_PHRASE_CHARS, defaults.performance.raviPhraseChars),
                raviExtraSeconds = intValue(values, ReaderService.KEY_RAVI_EXTRA_SECONDS, defaults.performance.raviExtraSeconds),
            ),
            mini = RaviMiniTuning(
                temperature = floatValue(values, ReaderService.KEY_RAVI_MINI_TEMPERATURE, defaults.mini.temperature),
                seed = intValue(values, ReaderService.KEY_RAVI_MINI_SEED, defaults.mini.seed),
                stride = intValue(values, ReaderService.KEY_RAVI_MINI_STRIDE, defaults.mini.stride),
            ),
            ravi = RaviTuning(
                ezafeConfidence = intValue(values, ReaderService.KEY_RAVI_EZAFE_CONFIDENCE, defaults.ravi.ezafeConfidence),
                advicePauseMs = intValue(values, ReaderService.KEY_RAVI_ADVICE_PAUSE_MS, defaults.ravi.advicePauseMs),
                pitchHz = intValue(values, ReaderService.KEY_RAVI_PITCH_HZ, defaults.ravi.pitchHz),
                pitchMs = intValue(values, ReaderService.KEY_RAVI_PITCH_MS, defaults.ravi.pitchMs),
                periodicity = intValue(values, ReaderService.KEY_RAVI_PERIODICITY, defaults.ravi.periodicity),
                voiced = intValue(values, ReaderService.KEY_RAVI_VOICED, defaults.ravi.voiced),
                attempts = intValue(values, ReaderService.KEY_RAVI_ATTEMPTS, defaults.ravi.attempts),
                msPerChar = intValue(values, ReaderService.KEY_RAVI_MS_PER_CHAR, defaults.ravi.msPerChar),
            ),
            noiseDb = floatValue(values, ReaderService.KEY_POCKET_NOISE_DB, defaults.noiseDb),
            noiseFloorDb = floatValue(values, ReaderService.KEY_POCKET_NOISE_FLOOR_DB, defaults.noiseFloorDb),
            presenceDb = floatValue(values, ReaderService.KEY_POCKET_PRESENCE_DB, defaults.presenceDb),
            maxTokens = intValue(values, ReaderService.KEY_POCKET_MAX_TOKENS, defaults.maxTokens),
            minTokens = intValue(values, ReaderService.KEY_POCKET_MIN_TOKENS, defaults.minTokens),
            g2pWindowChars = intValue(values, ReaderService.KEY_POCKET_G2P_WINDOW_CHARS, defaults.g2pWindowChars),
            temperature = floatValue(values, ReaderService.KEY_POCKET_TEMPERATURE, defaults.temperature),
            eosThreshold = floatValue(values, ReaderService.KEY_POCKET_EOS_THRESHOLD, defaults.eosThreshold),
            framesAfterEos = intValue(values, ReaderService.KEY_POCKET_FRAMES_AFTER_EOS, defaults.framesAfterEos),
            sentenceFallSemitones = floatValue(values, ReaderService.KEY_POCKET_SENTENCE_FALL_SEMITONES, defaults.sentenceFallSemitones),
            sentenceFallMs = intValue(values, ReaderService.KEY_POCKET_SENTENCE_FALL_MS, defaults.sentenceFallMs),
            pitchFloorHz = intValue(values, ReaderService.KEY_POCKET_PITCH_FLOOR_HZ, defaults.pitchFloorHz),
            pitchCeilingHz = intValue(values, ReaderService.KEY_POCKET_PITCH_CEILING_HZ, defaults.pitchCeilingHz),
            voicingThreshold = floatValue(values, ReaderService.KEY_POCKET_VOICING_THRESHOLD, defaults.voicingThreshold),
            decodeSteps = intValue(values, ReaderService.KEY_POCKET_DECODE_STEPS, defaults.decodeSteps),
        )
        return try {
            candidate.validate()
            PocketTuningLoad(candidate, invalidReason = null)
        } catch (e: IllegalArgumentException) {
            PocketTuningLoad(PocketTuning(), invalidReason = e.message)
        }
    }

    /** Every stored value for [tuning], keyed for `SharedPreferences`. */
    fun values(tuning: PocketTuning): Map<String, Any> = mapOf(
        ReaderService.KEY_POKKA_WORKERS to tuning.performance.maxWorkers,
        ReaderService.KEY_RAVI_BUFFER_MS to tuning.performance.raviBufferMs,
        ReaderService.KEY_RAVI_PHRASE_CHARS to tuning.performance.raviPhraseChars,
        ReaderService.KEY_RAVI_EXTRA_SECONDS to tuning.performance.raviExtraSeconds,
        ReaderService.KEY_RAVI_EZAFE_CONFIDENCE to tuning.ravi.ezafeConfidence,
        ReaderService.KEY_RAVI_ADVICE_PAUSE_MS to tuning.ravi.advicePauseMs,
        ReaderService.KEY_RAVI_PITCH_HZ to tuning.ravi.pitchHz,
        ReaderService.KEY_RAVI_PITCH_MS to tuning.ravi.pitchMs,
        ReaderService.KEY_RAVI_PERIODICITY to tuning.ravi.periodicity,
        ReaderService.KEY_RAVI_VOICED to tuning.ravi.voiced,
        ReaderService.KEY_RAVI_ATTEMPTS to tuning.ravi.attempts,
        ReaderService.KEY_RAVI_MINI_TEMPERATURE to tuning.mini.temperature,
        ReaderService.KEY_RAVI_MINI_SEED to tuning.mini.seed,
        ReaderService.KEY_RAVI_MINI_STRIDE to tuning.mini.stride,
        ReaderService.KEY_RAVI_MS_PER_CHAR to tuning.ravi.msPerChar,
        ReaderService.KEY_POCKET_NOISE_DB to tuning.noiseDb,
        ReaderService.KEY_POCKET_NOISE_FLOOR_DB to tuning.noiseFloorDb,
        ReaderService.KEY_POCKET_PRESENCE_DB to tuning.presenceDb,
        ReaderService.KEY_POCKET_MAX_TOKENS to tuning.maxTokens,
        ReaderService.KEY_POCKET_MIN_TOKENS to tuning.minTokens,
        ReaderService.KEY_POCKET_G2P_WINDOW_CHARS to tuning.g2pWindowChars,
        ReaderService.KEY_POCKET_TEMPERATURE to tuning.temperature,
        ReaderService.KEY_POCKET_EOS_THRESHOLD to tuning.eosThreshold,
        ReaderService.KEY_POCKET_FRAMES_AFTER_EOS to tuning.framesAfterEos,
        ReaderService.KEY_POCKET_SENTENCE_FALL_SEMITONES to tuning.sentenceFallSemitones,
        ReaderService.KEY_POCKET_SENTENCE_FALL_MS to tuning.sentenceFallMs,
        ReaderService.KEY_POCKET_PITCH_FLOOR_HZ to tuning.pitchFloorHz,
        ReaderService.KEY_POCKET_PITCH_CEILING_HZ to tuning.pitchCeilingHz,
        ReaderService.KEY_POCKET_VOICING_THRESHOLD to tuning.voicingThreshold,
        ReaderService.KEY_POCKET_DECODE_STEPS to tuning.decodeSteps,
    )

    /** Apply a tuning change on the next load without evicting unaffected voices. */
    fun rebuildNeeded(
        family: VoiceFamily?, built: PocketTuning, current: PocketTuning, packId: String? = null,
    ): Boolean {
        val mixChanged = built.noiseDb != current.noiseDb ||
            built.noiseFloorDb != current.noiseFloorDb || built.presenceDb != current.presenceDb
        return when (family) {
            VoiceFamily.POCKET -> built.copy(ravi = current.ravi, mini = current.mini, performance = current.performance) != current
            VoiceFamily.TINY_AVA -> mixChanged
            VoiceFamily.POKKA -> when (packId) {
                "pokka-ravi-mini" -> built.mini != current.mini || built.ravi != current.ravi || mixChanged
                "pokka-ravi" -> built.ravi != current.ravi || mixChanged ||
                    built.performance.raviPhraseChars != current.performance.raviPhraseChars
                else -> false
            }
            else -> false
        }
    }

    private fun intValue(values: Map<String, Any?>, key: String, default: Int): Int =
        (values[key] as? Number)?.toInt() ?: default

    private fun floatValue(values: Map<String, Any?>, key: String, default: Float): Float =
        (values[key] as? Number)?.toFloat() ?: default
}
