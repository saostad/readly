package app.readly.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSanitizerTest {

    @Test
    fun persianTableKeepsCellLabelsAlignedWithoutRepeatingEveryHeader() {
        val raw = "| نام | دوربین و حسگر | سرعت |\n|---|---|---|\n| پرواز | روشن | ۵۰ fps |\n| دویدن | | ۶۰ fps |"
        val text = TextSanitizer.sanitizePlain(raw)
        val display = "| نمایشگر | دوربین |\n|---|---|\n| ۶۰ هرتز | خاموش |"
        assertTrue(TextSanitizer.sanitizePlain(display).endsWith("۶۰ هرتز با دوربین خاموش."))
        assertEquals("این جدول 2 ردیف دارد.\n\nنام، دوربین و حسگر، سرعت.\n\nپرواز، دوربین روشن، ۵۰ fps.\n\nنام دویدن، سرعت ۶۰ fps.", text)
    }

    @Test
    fun sanitize_markdown_readmeFixture_producesSpokenProse() {
        val input = """
            ---
            title: Sample Doc
            author: Test
            ---

            # Hello World #

            This is *emphatic* and **strong** and __underlined__ and ~~gone~~ text with `inline code` and a [link](https://example.com/page) plus an image ![logo](pic.png), a [ref link][1] and <https://example.com/auto>.

            [1]: https://example.com/ref

            ## Features

            - First item
              - Nested one
              - Nested two
            - Second item with `code`
            - [ ] open task
            - [x] done task

            > A wise quote
            > across two lines.

            | Name | Age |
            | ---- | --- |
            | Alice | 30 |
            | Bob | 25 |

            ```kotlin
            fun main() {}
            ```

            ~~~
            tilde fenced
            ~~~

            Setext Title
            ===

            Emoji 🎉 test and bare https://example.com/abc, plus a footnote[^1].
            """.trimIndent()
        val expected = """
            Hello World.

            This is emphatic and strong and underlined and gone text with inline code and a link plus an image, a ref link and.

            Features.

            First item.

            Nested one.

            Nested two.

            Second item with code.

            open task.

            done task.

            A wise quote across two lines.

            Name, Age.

            Alice, 30.

            Bob, 25.

            Code block skipped.

            Code block skipped.

            Setext Title.

            Emoji test and bare, plus a footnote.
            """.trimIndent()
        assertEquals(expected, TextSanitizer.sanitize(input, SourceFormat.MARKDOWN))
    }

    @Test
    fun sanitize_plain_appliesSameMarkdownRules() {
        val input = "# Hello\n\nSome **bold** text and a [link](https://example.com/x)."
        val expected = "Hello.\n\nSome bold text and a link."
        assertEquals(expected, TextSanitizer.sanitize(input, SourceFormat.PLAIN))
        assertEquals(expected, TextSanitizer.sanitize(input, SourceFormat.MARKDOWN))
    }

    @Test
    fun sanitize_html_fixture_producesSpokenProse() {
        val input = """
            <html>
            <head><title>Ignored title</title><script>alert(1);</script><style>p { color: red; }</style></head>
            <body>
            <nav>Home | About</nav>
            <h1>Welcome</h1>
            <p>Hello &amp; welcome to <a href="https://example.com">Readly</a>.</p>
            <ul><li>First</li><li>Second</li></ul>
            <table><tr><th>Name</th><th>Age</th></tr><tr><td>Alice</td><td>30</td></tr></table>
            <pre>line1
            line2</pre>
            <p>Use <code>inline</code> code.</p>
            <footer>Footer text</footer>
            </body>
            </html>
            """.trimIndent()
        val expected = """
            Welcome.

            Hello & welcome to Readly.

            First.

            Second.

            Name, Age.

            Alice, 30.

            Code block skipped.

            Use inline code.
            """.trimIndent()
        assertEquals(expected, TextSanitizer.sanitize(input, SourceFormat.HTML))
    }

    @Test
    fun sanitize_html_nestedList_flattensWithPunctuation() {
        val input = "<ul><li>outer<ul><li>inner one</li><li>inner two</li></ul></li><li>tail</li></ul>"
        assertEquals(
            "outer.\n\ninner one.\n\ninner two.\n\ntail.",
            TextSanitizer.sanitize(input, SourceFormat.HTML),
        )
    }

    @Test
    fun sanitize_plain_prose_returnsIdentical() {
        val input = "Use snake_case_name in C# and rank #1. It costs 3 * 4 = 12 dollars."
        assertEquals(input, TextSanitizer.sanitize(input, SourceFormat.PLAIN))
    }

    @Test
    fun sanitize_emojiOnly_returnsEmpty() {
        assertEquals("", TextSanitizer.sanitize("🎉👍🏽🚀", SourceFormat.PLAIN))
        assertEquals("", TextSanitizer.sanitize("🎉👍🏽🚀", SourceFormat.MARKDOWN))
        assertEquals("", TextSanitizer.sanitize("<p>🎉👍🏽🚀</p>", SourceFormat.HTML))
    }

    @Test
    fun sanitize_symbolOnly_returnsEmpty() {
        assertEquals("", TextSanitizer.sanitize("*** ### ___", SourceFormat.PLAIN))
        assertEquals("", TextSanitizer.sanitize("*** ### ___", SourceFormat.MARKDOWN))
        assertEquals("", TextSanitizer.sanitize("<p>*** ### ___</p>", SourceFormat.HTML))
    }

    @Test
    fun sanitize_empty_returnsEmpty() {
        assertEquals("", TextSanitizer.sanitize("", SourceFormat.PLAIN))
        assertEquals("", TextSanitizer.sanitize("", SourceFormat.MARKDOWN))
        assertEquals("", TextSanitizer.sanitize("", SourceFormat.HTML))
    }

    @Test
    fun sanitize_punctuationRuns_keepSpokenForm() {
        assertEquals(
            "Wait… what?! This is cool!",
            TextSanitizer.sanitize("Wait... what?!! This is cool!!!", SourceFormat.PLAIN),
        )
        assertEquals(
            "Really? Yes…",
            TextSanitizer.sanitize("Really?? Yes..", SourceFormat.PLAIN),
        )
    }

    @Test
    fun sanitize_meaningfulSymbols_areKept() {
        val input = "It's 25°C today © 2026"
        assertEquals(input, TextSanitizer.sanitize(input, SourceFormat.PLAIN))
        val marks = "Nice™ product (®) → buy it ← § 5 ¶ 2 № 7 µ 100℉"
        assertEquals(marks, TextSanitizer.sanitize(marks, SourceFormat.PLAIN))
    }

    @Test
    fun sanitize_removalBeforePunctuation_leavesNoSpace() {
        assertEquals(
            "That was nice.",
            TextSanitizer.sanitize("That was nice 🎉.", SourceFormat.PLAIN),
        )
        // ™ is now a kept symbol, so this stays untouched.
        assertEquals("nice ™.", TextSanitizer.sanitize("nice ™.", SourceFormat.PLAIN))
    }

    @Test
    fun sanitize_inlineTags_doNotGlueWords() {
        assertEquals(
            "More Hidden text",
            TextSanitizer.sanitize(
                "<details><summary>More</summary>Hidden text</details>",
                SourceFormat.PLAIN,
            ),
        )
    }

    @Test
    fun sanitize_shortTitleLine_breaksBeforeNextSentence() {
        assertEquals(
            "Breaking News.\n\nThe market fell 3% today.",
            TextSanitizer.sanitize(
                "Breaking News\nThe market fell 3% today.",
                SourceFormat.PLAIN,
            ),
        )
    }

    @Test
    fun sanitize_hardWrappedProse_stillJoins() {
        val line1 = "The quick brown fox jumps over the lazy dog near the river bank today"
        val line2 = "And this next line starts uppercase but the first line is too long to split"
        assertTrue("fixture line must exceed the 60-char join guard", line1.length > 60)
        assertEquals(
            "$line1 $line2",
            TextSanitizer.sanitize("$line1\n$line2", SourceFormat.PLAIN),
        )
    }

    @Test
    fun sanitize_referenceMarkers_removedFromAllFormats() {
        val input = "Turns text into speech.[1] The reverse[2] process[citation needed] " +
            "reads aloud[note 1] every day[nb 2] or so[a]."
        val expected = "Turns text into speech. The reverse process reads aloud every day or so."
        assertEquals(expected, TextSanitizer.sanitize(input, SourceFormat.PLAIN))
        assertEquals(expected, TextSanitizer.sanitize(input, SourceFormat.MARKDOWN))
        assertEquals(
            expected,
            TextSanitizer.sanitize("<p>$input</p>", SourceFormat.HTML),
        )
    }

    @Test
    fun sanitize_html_wikipediaClutter_removed() {
        val input = """
            <html><body>
            <div class="hatnote">This article is about speech.</div>
            <p>Turns text into speech.<sup class="reference"><a href="#c1">[1]</a></sup>
            The reverse process<sup>[2]</sup> reads aloud.</p>
            <div class="navbox">Navigation box</div>
            <ol class="references"><li>↑ "AI Text to speech for videos". synthesia.io.</li></ol>
            </body></html>
            """.trimIndent()
        assertEquals(
            "Turns text into speech. The reverse process reads aloud.",
            TextSanitizer.sanitize(input, SourceFormat.HTML),
        )
    }

    @Test
    fun sanitize_table_emptyCells_dropped() {
        val markdown = "| x64 | \uD83C\uDF89 |  |\n| arm64 |  | \uD83D\uDE80 |"
        assertEquals(
            "x64.\n\narm64.",
            TextSanitizer.sanitize(markdown, SourceFormat.MARKDOWN),
        )
        val html = "<table><tr><td>x64</td><td>\uD83C\uDF89</td><td></td></tr></table>"
        assertEquals("x64.", TextSanitizer.sanitize(html, SourceFormat.HTML))
    }

    @Test
    fun sanitize_commaRuns_collapsed() {
        assertEquals(
            "Apples, oranges.",
            TextSanitizer.sanitize("Apples, [1], oranges.", SourceFormat.PLAIN),
        )
        assertEquals("x64.", TextSanitizer.sanitize("x64,,,,,.", SourceFormat.PLAIN))
    }

    @Test
    fun sanitize_badges_removed() {
        assertEquals(
            "and some text.",
            TextSanitizer.sanitize(
                "[![Ask DeepWiki](badge.svg)](https://deepwiki.com/foo) and some text.",
                SourceFormat.MARKDOWN,
            ),
        )
        assertEquals(
            "and some text.",
            TextSanitizer.sanitize(
                "<p><a href=\"https://deepwiki.com\">" +
                    "<img alt=\"Ask DeepWiki\" src=\"badge.svg\"></a> and some text.</p>",
                SourceFormat.HTML,
            ),
        )
    }

    @Test
    fun sanitize_barePicTokens_removedInAllFormats() {
        assertEquals(
            "Look at this!",
            TextSanitizer.sanitize("Look at this pic.x.com/AbC123!", SourceFormat.PLAIN),
        )
        assertEquals(
            "Look at this!",
            TextSanitizer.sanitize("Look at this pic.twitter.com/xYz456!", SourceFormat.MARKDOWN),
        )
        assertEquals(
            "Photo time.",
            TextSanitizer.sanitize("<p>Photo time pic.x.com/abc.</p>", SourceFormat.HTML),
        )
    }

    @Test
    fun sanitize_persianMarkdown_keepsLettersZwnjPunctuationAndDigits() {
        // ZWNJ (U+200C) joins Persian words; it must survive sanitizing.
        val joined = "می\u200Cخواهم"
        val input = "# عنوان\n\nاین یک متن **فارسی** است؟ بله، عدد ۱۲۳ است.\n\n$joined بروم."
        assertEquals(
            "عنوان.\n\nاین یک متن فارسی است؟ بله، عدد ۱۲۳ است.\n\n$joined بروم.",
            TextSanitizer.sanitize(input, SourceFormat.MARKDOWN),
        )
    }

    @Test
    fun sanitize_zwj_stillRemoved() {
        // ZWJ (U+200D) removal stays: it only ever joins emoji.
        assertEquals("ab", TextSanitizer.sanitize("a\u200Db", SourceFormat.PLAIN))
    }

    @Test
    fun sanitize_persianText_codeBlockAnnouncedInPersian() {
        val markdown = "این یک متن فارسی است و کد زیر خوانده نمی‌شود.\n\n```\nval x = 1\n```"
        assertEquals(
            "این یک متن فارسی است و کد زیر خوانده نمی‌شود.\n\nبلوک کد خوانده نشد.",
            TextSanitizer.sanitize(markdown, SourceFormat.MARKDOWN),
        )
        val html = "<p>این یک متن فارسی است و کد زیر خوانده نمی‌شود.</p><pre>line1\nline2</pre>"
        assertEquals(
            "این یک متن فارسی است و کد زیر خوانده نمی‌شود.\n\nبلوک کد خوانده نشد.",
            TextSanitizer.sanitize(html, SourceFormat.HTML),
        )
        // English text keeps the English announcement.
        assertEquals(
            "Some text.\n\nCode block skipped.",
            TextSanitizer.sanitize("Some text.\n\n```\nval x = 1\n```", SourceFormat.MARKDOWN),
        )
    }

    @Test
    fun forSystemTts_removesOnlyUrlsAndEmoji() {
        // System TTS speaks the app's text as given: markup, punctuation and line
        // breaks stay (as pauses); only URLs and emoji go.
        assertEquals(
            "Hello!  Visit \n\nSecond line, *with* emphasis.",
            TextSanitizer.forSystemTts(
                "Hello! 👋 Visit https://example.com/a\n\nSecond line, *with* emphasis.",
            ),
        )
        assertEquals("", TextSanitizer.forSystemTts("🎉🔥"))
        assertEquals("plain text", TextSanitizer.forSystemTts("  plain text  "))
    }

    @Test
    fun photoCreditsAreMetadataButReferencesInProseAndNonPhotoFiguresStay() {
        val html = """<p>Getty Images released a statement.</p>
            <figure><img src="news.jpg" alt="A red balloon"><p class="Copyright_copyright__123">Xbox</p>
            <figcaption>A picture caption.</figcaption></figure>
            <span class="photo-credit">Photo by Alicia</span>
            <figure><blockquote>Actual quote.</blockquote><figcaption>Quoted author</figcaption></figure>
            <figure><pre>code()</pre></figure>"""
        for (descriptions in listOf(false, true)) {
            val text = TextSanitizer.sanitize(html, SourceFormat.HTML, descriptions)
            assertFalse(text.contains("Xbox"))
            assertFalse(text.contains("Photo by Alicia"))
            assertTrue(text.contains("Getty Images released a statement."))
            assertTrue(text.contains("Actual quote."))
            assertTrue(text.contains("Quoted author"))
            assertTrue(text.contains("code()"))
            assertEquals(descriptions, text.contains("A picture caption."))
            assertEquals(descriptions, text.contains("A red balloon"))
        }
    }

    @Test
    fun hiddenText_offByDefault_onlyWhatIsShownIsRead() {
        val html = "<p>Before <img src=\"x.png\" alt=\"Chart of sales\"> after.</p>" +
            "<p><span class=\"visually-hidden\">Opens in a new window</span> Shown text.</p>"
        assertEquals("Before after.\n\nShown text.", TextSanitizer.sanitize(html, SourceFormat.HTML))
        assertEquals(
            "Before Chart of sales after.\n\nOpens in a new window Shown text.",
            TextSanitizer.sanitize(html, SourceFormat.HTML, readHiddenText = true),
        )
        val md = "Look ![A red bike](bike.png) here."
        assertEquals("Look here.", TextSanitizer.sanitize(md, SourceFormat.MARKDOWN))
        assertEquals("Look A red bike here.", TextSanitizer.sanitize(md, SourceFormat.MARKDOWN, readHiddenText = true))
    }
}
