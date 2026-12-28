package app.readly.text

import org.junit.Assert.assertEquals
import org.junit.Test

/** Port of the `fa_text.rs` unit tests in smart-voices. */
class FaTextTest {
    @Test
    fun keepStageAndScenarioTogetherBeforeTheNextColumn() {
        assertEquals("۴ نفره با کد 9 خط تیره 3. نمایشگر", FaText.expand("۴ نفره (۹-۳)، نمایشگر"))
        assertEquals("مرحله (9 خط تیره 2)، بعد", FaText.expand("مرحله (۹-۲)، بعد"))
    }


    @Test
    fun technicalNumbersHaveDifferentReadings() {
        assertEquals("نسخهٔ 0 نقطه 1 نقطه 126", FaText.expand("نسخهٔ v0.1.126"))
        assertEquals("وی 2 نقطه 10 نقطه 0 3", FaText.expand("v2.10.03"))
        assertEquals("build-وی 1 نقطه 2 نقطه 3 دات apk", FaText.expand("build-v1.2.3.apk"))
        assertEquals("مرحله (9 خط تیره 2)", FaText.expand("مرحله (۹-۲)"))
        assertEquals("از ۲ تا ۵ (3 تا 4 روز)", FaText.expand("از ۲ تا ۵ (۳-۴ روز)"))
        assertEquals("کامیت 0 دی اِف 6 7 9 بی", FaText.expand("کامیت 0df679b"))
        assertEquals("۳٫۰۵ تا ۴٫۲", FaText.expand("۳٫۰۵–۴٫۲"))
        assertEquals("PR شماره 5 3 2 7", FaText.expand("PR #5327"))
        assertEquals("۵۹٫۶ و ۵۹٫۵ fps", FaText.expand("۵۹٫۶ / ۵۹٫۵ fps"))
    }

    @Test
    fun datesAndTimes() {
        assertEquals("ساعت 8 و 30 دقیقه صبح", FaText.expand("ساعت ۸:۳۰ صبح"))
        assertEquals("10", FaText.expand("۱۰:۰۰"))
        assertEquals("8 و 5 دقیقه و 9 ثانیه", FaText.expand("08:05:09"))
        assertEquals("14 مهر 1405", FaText.expand("۱۴۰۵/۰۷/۱۴"))
        assertEquals("13 نوامبر 2026", FaText.expand("2026-11-13"))
        assertEquals("۱۴۰۵/۱۳/۰۱", FaText.expand("۱۴۰۵/۱۳/۰۱"))
    }

    @Test
    fun currencySymbolsAndAbbreviations() {
        assertEquals("25 دلار", FaText.expand("$۲۵"))
        assertEquals("20 یورو", FaText.expand("۲۰€"))
        assertEquals("5 میلیون دلار", FaText.expand("$۵ میلیون"))
        assertEquals("25 درجه سانتی\u200Cگراد", FaText.expand("۲۵°C"))
        assertEquals("2 به\u200Cعلاوه 2 مساوی 4", FaText.expand("۲+۲=۴"))
        assertEquals("a ات b دات com", FaText.expand("a@b.com"))
        assertEquals("3.5", FaText.expand("3.5"))
        assertEquals("سال ۱۳۵۷ هجری شمسی", FaText.expand("سال ۱۳۵۷ ه.ش"))
        assertEquals("۵۰۰ قبل از میلاد", FaText.expand("۵۰۰ ق.م."))
        assertEquals("شماره 3", FaText.expand("#۳"))
    }

    @Test
    fun rangesSignsAndDecimals() {
        assertEquals("0912-345-6789", FaText.expand("0912-345-6789"))
        assertEquals("978-3-16", FaText.expand("978-3-16"))
        assertEquals("1404 تا 1405", FaText.expand("۱۴۰۴–۱۴۰۵"))
        assertEquals("5 تا 10 نفر", FaText.expand("۵-۱۰ نفر"))
        assertEquals("021-88776655", FaText.expand("021-88776655"))
        assertEquals("دما منفی 5 درجه", FaText.expand("دما -۵ درجه"))
        assertEquals("3.5 درصد", FaText.expand("۳/۵ درصد"))
        assertEquals("متن ساده بدون عدد.", FaText.expand("متن ساده بدون عدد."))
    }
}
