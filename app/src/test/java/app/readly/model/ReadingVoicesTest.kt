package app.readly.model

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ReadingVoicesTest {
    @Before fun load() = TestVoices.loadCatalog()

    private fun pack(id: String) = requireNotNull(VoiceCatalog.byId(id))

    @Test fun listsOnlyCompatibleVoicesAndKeepsInstalledFirst() {
        val installed = setOf("pocket-farsi-v2", "supertonic-2")
        val fa = ReadingVoices.available("fa", VoiceCatalog.ALL, installed)
        val en = ReadingVoices.available("en", VoiceCatalog.ALL, installed)
        assertEquals("pocket-farsi-v2", fa.first().id)
        assertEquals("supertonic-2", en.first().id)
        assertTrue(fa.any { it.id == "tiny-ava-v2" })
        assertFalse(en.any { it.id == "tiny-ava-v2" || it.id == "pocket-farsi-v2" })
        assertFalse(fa.any { it.family == VoiceFamily.SUPERTONIC })
        assertEquals(VoiceCatalog.ALL.filter { "en" in it.languages() && "fa" in it.languages() }.toSet(),
            fa.intersect(en.toSet()))
        assertTrue(fa.intersect(en.toSet()).isNotEmpty())
    }

    @Test fun bilingualPiperUsesDocumentLanguageEvenForEnglish() {
        val bilingual = VoiceCatalog.ALL.first { it.lang == "fa_en" }
        val installed = listOf(bilingual, pack("tiny-ava-v2"), pack("supertonic-2"))
        for (language in listOf("en", "fa")) {
            assertEquals(language, ReadingVoices.readingLanguage(language, bilingual))
            assertEquals(bilingual, ReadingVoices.assigned(language, bilingual.id, installed))
        }
        assertNull(ReadingVoices.assigned("en", "tiny-ava-v2", installed))
        assertNull(ReadingVoices.assigned("fa", "pocket-farsi-v2", installed))
        assertEquals("fa", ReadingVoices.readingLanguage("", pack("pocket-farsi-v2")))
    }

    @Test fun personalChoiceWinsAndAutomaticRespectsSpeedAndMain() {
        val pocket = pack("pocket-farsi-v2")
        val tiny = pack("tiny-ava-v2")
        val main = pack("supertonic-2")
        val installed = listOf(main, tiny, pocket, pack("kokoro-en"))
        fun resolve(lang: String, saved: String?, speed: Map<String, Double> = emptyMap()) =
            SmartVoice.voiceAfterChange(lang, installed, ReadingVoices.assigned(lang, saved, installed), speed, true, main)
        assertEquals(pocket, resolve("fa", pocket.id))
        assertEquals(tiny, resolve("fa", null))
        assertEquals(main, resolve("en", null))
        assertEquals(pack("kokoro-en"), resolve("en", "kokoro-en"))
        assertEquals(pocket, resolve("fa", null, mapOf(tiny.id to 1.4)))
        assertEquals("Pocket v2 · Dorna Radio", ReadingVoices.label(pocket, 0))
        assertEquals("Tiny Ava v2 · Mana", ReadingVoices.label(tiny, 0))
    }

    @Test fun piperLabelsAndNamedSpeakersDoNotRepeatTheName() {
        assertEquals("Piper Amir", ReadingVoices.label(pack("piper-fa_IR-amir-medium"), 0))
        assertEquals("Supertonic v2 · Voice 3", ReadingVoices.label(pack("supertonic-2"), 2))
    }

    @Test fun neuralDariushUsesItsOwnPersianSearchTerms() {
        val neural = pack("tiny-ava-v2-dariush-neural")
        assertTrue(ReadingVoices.matches("داریوش", neural))
        assertTrue(ReadingVoices.matches("Dariush Neural", neural))
        assertFalse(ReadingVoices.matches("مانا", neural))
        assertFalse(ReadingVoices.matches("سریع", neural))
        assertTrue(ReadingVoices.matches("داریوش سریع", pack("tiny-ava-v2-dariush")))
    }

    @Test fun voiceSearchHandlesCasePersianAndOneEditInAnyWord() {
        val title = "Pocket v2 Dorna Radio دورنا"
        for (q in listOf("POCKET", "pocKet v2", "pocet", "pockket", "packEt", "pockte", "دورنا", "درونا")) {
            assertTrue(q, ReadingVoices.matches(q, title))
        }
        assertFalse(ReadingVoices.matches("kokoro", title))
        assertFalse(ReadingVoices.matches("pocket parisa", title))
    }
}
