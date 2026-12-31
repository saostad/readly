package app.readly.input.pdf

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/** A single serial worker owns the parser. Only playback can advance the window. */
internal class PdfPageQueue(
    private val count: Int,
    private val worker: Executor,
    private val load: (page: Int, cancelled: () -> Boolean) -> PdfPageDraft,
    private val release: () -> Unit,
    private val onError: (Exception) -> Unit,
    private val onBackgroundError: (Exception) -> Unit,
    private val maxEmptyPages: Int = PdfLimits().maxEmptyPages,
    private val skipPageNumbers: Boolean = PdfFiles.DEFAULT_SKIP_PAGE_NUMBERS,
    private val bookText: (String, Boolean) -> BookText? = { _, _ -> null },
) : AutoCloseable {
    @Volatile private var closed = false
    private val generation = AtomicInteger()
    // Accessed on the worker only. A request queued behind OCR consumes that same result.
    private var ahead: PdfPageDraft? = null
    private var attempted = 0

    fun playing(page: Int) {
        if (closed || page >= count) return
        val token = generation.get()
        worker.execute {
            val cancelled = { closed || generation.get() != token }
            if (cancelled() || attempted == page + 1) return@execute
            attempted = page + 1
            try {
                val next = load(page + 1, cancelled)
                if (!cancelled()) ahead = next
            } catch (error: Exception) {
                if (!cancelled()) onBackgroundError(error)
            }
        }
    }

    /** Only an explicit demand may skip blanks. A speculative blank never starts another scan. */
    fun request(page: Int, backwards: Boolean, loading: (Int) -> Unit, ready: (PdfPlaybackPage?) -> Unit) {
        require(page in 1..count)
        worker.execute {
            try {
                var number = page
                var empty = 0
                while (!closed && number in 1..count) {
                    val cached = ahead?.takeIf { it.page + 1 == number }
                    ahead = null
                    if (cached == null) loading(number)
                    val draft = cached ?: load(number) { closed }
                    val result = PdfPlaybackPage(draft, skipPageNumbers, bookText)
                    if (closed) return@execute
                    if (PdfText.hasReadableText(result.book?.text ?: result.text)) {
                        ready(result)
                        return@execute
                    }
                    number += if (backwards) -1 else 1
                    if (++empty >= maxEmptyPages && number in 1..count) {
                        throw PdfImportException("No readable text on $empty consecutive pages. Check OCR settings or open page $number from Library.")
                    }
                }
                if (!closed) ready(null)
            } catch (error: Exception) {
                if (!closed) onError(error)
            }
        }
    }

    private fun releaseSource() {
        try {
            release()
        } catch (error: Exception) {
            onBackgroundError(error)
        }
    }

    fun pause() {
        generation.incrementAndGet()
        worker.execute {
            attempted = ahead?.page?.plus(1) ?: 0
            releaseSource()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        generation.incrementAndGet()
        worker.execute {
            ahead = null
            releaseSource()
        }
    }
}
