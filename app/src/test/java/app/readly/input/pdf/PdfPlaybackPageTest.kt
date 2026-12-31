package app.readly.input.pdf

import app.readly.text.SentenceChunker
import app.readly.text.SourceFormat
import app.readly.text.TextSanitizer
import org.junit.Assert.*
import org.junit.Test

class PdfPlaybackPageTest {
    private fun read(text: String, page: Int = 13, enabled: Boolean = true): PdfPlaybackPage =
        PdfPlaybackPage(PdfPageDraft(page - 1, text, PdfPageSource.OCR, "test", null), enabled)

    @Test fun cachedPersianFooterNoLongerBecomesASentence() {
        val sentence = "آیا نکتهٔ دیگری برای پایان دادن به این فصل از کتاب وجود دارد؟"
        val raw = "$sentence ۱۳"
        fun chunks(text: String) = SentenceChunker.chunk(TextSanitizer.sanitize(text, SourceFormat.PLAIN), "fa")
        assertEquals("۱۳", chunks(raw).last().text)
        val page = read(raw)
        assertTrue(page.removedFooter)
        assertEquals(listOf(sentence), chunks(page.text).map { it.text })
        assertEquals(raw, read(raw, enabled = false).text)
    }

    @Test fun recognizesMatchingFooterFormatsOnBothKindsOfPage() {
        for (suffix in listOf(" ۱۳", " ١٣", " 13", "\n\n۱۳", "\nPage 13", "\nصفحه ۱۳", "\n— 13 —", "\n\u200f۱۳")) {
            val raw = "A complete sentence.$suffix"
            for (source in PdfPageSource.values()) {
                val draft = PdfPageDraft(12, raw, source, null, null)
                assertEquals("A complete sentence.", PdfPlaybackPage(draft, true).text)
                assertEquals(raw, draft.text)
            }
        }
    }

    @Test fun newlyExtractedPageKeepsTheFooterSeparateEvenWithoutPunctuation() {
        val raw = PdfPageDraft(12, "Wrapped\nprose\r\n۱۳\n", PdfPageSource.TEXT_LAYER, null, null)
        val saved = PdfText.normalizePage(PdfPlaybackPage.preserveFooterBreak(raw).text)
        assertEquals("Wrapped prose\n\n۱۳", saved)
        assertEquals("Wrapped prose", read(saved).text)
        assertEquals(saved, read(saved, enabled = false).text)
        val unrelated = raw.copy(text = "Total\n42")
        assertSame(unrelated, PdfPlaybackPage.preserveFooterBreak(unrelated))
    }

    @Test fun preservesNumbersWithinTheTextAndMismatchedFooters() {
        for (text in listOf("Chapter 13", "He was 13", "Total: 13", "به صفحه ۱۳", "It was 1.13",
            "Result: 13.", "Question? 14", "Part 13\n\nNext section.", "13 years", "See Fig. 13",
            "A reference. [13]", "Temperature. -13", "13.5", "There were 13 people.")) {
            assertEquals(text, text, read(text).text)
        }
    }
}
