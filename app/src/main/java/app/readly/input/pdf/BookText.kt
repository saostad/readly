package app.readly.input.pdf

import app.readly.text.Chunk

/** A page-sized reading view. Masking keeps the original offsets valid across multi-sentence citations. */
internal class BookText(val source: String, ocr: Boolean) {
    val looksLikeScannedBook: Boolean
    val text: String

    init {
        val mask = source.toCharArray()
        var hasCitation = false
        var hasOcrNoise = false
        if (ocr) {
            // Two columns of Latin footnotes under RTL prose can come back as .2 .1 .4 .3.
            // Only trim a trailing block with both reversed pairs after a sentence break.
            val notes = notePairs.find(source)
            if (notes != null && !endOfBody.containsMatchIn(source.substring(notes.range.last + 1))) {
                val boundary = endOfBody.findAll(source.substring(0, notes.range.first)).lastOrNull()
                if (boundary != null) {
                    mask.fill(' ', boundary.range.last + 1)
                    hasOcrNoise = true
                }
            }
            for (match in mixedNumber.findAll(source)) {
                // Persian-only OCR can turn a Latin abbreviation into a long ASCII
                // digit run ending in an Eastern digit. Preserve IDs and quantities.
                val start = match.range.first
                val previous = source.substring(source.lastIndexOf(' ', start - 2) + 1, start)
                if (quantity.matchesAt(source, match.range.last + 1) || identifier.matches(previous.trim())) continue
                mask.fill(' ', start, match.range.last + 1)
                hasOcrNoise = true
            }
            // Some scans lose the closing parenthesis and the last year. Require
            // two complete citations and a final author marker before the prose.
            for (match in unclosed.findAll(source)) {
                val content = match.groupValues[1]
                val first = content.substringBefore('؛')
                val second = content.substringAfter('؛', "").substringBefore('؛')
                if (!citation(first) || !citation(second)) continue
                val tail = content.substringAfter('؛').substringAfter('؛', "")
                val end = lastAuthor.find(tail) ?: continue
                val resume = match.range.last + 1 - tail.length + end.range.last + 1
                mask.fill(' ', match.range.first, resume)
                mask[match.range.first] = '.'
                hasCitation = true
            }
        }
        for (match in parentheses.findAll(source)) {
            if (!citation(match.groupValues[1])) continue
            mask.fill(' ', match.range.first, match.range.last + 1)
            // The original chunker can split at a semicolon inside a citation.
            // Leave the stop with the preceding prose, not at the next sentence.
            val next = match.range.last + 1
            if (next < mask.size && mask[next] in ".!?؟،,؛;") {
                mask[match.range.first] = mask[next]
                mask[next] = ' '
            }
            hasCitation = true
        }
        for (match in bracketed.findAll(source)) {
            if (!match.value.contains(fourDigits)) mask.fill(' ', match.range.first, match.range.last + 1)
        }
        for (match in superscript.findAll(source)) {
            val word = match.groupValues[1]
            if (word.length > 1 && word !in units) mask.fill(' ', match.range.first + word.length, match.range.last + 1)
        }
        looksLikeScannedBook = hasCitation && hasOcrNoise
        text = mask.concatToString()
    }

    /** Keep each original sentence number even if the preceding citation filled a whole chunk. */
    fun sentences(original: List<Chunk>): List<IndexedValue<Chunk>> = original.mapIndexedNotNull { index, chunk ->
        val part = text.substring(chunk.start, chunk.end)
        val value = part.replace(emptyParentheses, "").replace(whitespace, " ").trim().replace(beforePunctuation, "")
        if (PdfText.hasReadableText(value)) IndexedValue(index, chunk.copy(text = value)) else null
    }

    companion object {
        // Avoid sanitizing or splitting an ordinary scanned page twice during detection.
        fun mightBeBook(text: String): Boolean =
            '(' in text && (mixedNumber.containsMatchIn(text) || notePairs.containsMatchIn(text))

        private val parentheses = Regex("""\(([^()\n]+)\)""")
        private val unclosed = Regex("""\(([^()\n]+)(?=\(|\n|$)""")
        private val lastAuthor = Regex("""[،,]\s*\p{Nd}+\s+(?=\p{L})""")
        private val year = Regex("""(?<!\d)(?:1[0-9]{3}|20[0-9]{2})[a-z]?(?!\d)""", RegexOption.IGNORE_CASE)
        private val prose = Regex("""(?:^|\s)(?:سال|سال‌های|در|از|تا|بین|بود|است|شد|تولد|حدود|بیش|نسخه|مدل|شماره|فصل|کد|قیمت|in|during|between|since|until|born|from|to|year|was|is|version|model|number|code|chapter|page|figure)(?:\s|$)""", RegexOption.IGNORE_CASE)
        private val fourDigits = Regex("""\p{Nd}{4}""")
        private val bracketed = Regex("""\[\s*\p{Nd}+(?:\s*[,،;؛–—-]\s*\p{Nd}+)*\s*]""")
        private val superscript = Regex("""(?<!\p{L})(\p{L}++)[⁰¹²³⁴⁵⁶⁷⁸⁹]+(?=[\s.,;؛،!?؟]|$)""")
        private val units = setOf("mm", "cm", "km", "ft", "in", "yd", "mi")
        private val mixedNumber = Regex("""(?<![\p{L}\p{Nd}./٫٬$€£-])[0-9]{4,}[۰-۹٠-٩](?![\p{L}\p{Nd}%٪٫٬/])""")
        private val quantity = Regex("""\s*(?:تومان|ریال|دلار|نفر|درصد|عدد|متر|کیلو|گرم|واحد|هزار|میلیون|سال|روز|ساعت|[٪%]|[.,]\d)""")
        private val identifier = Regex("""(?:کد|شماره|شناسه|تلفن|قیمت|مبلغ|صفحه|سال|فصل)[:：]?""")
        private val notePairs = Regex("""[.,]2\b[^.,\n]*(?<!\p{Nd})[.,]1\b[^.,\n]*[.,]4\b[^.,\n]*[.,]3\b""")
        private val endOfBody = Regex("""[.!?؟]\s+|\n\n""")
        private val beforePunctuation = Regex(""" +(?=[،؛؟.,;:!?])""")
        private val emptyParentheses = Regex("""\(\s*\)""")
        private val whitespace = Regex("""\s+""")

        private fun citation(content: String): Boolean {
            // A year alone or a parenthetical statement about a date is part of the book.
            val normalized = buildString {
                for (ch in content.trim()) append(if (ch.isDigit()) ch.digitToInt().digitToChar() else ch)
            }
            val date = year.find(normalized) ?: return false
            val author = normalized.substring(0, date.range.first).trim()
            if (author.none(Char::isLetter) || prose.containsMatchIn(normalized)) return false
            val suffix = normalized.substring(date.range.last + 1).trim()
            return suffix.isEmpty() || suffix.first() in ",،;؛:" || year.containsMatchIn(suffix)
        }
    }
}
