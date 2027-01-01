package app.readly.tts.pocket

import app.readly.model.VoiceFamily
import app.readly.playback.ReaderService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketTuningPrefsTest {

    @Test
    fun emptyPrefsGiveDefaults() {
        val load = PocketTuningPrefs.load(emptyMap())
        assertEquals(PocketTuning(), load.tuning)
        assertEquals(50, load.tuning.maxTokens)
        assertNull(load.invalidReason)
    }

    @Test
    fun schedulingAndBufferSettingsLeaveVoiceAndQualitySettingsUntouched() {
        val initial = PocketTuning()
        val policy = initial.performance
        assertEquals(0, policy.maxWorkers)
        assertEquals(6, policy.workers(7))
        assertEquals(5, policy.workers(6))
        assertEquals(3, policy.workers(4))
        assertEquals(1, policy.workers(1))
        val changed = initial.copy(performance = PokkaPerformance(3, 0, 90, 10))
        assertEquals(3, changed.performance.workers(7))
        assertEquals(changed, PocketTuningPrefs.load(PocketTuningPrefs.values(changed)).tuning)
        assertEquals(initial.ravi, changed.ravi)
        assertEquals(initial.mini, changed.mini)
        val queuesOnly = changed.copy(performance = changed.performance.copy(raviPhraseChars = policy.raviPhraseChars))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, initial, queuesOnly, "pokka-ravi"))
        assertTrue(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, initial, changed, "pokka-ravi"))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, initial, changed, "pokka-ravi-mini"))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POCKET, initial, changed))
        for ((key, value) in listOf(
            ReaderService.KEY_POKKA_WORKERS to -1, ReaderService.KEY_POKKA_WORKERS to 65,
            ReaderService.KEY_RAVI_BUFFER_MS to -1, ReaderService.KEY_RAVI_BUFFER_MS to 10001,
            ReaderService.KEY_RAVI_PHRASE_CHARS to -1, ReaderService.KEY_RAVI_PHRASE_CHARS to 301,
            ReaderService.KEY_RAVI_EXTRA_SECONDS to -1, ReaderService.KEY_RAVI_EXTRA_SECONDS to 41,
        )) {
            assertTrue(PocketTuningPrefs.load(mapOf(key to value)).invalidReason != null)
        }
        assertNull(PocketTuningPrefs.load(mapOf(ReaderService.KEY_RAVI_PHRASE_CHARS to 0)).invalidReason)
    }

    @Test
    fun eachStoredValueIsUsed() {
        val stored = mapOf<String, Any?>(
            ReaderService.KEY_POCKET_MAX_TOKENS to 30,
            ReaderService.KEY_POCKET_MIN_TOKENS to 5,
            ReaderService.KEY_POCKET_G2P_WINDOW_CHARS to 200,
            ReaderService.KEY_POCKET_TEMPERATURE to 0.9f,
            ReaderService.KEY_POCKET_EOS_THRESHOLD to 1.5f,
            ReaderService.KEY_POCKET_FRAMES_AFTER_EOS to 3,
            ReaderService.KEY_POCKET_DECODE_STEPS to 2,
        )
        val load = PocketTuningPrefs.load(stored)
        assertNull(load.invalidReason)
        assertEquals(
            PocketTuning(
                maxTokens = 30, minTokens = 5, g2pWindowChars = 200,
                temperature = 0.9f, eosThreshold = 1.5f, framesAfterEos = 3,
                decodeSteps = 2,
            ),
            load.tuning,
        )
        // A single stored value is used; the rest stay at their defaults.
        val one = PocketTuningPrefs.load(
            mapOf(ReaderService.KEY_POCKET_MAX_TOKENS to 42),
        )
        assertEquals(42, one.tuning.maxTokens)
        assertEquals(PocketTuning().minTokens, one.tuning.minTokens)
    }

    @Test
    fun invalidStoredSetGivesDefaultsPlusValidateMessage() {
        val load = PocketTuningPrefs.load(
            mapOf(ReaderService.KEY_POCKET_MAX_TOKENS to 100),
        )
        assertEquals(PocketTuning(), load.tuning)
        assertTrue(load.invalidReason!!.contains("pocket.max_tokens"))

        val crossed = PocketTuningPrefs.load(
            mapOf(
                ReaderService.KEY_POCKET_MAX_TOKENS to 18,
                ReaderService.KEY_POCKET_MIN_TOKENS to 19,
            ),
        )
        assertEquals(PocketTuning(), crossed.tuning)
        assertTrue(crossed.invalidReason!!.contains("pocket.min_tokens"))
    }

    @Test
    fun valuesRoundTripThroughLoad() {
        val tuning = PocketTuning(
            maxTokens = 25, minTokens = 4, g2pWindowChars = 300,
            temperature = 0.5f, eosThreshold = -1.0f, framesAfterEos = 2,
            decodeSteps = 1,
        )
        val load = PocketTuningPrefs.load(PocketTuningPrefs.values(tuning))
        assertNull(load.invalidReason)
        assertEquals(tuning, load.tuning)
    }

    @Test
    fun raviSettingsRoundTripAndRefreshOnlyItsReader() {
        val initial = PocketTuning()
        val updated = initial.copy(ravi = RaviTuning(
            advicePauseMs = 480, pitchHz = 171, pitchMs = 777, periodicity = 49,
            voiced = 35, attempts = 2, msPerChar = 206,
        ))
        val prefs = PocketTuningPrefs.values(updated)
        assertEquals(updated, PocketTuningPrefs.load(prefs).tuning)
        assertTrue(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, initial, updated, "pokka-ravi"))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, initial, updated, "pokka-mana"))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POCKET, initial, updated))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.TINY_AVA, initial, updated))
        val invalid = PocketTuningPrefs.load(prefs + (ReaderService.KEY_RAVI_ATTEMPTS to 0))
        assertTrue(invalid.invalidReason!!.contains("ravi_attempts"))
    }

    @Test
    fun ezafeConfidenceIsBoundedAndOnlyRefreshesTheRaviVoices() {
        val defaults = PocketTuning()
        assertEquals(94, defaults.ravi.ezafeConfidence)
        for (level in listOf(80, 99)) {
            val tuning = defaults.copy(ravi = defaults.ravi.copy(ezafeConfidence = level))
            assertEquals(tuning, PocketTuningPrefs.load(PocketTuningPrefs.values(tuning)).tuning)
            for (pack in listOf("pokka-ravi", "pokka-ravi-mini")) {
                assertTrue(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, defaults, tuning, pack))
            }
            assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, defaults, tuning, "pokka-mana"))
        }
        for (level in listOf(79, 100)) {
            val result = PocketTuningPrefs.load(mapOf(ReaderService.KEY_RAVI_EZAFE_CONFIDENCE to level))
            assertTrue(result.invalidReason!!.contains("ravi_ezafe_confidence"))
        }
    }

    @Test
    fun miniUsesRaviChecksAndItsOwnSampler() {
        val built = PocketTuning()
        val changed = built.copy(mini = RaviMiniTuning(0.4f, 88, 3))
        val prefs = PocketTuningPrefs.values(changed)
        assertEquals(changed, PocketTuningPrefs.load(prefs).tuning)
        assertTrue(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, built, changed, "pokka-ravi-mini"))
        val pitch = built.copy(ravi = RaviTuning(pitchHz = 170))
        assertTrue(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, built, pitch, "pokka-ravi-mini"))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POKKA, built, changed, "pokka-ravi"))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POCKET, built, changed))
        val invalid = listOf(
            ReaderService.KEY_RAVI_MINI_TEMPERATURE to Float.NaN,
            ReaderService.KEY_RAVI_MINI_SEED to -1,
            ReaderService.KEY_RAVI_MINI_STRIDE to 0,
        )
        for (pair in invalid) assertTrue(PocketTuningPrefs.load(prefs + pair).invalidReason!!.contains("ravi_mini"))
    }

    @Test
    fun onlyAPocketVoiceIsRebuiltForNewTuning() {
        val built = PocketTuning()
        val changed = PocketTuning(maxTokens = 30)
        assertTrue(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POCKET, built, changed))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.POCKET, built, built.copy()))
        // Other voices ignore the tuning, so a change never reloads them.
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.KOKORO, built, changed))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.PIPER, built, changed))
        assertFalse(PocketTuningPrefs.rebuildNeeded(null, built, changed))
    }
}
