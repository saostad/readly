package app.readly.tts.pocket

import app.readly.model.VoiceFamily
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class StudioTest {
    // Identical input and NumPy reference output in Smart Voices. Includes
    // room tone, harmonics, a quiet high-frequency consonant, and uneven ends.
    private val pair = requireNotNull(javaClass.getResourceAsStream("/studio-24k.f32le")).use {
        ByteBuffer.wrap(it.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    }
    private val input = FloatArray(pair.remaining() / 2).also { pair.get(it) }
    private val expected = FloatArray(input.size).also { pair.get(it) }

    @Test
    fun sameSamplesAsDornaAndSmartVoices() {
        val mix = PocketTuning()
        assertArrayEquals(expected, Studio.process(input, 24000, mix), .000002f)
        assertArrayEquals(input, Studio.process(input, 24000, mix.copy(noiseDb = 0f, presenceDb = 0f)), 0f)
        assertArrayEquals(FloatArray(137), Studio.process(FloatArray(137), 24000, mix), 0f)
        assertTrue(Studio.process(floatArrayOf(.95f, -.95f, .94f), 24000, mix).all { abs(it) <= .95f })
    }

    @Test
    fun streamingAndFileAssemblyApplyTheSameMixExactlyOnceForBothVoices() {
        for (gentle in listOf(false, true)) {
            val mix = PocketTuning()
            fun finish(tuning: PocketTuning?, emit: (FloatArray) -> Unit): FloatArray {
                val pieces = sequenceOf(PocketAudio.RawPiece(input, PocketAudio.PieceEnd.SENTENCE))
                return if (gentle) {
                    PocketAudio.finishSpeechGentle(pieces, 24000, 1f, { false }, emit, tuning).audio
                } else {
                    PocketAudio.finishSpeech(pieces, 24000, 1f, { false }, emit, tuning).audio
                }
            }
            val dry = finish(null) {}
            val streamed = mutableListOf<Float>()
            val wet = finish(mix) { streamed.addAll(it.toList()) }
            assertFalse(dry.contentEquals(wet))
            assertArrayEquals(Studio.process(dry, 24000, mix), wet, 0f)
            assertArrayEquals(wet, streamed.toFloatArray(), 0f)
        }
    }

    @Test
    fun validatesPersistsAndOnlyReloadsTheAffectedVoices() {
        val defaults = PocketTuning()
        val mix = defaults.copy(noiseDb = 4f, noiseFloorDb = -42f, presenceDb = 1.5f)
        assertEquals(mix, PocketTuningPrefs.load(PocketTuningPrefs.values(mix)).tuning)
        for (family in listOf(VoiceFamily.POCKET, VoiceFamily.TINY_AVA)) {
            assertTrue(PocketTuningPrefs.rebuildNeeded(family, defaults, mix))
        }
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.KOKORO, defaults, mix))
        assertFalse(PocketTuningPrefs.rebuildNeeded(VoiceFamily.TINY_AVA, defaults, defaults.copy(maxTokens = 20)))
        for (bad in listOf(mix.copy(noiseDb = 16f), mix.copy(noiseFloorDb = -12f), mix.copy(presenceDb = -1f))) {
            assertTrue(PocketTuningPrefs.load(PocketTuningPrefs.values(bad)).invalidReason != null)
        }
    }
}
