package app.readly.tts.pocket

import org.junit.Assert.assertEquals
import org.junit.Test

class RaviPhrasingTest {
    private val lead = "خبرنگار از برنامه‌های بلندمدت این شرکت برای معرفی یک محصول تازه گفت:"
    private val quote = "«هنوز اطلاعات دقیقی از هزینه‌ها و زمان عرضه در اختیار ما قرار نگرفته است.»"

    @Test fun keepsAttributionAndQuotationIntactAndPreservesAllWords() {
        val sentence = "$lead $quote"
        val phrases = RaviPhrasing.split(sentence, PokkaPerformance().raviPhraseChars)
        assertEquals(listOf(lead, quote), phrases)
        assertEquals(sentence, phrases.joinToString(" "))
        assertEquals(listOf(sentence), RaviPhrasing.split(sentence, 0))
        assertEquals(listOf(sentence), RaviPhrasing.split(sentence, sentence.length))
    }

    @Test fun prefersPunctuationAndNeverLeavesAnIsolatedIntroduction() {
        val a = "او گفت: تا امروز چندین بار دربارهٔ این برنامه صحبت کرده‌ایم،"
        val b = "چون قرار نیست مردم برای دریافت خدمات هزینه‌ای پرداخت کنند."
        assertEquals(listOf(a, b), RaviPhrasing.split("$a $b", 100))
        val introduction = "او گفت: "
        val text = introduction + "بسیاری از مردم امروز دستگاه‌های ساخت شرکت‌های گوناگون را با دقت بررسی می‌کنند."
        assertEquals(listOf(text), RaviPhrasing.split(text, 60))
    }

    @Test fun splitsAtAClauseButNeverInsideACompoundNumberOrWord() {
        val a = "بازدیدکنندگان امسال فرصت بیشتری برای دیدن نمایشگاه دارند"
        val b = "و بسیاری برای نخستین بار به این شهر سفر می‌کنند."
        assertEquals(listOf(a, b), RaviPhrasing.split("$a $b", 90))
        val number = "تعداد بازدیدکنندگان در سال گذشته بیست و چهار هزار و سیصد و پنجاه نفر اعلام شد."
        assertEquals(listOf(number), RaviPhrasing.split(number, 60))
        val noun = "در این صفحه فاصلهٔ بین دو سمت راست و چپ تصویر برای چاپ روی کاغذ تنظیم می‌شود."
        assertEquals(listOf(noun), RaviPhrasing.split(noun, 60))
    }
}
