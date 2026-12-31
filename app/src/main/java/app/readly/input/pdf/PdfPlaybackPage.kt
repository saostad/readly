package app.readly.input.pdf

/** A reading view of one page. Keep the saved text and OCR metadata intact. */
internal class PdfPlaybackPage(
    draft: PdfPageDraft,
    skipPageNumbers: Boolean,
    bookText: (String, Boolean) -> BookText? = { _, _ -> null },
) {
    val page = draft.page
    val source = draft.source
    val text = if (skipPageNumbers) withoutFooter(draft.text, page + 1) else draft.text
    val book = bookText(text, source == PdfPageSource.OCR)
    val removedFooter = text.length != draft.text.length

    companion object {
        private val footer = Regex(
            """(^|\s+)[\u200e\u200f\u061c]*(?:(Page|صفحه)\s+)?(?:[–—]\s*)?([0-9۰-۹٠-٩]+)(?:\s*[–—])?[\u200e\u200f\u061c]*$""",
            RegexOption.IGNORE_CASE,
        )
        private val reference = Regex("""\b(?:fig|no|vol|p|pp|eq|sec|ch|art)\.$""", RegexOption.IGNORE_CASE)

        /** Preserve a footer's paragraph boundary before normalization joins wrapped lines. */
        fun preserveFooterBreak(draft: PdfPageDraft): PdfPageDraft {
            val raw = draft.text.trimEnd()
            val boundary = raw.lastIndexOfAny(charArrayOf('\r', '\n'))
            if (boundary < 0) return draft
            val tail = raw.substring(boundary + 1).trim()
            val match = footer.matchEntire(tail) ?: return draft
            if (match.groupValues[3].toIntOrNull() != draft.page + 1) return draft
            return draft.copy(text = raw.substring(0, boundary).trimEnd() + "\n\n" + tail)
        }

        private fun withoutFooter(raw: String, number: Int): String {
            val match = footer.find(raw) ?: return raw
            if (match.groupValues[3].toIntOrNull() != number) return raw
            val body = raw.substring(0, match.range.first)
            if (body.isEmpty()) return if (match.groups[2] == null) "" else raw
            // OCR often folds the footer into the final line. Only accept it after a
            // sentence boundary, never as part of a value, citation or reference.
            if ('\n' !in match.groupValues[1]) {
                val last = body.trimEnd('"', '\'', '»', '”', ')')
                if (last.isEmpty() || last.last() !in ".!?؟。…" || reference.containsMatchIn(last)) return raw
            }
            return body
        }
    }
}
