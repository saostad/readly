package app.readly.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixedReadingTest {
    @Test
    fun keepEmbeddedNamesButRouteWholeEnglishSentences() {
        val input = "در جلسه CRM دربارهٔ پیام‌ها گفتند:\n> Good morning. Have a good day.\n\nبعد از جلسه شروع شد."
        val parts = SentenceChunker.chunk(TextSanitizer.sanitizePlain(input), "fa")
        assertEquals(listOf(false, true, false), parts.map { MixedReading.english(it.text) })
        assertTrue(MixedReading.english("«Flight ۴۸ to London.»"))
        assertFalse(MixedReading.english("بودجه ۸ دلار با Flight ID"))
        assertFalse(MixedReading.english("۱۲۳."))
        assertFalse(MixedReading.english("کالا"))
        assertEquals("“Hello” — now?", MixedReading.englishSurface("«Hello» • now؟"))
        assertEquals("It's the boys team", MixedReading.englishSurface("It's the boys' team"))
        assertEquals("Flight 43", MixedReading.englishSurface("Flight ۴٣"))
        assertEquals("Sah-eed and Vah-tah", SpokenText.forVoice("Saeid and Vaataa", "en", NormalizeOptions()).text)
    }

    @Test
    fun quotedSentencesKeepOffsetsAndNamesStayWithTheNarrator() {
        assertEquals("شروع و با،", SpokenText.forVoice("شروع و با", "fa", NormalizeOptions()).text)
        assertEquals("کباب", SpokenText.forVoice("کباب", "fa", NormalizeOptions()).text)
        assertEquals("Good day.", SpokenText.forVoice("«Good day.»", "en", NormalizeOptions()).text)
        val raw = "گفت «Good morning. Happy Monday!» و رفت. گزارش «Legacy Gold» را خواند."
        val chunks = SentenceChunker.chunk(raw, "fa")
        assertEquals(listOf("«Good morning. Happy Monday!»"), chunks.map { it.text }.filter(MixedReading::english))
        assertTrue(chunks.all { it.text == raw.substring(it.start, it.end) })
        assertEquals(raw.filterNot { it.isWhitespace() }, chunks.joinToString("") { it.text }.filterNot { it.isWhitespace() })
    }

    @Test
    fun numbersAndLocationsInMixedProse() {
        for ((raw, expected) in listOf(
            "مصرف ۲۱ kWh" to "مصرف ۲۱ کیلووات ساعت",
            "مصرف 2.5kWh" to "مصرف 2.5 کیلووات ساعت",
            "در app.ts:14-18" to "در اپ دات تی اِس، خط 14 تا 18",
            "در app.ts:35" to "در اپ دات تی اِس، خط 35",
            "Saeid" to "سَعید",
            "مسیر /gold-buyers/" to "مسیر اِسلَش گُلد دَش بایِرز اِسلَش",
            "پرواز ATL to FLL" to "پرواز آتلانتا تا فورت لاتِردِیل",
            "December 28th" to "28 دیسِمبِر",
            "ساعت 06:43" to "ساعت 6 و 43 دقیقه",
        )) {
            val result = SpokenText.forVoice(raw, "fa", NormalizeOptions())
            assertEquals(raw, expected, result.text)
            assertFalse(result.degraded)
        }
    }
}
