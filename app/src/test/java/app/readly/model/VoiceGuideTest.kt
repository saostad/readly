package app.readly.model

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class VoiceGuideTest {
    @Before fun load() = TestVoices.loadCatalog()

    private fun guide(id: String, speaker: Int = 0) =
        VoiceGuide.forPack(requireNotNull(VoiceCatalog.byId(id)), speaker)

    @Test fun everyPersianPackHasADistinctVoiceDescriptionAndMeasuredSpeed() {
        val persian = VoiceCatalog.ALL.filter { "fa" in it.languages() }
        assertTrue(persian.isNotEmpty())
        for (pack in persian) {
            val guide = guide(pack.id)
            assertTrue(pack.id, guide.voice == "Male" || guide.voice == "Female")
            assertTrue(pack.id, guide.sound.isNotBlank())
            assertTrue(pack.id, guide.speed.contains("×"))
            assertTrue(pack.id, guide.summary.length <= 43)
            assertFalse(pack.id, guide.summary.contains('\n'))
            assertTrue(pack.id, guide.detail.contains("Pixel 11 Pro"))
            assertTrue(pack.id, guide.detail.contains("10 s"))
        }
    }

    @Test fun speedIsAudioProducedPerSecondRelativeToFullRavi() {
        val full = guide("pokka-ravi")
        val mini = guide("pokka-ravi-mini")
        assertEquals("1× baseline", full.speed)
        assertEquals("≈2× Ravi", mini.speed)
        assertTrue(full.detail.contains("6.6 s"))
        assertTrue(mini.detail.contains("3.3 s"))
        assertEquals("Male", mini.voice)
        assertNotEquals(full.sound, mini.sound)
        assertEquals("≈12.4× Ravi", guide("tiny-ava-v2").speed)
        assertEquals("Female", guide("pokka-mana").voice)
        assertNotEquals(guide("pokka-mana").sound, guide("tiny-ava-v2").sound)
        assertNotEquals(guide("tiny-ava-v2-dariush").speed, guide("tiny-ava-v2-dariush-neural").speed)
    }

    @Test fun compactSizeDoesNotImplyFasterGeneration() {
        assertEquals("≈14.2× Ravi", guide("piper-fa_IR-amir-medium").speed)
        assertEquals("≈4.6× Ravi", guide("piper-fa_IR-amir-medium-compact").speed)
        assertEquals("Female", guide("piper-fa-haaniye-low").voice)
    }

    @Test fun searchIncludesVoiceTypesWithoutMatchingFemaleForMale() {
        fun has(q: String, id: String) = ReadingVoices.matches(q, requireNotNull(VoiceCatalog.byId(id)))
        assertTrue(has("مردانه راوی", "pokka-ravi"))
        assertTrue(has("زنانه پوکا", "pokka-mana"))
        assertTrue(has("male natural", "pokka-ravi-mini"))
        assertFalse(has("male", "pokka-mana"))
        assertFalse(has("مردانه", "tiny-ava-v2"))
        assertFalse(has("ravi", "pocket-farsi-v2"))
    }

    @Test fun englishDetailsFollowTheSelectedSpeaker() {
        assertEquals("Female", guide("kokoro-en", 1).voice)
        assertEquals("Male", guide("kokoro-en", 5).voice)
        assertEquals("Male", guide("phonon-31m-en", 2).voice)
        assertFalse(guide("kokoro-en").summary.contains("Ravi"))
    }
}
