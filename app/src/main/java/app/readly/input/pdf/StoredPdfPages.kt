package app.readly.input.pdf

import android.content.Context
import android.util.Log

/** Open the expensive native readers only on cache misses. Confined to the PDF worker. */
internal class StoredPdfPages(
    private val context: Context,
    private val id: String,
    private val onOcr: (Int, Int) -> Unit,
) : AutoCloseable {
    private var source: PdfOcrPages? = null
    private var options: PdfOcrOptions? = null
    private var pageLimits: PdfLimits? = null
    private var cancelled: () -> Boolean = { false }

    fun load(page: Int, stopped: () -> Boolean): PdfPageDraft = PdfImportStore(context).use { store ->
        cancelled = stopped
        val limits = PdfFiles.limits(context)
        val ocr = PdfFiles.ocrOptions(context)
        val index = page - 1
        val saved = store.page(id, index)
        // Older imports wrote empty text-layer placeholders before their selected start.
        val placeholder = saved != null && saved.source == PdfPageSource.TEXT_LAYER && !PdfText.hasReadableText(saved.text)
        if (saved != null && !(placeholder && ocr.enabled)) {
            PdfText.updatedSize(0, saved.text, limits)
            Log.i("Readly", "PDF cache hit page=$page")
            return saved
        }
        if (options != ocr || pageLimits != limits) {
            close()
            options = ocr
            pageLimits = limits
        }
        val pages = source ?: PdfOcrPages(context, store.sourceFile(id), limits, ocr,
            { cancelled() }, onOcr).also { source = it }
        if (stopped()) throw java.util.concurrent.CancellationException()
        val draft = pages.readPage(index)
        if (stopped()) throw java.util.concurrent.CancellationException()
        Log.i("Readly", "PDF prepared page=$page source=${draft.source}")
        if (!ocr.enabled && !PdfText.hasReadableText(draft.text)) return draft
        store.savePage(id, PdfPlaybackPage.preserveFooterBreak(draft), limits, replaceEmptyLayer = placeholder)
    }

    override fun close() {
        val old = source
        source = null
        old?.close()
    }
}
