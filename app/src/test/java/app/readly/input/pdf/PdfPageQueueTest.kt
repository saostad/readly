package app.readly.input.pdf

import app.readly.playback.LoadingStep
import app.readly.playback.ReaderSnapshot
import app.readly.playback.ReaderStatus
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PdfPageQueueTest {
    private class Book(val blanks: Set<Int> = emptySet()) : Executor {
        val pending = ArrayDeque<Runnable>()
        val loads = mutableListOf<Int>()
        val played = mutableListOf<Int?>()
        val errors = mutableListOf<Exception>()
        val backgroundErrors = mutableListOf<Exception>()
        var releases = 0
        var duringLoad: ((() -> Boolean) -> Unit)? = null
        override fun execute(command: Runnable) { pending.addLast(command) }
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }

        val queue = PdfPageQueue(440, this, { page, cancelled ->
            loads += page
            duringLoad?.invoke(cancelled)
            PdfPageDraft(page - 1, if (page in blanks) "" else "Page $page", PdfPageSource.OCR, "test", null)
        }, { releases++ }, errors::add, backgroundErrors::add)

        fun request(page: Int, backwards: Boolean = false) =
            queue.request(page, backwards, {}) { played += it?.page?.plus(1) }
    }

    @Test fun playbackIsTheOnlyTriggerForOnePageOfLookahead() {
        val book = Book()
        book.request(1)
        book.drain()
        assertEquals(listOf(1), book.loads)
        assertEquals(listOf(1), book.played)
        book.queue.playing(1)
        book.queue.playing(1)
        book.drain()
        assertEquals(listOf(1, 2), book.loads)
        assertEquals(listOf(1), book.played)
        book.request(2)
        book.drain()
        assertEquals(listOf(1, 2), book.played)
        book.queue.playing(2)
        book.queue.close()
        book.drain()
        assertEquals(listOf(1, 2), book.loads)
        assertEquals(1, book.releases)
    }

    @Test fun matchingFooterAloneDoesNotCountAsAReadablePage() {
        val loads = mutableListOf<Int>()
        val queue = PdfPageQueue(440, Executor { it.run() }, { page, _ ->
            loads += page
            val text = if (page == 13) "۱۳" else "Chapter text. 14"
            PdfPageDraft(page - 1, text, PdfPageSource.OCR, "test", null)
        }, {}, { throw it }, { throw it })
        queue.use {
            it.request(13, false, {}) { result ->
                assertEquals(13, result!!.page)
                assertEquals("Chapter text.", result.text)
            }
        }
        assertEquals(listOf(13, 14), loads)
    }

    @Test fun jumpingStartsAtTheRequestedPageAndTheLastPageNeverLooksAhead() {
        val book = Book()
        book.request(439)
        book.drain()
        book.queue.playing(439)
        book.request(440)
        book.drain()
        book.queue.playing(440)
        book.drain()
        assertEquals(listOf(439, 440), book.loads)
        assertEquals(book.loads, book.played)
    }

    @Test fun speculativeBlankWaitsUntilPlaybackNeedsItAndPreservesRealPageNumbers() {
        val book = Book(setOf(2, 3, 439, 440))
        book.queue.playing(1)
        book.drain()
        assertEquals(listOf(2), book.loads)
        book.request(2)
        book.request(3, backwards = true)
        book.request(439)
        book.drain()
        assertEquals(listOf(2, 3, 4, 3, 2, 1, 439, 440), book.loads)
        assertEquals(listOf(4, 1, null), book.played)
    }

    @Test fun anUnreadableBookCannotTriggerAFullScan() {
        val book = Book((1..440).toSet())
        book.request(1)
        book.drain()
        assertEquals(listOf(1, 2, 3), book.loads)
        assertEquals(1, book.errors.size)
        assertTrue(book.played.isEmpty())
    }

    @Test fun stopDuringOcrCancelsTheWorkerAndSuppressesStaleCallbacks() {
        val book = Book()
        book.duringLoad = { cancelled ->
            book.queue.close()
            assertTrue(cancelled())
        }
        book.request(8)
        book.drain()
        assertEquals(listOf(8), book.loads)
        assertTrue(book.played.isEmpty())
        assertEquals(1, book.releases)
    }

    @Test fun pauseCancelsPendingWorkAndResumeDoesNotRepeatACompletedPage() {
        val book = Book()
        book.queue.playing(3)
        book.queue.pause()
        book.drain()
        assertTrue(book.loads.isEmpty())
        book.queue.playing(3)
        book.drain()
        book.queue.pause()
        book.queue.playing(3)
        book.drain()
        assertEquals(listOf(4), book.loads)
        assertEquals(2, book.releases)
    }

    @Test fun backgroundFailureDoesNotStopCurrentPageAndDemandFailureIsReported() {
        val book = Book()
        book.duringLoad = { throw PdfImportException("OCR failed") }
        book.queue.playing(9)
        book.drain()
        assertEquals(1, book.backgroundErrors.size)
        assertTrue(book.errors.isEmpty())
        book.request(10)
        book.drain()
        assertEquals(1, book.errors.size)
        assertTrue(book.played.isEmpty())
    }

    @Test fun cachedCharacterBudgetIncludesPageSeparatorsButNotEmptyPages() {
        val limits = PdfLimits(maxTextChars = 10_000)
        assertEquals(9_995, PdfText.updatedSize(9_995, "", limits))
        assertEquals(10_000, PdfText.updatedSize(9_995, "abc", limits))
        assertThrows(PdfImportException::class.java) { PdfText.updatedSize(9_995, "abcd", limits) }
    }

    @Test fun loadingUsesPdfProgressInsteadOfAnArticleLabel() {
        val snap = ReaderSnapshot(status = ReaderStatus.FETCHING, documentId = "test", currentPage = 2,
            totalPages = 440, currentText = "Preparing page 2")
        assertEquals(LoadingStep(LoadingStep.Kind.PDF_PAGE, "Preparing page 2", null), LoadingStep.of(snap))
    }
}
