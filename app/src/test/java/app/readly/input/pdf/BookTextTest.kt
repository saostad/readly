package app.readly.input.pdf

import app.readly.text.SentenceChunker
import app.readly.text.SourceFormat
import app.readly.text.TextSanitizer
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class BookTextTest {
    private fun reading(raw: String, ocr: Boolean = true, lang: String = "fa"): String {
        val source = TextSanitizer.sanitize(raw, SourceFormat.PLAIN)
        return BookText(source, ocr).sentences(SentenceChunker.chunk(source, lang)).joinToString(" ") { it.value.text }
    }

    @Test fun scannedPersianPageKeepsTheResearchFindingWithoutGarbledAcronyms() {
        val raw = "روش (18110۳) در متن 1311۳ آمده است. چهل پژوهش نشان دادند که 15110۳ می‌تواند مؤثر باشد (عباس تاون دریسن * ۰۲۰۱۲ ۲۰۱۳)."
        assertEquals("روش در متن آمده است. چهل پژوهش نشان دادند که می‌تواند مؤثر باشد.", reading(raw))
        assertTrue(BookText(raw, true).looksLikeScannedBook)
        assertFalse(BookText(raw, false).looksLikeScannedBook)
        assertFalse(BookText("یک سند (عباس، ۲۰۰۲).", true).looksLikeScannedBook)
        assertFalse(BookText("عبارت 15110۳ دیده شد.", true).looksLikeScannedBook)
    }

    @Test fun datesPricesMeasurementsAndOrdinaryAsidesSurvive() {
        val raw = "در سال ۱۳۹۶ تعداد ۱۵۱۱۰ نفر (در سال ۲۰۱۳) آمدند. کد 1234۵ و 1234۵ تومان (در صورت نیاز) و 1۹۸۷ و ۱۲٫۵٪."
        assertEquals(raw, reading(raw))
        assertEquals("شماره 15110۳ است.", reading("شماره 15110۳ است.", ocr = false))
        val english = "The area was 12 m² (in 2018). The date (2024) matters. The result was x²."
        assertEquals(english, reading(english, false, "en"))
    }

    @Test fun citationsAcrossMultipleChunksLeaveNoFragmentsOrLeadingStops() {
        val raw = "نتیجه مهم است (عباس، ۲۰۰۶؛ تاون و همکاران ۲۰۰۸؛ دریسن ۲۰۱۳). متن بعدی ادامه دارد."
        assertEquals("نتیجه مهم است. متن بعدی ادامه دارد.", reading(raw))
        assertEquals("A result. More prose.", reading("A result [3, 7–9] (Smith et al., 2022). More prose.", false, "en"))
        assertEquals("ارجاع پایان یافت.", reading("ارجاع¹² [۲، ۴] پایان یافت."))
    }

    @Test fun brokenScanDoesNotSwallowTheNextSentence() {
        val raw = "نتیجه مشخص شد (الف» 2 ۲۰۰۲؛ ب و پ» ۲۰۱۳؛ ج و د, ۴ در حال حاضر موضوع دیگری داریم (تاون، ۲۰۱۳)."
        assertEquals("نتیجه مشخص شد. در حال حاضر موضوع دیگری داریم.", reading(raw))
        assertEquals("عبارت (این توضیح ناتمام است.", reading("عبارت (این توضیح ناتمام است."))
    }

    @Test fun onlyTheTrailingReversedFootnoteColumnsAreDropped() {
        val raw = "این نتیجهٔ نهایی است. پانوشت .2 اسم .1 نویسنده .4 متن .3 یادداشت .6 توضیح .5"
        assertEquals("این نتیجهٔ نهایی است.", reading(raw))
        assertTrue(reading(raw, false).contains("نویسنده"))
        assertTrue(reading("پایان. دو مقدار 0.2 و 0.1 ثبت شد.").contains("0.2"))
    }

    @Test fun sourceIndexesSurviveHiddenSentencesAndTheCacheStaysUnchanged() {
        val raw = "First paragraph.\n\n(Smith, 2006).\n\nLast paragraph."
        val view = BookText(raw, false)
        val spoken = view.sentences(SentenceChunker.chunk(raw, "en"))
        assertEquals(listOf(0, 2), spoken.map { it.index })
        assertEquals(listOf("First paragraph.", "Last paragraph."), spoken.map { it.value.text })
        assertEquals(raw, view.source)
    }

    @Test fun referencesOnlyPageIsSkippedOnDemandAndNeverDuringLookahead() {
        val loaded = mutableListOf<Int>()
        val queue = PdfPageQueue(440, Executor { it.run() }, { page, _ ->
            loaded += page
            PdfPageDraft(page - 1, if (page == 14) "(Smith, 2021)" else "Next page.", PdfPageSource.TEXT_LAYER, null, null)
        }, {}, { throw it }, { throw it }, bookText = ::BookText)
        queue.use {
            it.playing(13)
            assertEquals(listOf(14), loaded)
            it.request(14, false, {}) { result -> assertEquals(14, result!!.page) }
        }
        assertEquals(listOf(14, 15), loaded)
    }
}
