package app.readly.tts.pocket

import org.junit.Assert.*
import org.junit.Test

class ManaDariushTest {
    @Test fun radioScheduleMatchesCosineAndCanBeCancelledBetweenIterations() {
        val times = mutableListOf<Float>()
        var t = 0f
        assertTrue(solveFlow(PocketTuning().dariushSteps, { false }) { start, dt ->
            assertEquals(start, t, 1e-6f)
            times += start
            t += dt
        })
        assertEquals(10, times.size)
        assertEquals(0.2928932f, times[5], 1e-6f)
        assertEquals(1f, t, 1e-6f)
        var count = 0
        assertFalse(solveFlow(10, { count == 2 }) { _, _ -> count++ })
        assertEquals(2, count)
    }

    @Test fun privateQualityIsValidatedAndPersists() {
        for (steps in listOf(2, 4, 10)) {
            val tuning = PocketTuning(dariushSteps = steps)
            val load = PocketTuningPrefs.load(PocketTuningPrefs.values(tuning))
            assertNull(load.invalidReason)
            assertEquals(steps, load.tuning.dariushSteps)
        }
        for (steps in listOf(1, 11)) {
            assertThrows(IllegalArgumentException::class.java) { PocketTuning(dariushSteps = steps).validate() }
        }
    }

    @Test fun splitsOversizedInputAtQuietFramesAndStreamsOnlyConvertedSpeech() {
        val limit = 30 * 24_000
        val input = FloatArray(limit + 1) { 1f }
        val pause = limit / 2 + 960
        input.fill(0f, pause, pause + 960)
        val emitted = mutableListOf<FloatArray>()
        val converted = convertSpeech(input, { false }, { emitted.add(it) }) { segment ->
            assertTrue(segment.size <= limit)
            FloatArray(segment.size) { -segment[it] }
        }
        assertEquals(2, emitted.size)
        assertEquals(pause + 480, emitted.first().size)
        assertEquals(input.size, converted.size)
        assertArrayEquals(emitted.first() + emitted.last(), converted, 0f)
        assertTrue(converted.all { it <= 0f })
        assertEquals(-1f, converted.last())
    }

    @Test fun cancellationAndFailureCannotEmitTheUnderlyingVoice() {
        val input = floatArrayOf(0.7f)
        var cancelled = false
        val blocked: (FloatArray) -> Unit = { fail("unexpected audio") }
        val output = convertSpeech(input, { cancelled }, blocked) {
            cancelled = true
            floatArrayOf(-0.7f)
        }
        assertTrue(output.isEmpty())
        assertThrows(PersianVoiceError::class.java) {
            convertSpeech(input, { false }, blocked) { throw PersianVoiceError("Bad voice", "Check files.") }
        }
    }
}
