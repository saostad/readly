package app.readly.tts.pocket

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketIntonationTest {
    private fun tone(endingHz: Int): FloatArray {
        var phase = 0.0
        return FloatArray(26400) { i ->
            phase += 2 * PI * (if (i < 18000) 180 else endingHz) / 24000
            if (i < 24000) (sin(phase) / 2).toFloat() else 0f
        }
    }

    // Independent spectral measurement, the same fixture as in Smart Voices.
    private fun dominantHz(y: FloatArray): Int = (100..300).maxBy { hz ->
        var re = 0.0
        var im = 0.0
        for (i in 21600 until 23520) {
            val a = 2 * PI * hz * i / 24000
            re += y[i] * cos(a)
            im += y[i] * sin(a)
        }
        re * re + im * im
    }

    @Test fun onlyTheLastVoicedPartFallsAtAFullStop() {
        val before = tone(222)
        val y = before.copyOf()
        PocketIntonation.settle(y, 24000, PocketTuning())
        assertEquals(before.size, y.size)
        assertArrayEquals(before.copyOf(16000), y.copyOf(16000), 0f)
        assertArrayEquals(before.copyOfRange(24000, y.size), y.copyOfRange(24000, y.size), 0f)
        assertTrue(dominantHz(before) in 218..226)
        assertTrue(dominantHz(y) in 145..170)
        assertTrue(y.all { it in -0.501f..0.501f })
    }

    @Test fun questionsClausesAndEllipsesKeepTheirOriginalToneInThePlan() {
        for (s in listOf("سلام.", "سلام،", "سلام؟", "سلام!", "سلام…", "سلام...", "سلام")) {
            val pieces = PocketTextV2.planV2Chunks(
                PocketTextV2.normalizeForModel(s), PocketTuning(), { "salAm" }, { 1 }, original = s,
            ).chunks
            assertEquals(s, s == "سلام.", pieces.single().fullStop)
        }
        val joined = PocketTextV2.planV2Chunks(
            "سلام. خوبی؟", PocketTuning(), { "s" }, { 1 },
        ).chunks
        assertEquals(listOf(true, false), joined.map { it.fullStop })
    }

    @Test fun lowerEndingsSilenceAndDisabledProcessingAreUnchanged() {
        for (y in listOf(tone(130), FloatArray(120), FloatArray(24000))) {
            val before = y.copyOf()
            PocketIntonation.settle(y, 24000, PocketTuning())
            assertArrayEquals(before, y, 0f)
        }
        val tuning = PocketTuning(sentenceFallSemitones = 0f, sentenceFallMs = 200)
        assertEquals(tuning, PocketTuningPrefs.load(PocketTuningPrefs.values(tuning)).tuning)
        val bad = PocketTuningPrefs.values(tuning.copy(sentenceFallSemitones = Float.NaN))
        assertNotNull(PocketTuningPrefs.load(bad).invalidReason)
        val y = tone(220)
        PocketIntonation.settle(y, 24000, tuning)
        assertArrayEquals(tone(220), y, 0f)
    }
}
