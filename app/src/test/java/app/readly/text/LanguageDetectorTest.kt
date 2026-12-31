package app.readly.text

import org.junit.Assert.assertEquals
import org.junit.Test

class LanguageDetectorTest {

    @Test
    fun inlineEnglishTermsKeepThePersianReader() {
        for (line in listOf(
            "بعد از Update، هم Performance بهتر شد و هم Battery Life.",
            "برای بررسی به بخش Performance Management برو.",
            "در Android Studio و GitHub Actions",
            "نسخه ۲٫۱ با Google Play Console",
        )) {
            assertEquals(line, "fa", LanguageDetector.dominant(line))
        }
        assertEquals("en", LanguageDetector.dominant("۱. AI"))
        assertEquals("en", LanguageDetector.dominant("Battery Life and Performance"))
    }

    @Test
    fun dominant_persianParagraph_returnsFa() {
        assertEquals(
            "fa",
            LanguageDetector.dominant(
                "این یک متن فارسی است که باید به درستی تشخیص داده شود. " +
                    "زبان فارسی دارای حروفی مانند پ و گ و چ است که در عربی نیست.",
            ),
        )
    }

    @Test
    fun dominant_arabicParagraph_returnsAr() {
        assertEquals(
            "ar",
            LanguageDetector.dominant(
                "هذا نص عربي يجب أن يتم التعرف عليه بشكل صحيح. " +
                    "اللغة العربية لغة جميلة يتحدث بها ملايين الناس حول العالم.",
            ),
        )
    }

    @Test
    fun dominant_englishParagraph_returnsEn() {
        assertEquals(
            "en",
            LanguageDetector.dominant(
                "This is a plain English paragraph. It has no Arabic-script letters at all.",
            ),
        )
    }

    @Test
    fun dominant_englishWithOnePersianQuote_returnsEn() {
        assertEquals(
            "en",
            LanguageDetector.dominant(
                "The reporter quoted the sign at length. Witnesses in the crowd read it " +
                    "aloud, and the translation spread quickly through the evening news. " +
                    "این یک نقل قول است.",
            ),
        )
    }

    @Test
    fun dominant_emptyOrDigits_returnsEn() {
        assertEquals("en", LanguageDetector.dominant(""))
        assertEquals("en", LanguageDetector.dominant("123 … !!!"))
    }

    @Test
    fun dominant_russianParagraph_returnsRu() {
        assertEquals(
            "ru",
            LanguageDetector.dominant(
                "Это русский текст, который должен быть распознан правильно. " +
                    "Русский язык использует кириллический алфавит для письма.",
            ),
        )
    }

    @Test
    fun dominant_englishWithRussianQuote_returnsEn() {
        assertEquals(
            "en",
            LanguageDetector.dominant(
                "The reporter quoted the sign at length. Witnesses in the crowd read it " +
                    "aloud, and the translation spread quickly through the evening news. " +
                    "Это цитата.",
            ),
        )
    }
}
