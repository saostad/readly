package app.readly.playback

import app.readly.text.Chunk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class PlaybackReserveTest {
    private class Sink : AudioSink {
        val output = mutableListOf<Float>()
        val firstWrite = CountDownLatch(1)
        override fun write(samples: FloatArray, isStopped: () -> Boolean) = error("Should write slices")
        override fun writeSlice(samples: FloatArray, from: Int, until: Int, isStopped: () -> Boolean) {
            for (i in from until until) output.add(samples[i])
            firstWrite.countDown()
        }
        override fun flush() = Unit
        override fun drain() = Unit
    }

    private val sink = Sink()
    private val filling = CountDownLatch(1)
    private val done = CountDownLatch(1)
    private val failure = AtomicReference<Throwable>()
    private val clock = AtomicLong()
    private var stepNanos = 0L
    private fun pipeline(
        count: Int = 1,
        synth: (Int, (FloatArray) -> Unit) -> Unit,
    ) = ChunkPipeline(
        chunks = List(count) { Chunk("word", 0, 4) },
        startIndex = 0,
        sampleRate = 100,
        reserveMs = 3000,
        nanoTime = { filling.countDown(); clock.getAndAdd(stepNanos) },
        synth = { index, _, emit -> synth(index, emit) },
        sink = sink,
        onChunkStarted = {},
        onFinished = { done.countDown() },
        onError = { failure.set(it); done.countDown() },
    )

    private fun CountDownLatch.awaitSignal() {
        assertTrue("Pipeline stalled", await(2, TimeUnit.SECONDS))
    }

    @Test fun shortFollowUpGetsAHeadStartBoundedByThePhonesFirstSynthesis() {
        checkOpening("tip", synthesisMs = 1200, expectedWaitMs = 1200)
    }

    @Test fun slowDeviceStillHonoursTheConfiguredWaitLimit() {
        checkOpening("tip", synthesisMs = 5000, expectedWaitMs = 3000)
    }

    @Test fun longFollowUpPlaysImmediatelyWhenTheOpeningFillsTheReserve() {
        checkOpening("another long sentence", synthesisMs = 1200, expectedWaitMs = 0)
    }

    @Test fun freshOpeningPlaysBeforeTheShortSecondSentenceWhenThereIsEnoughAudio() {
        checkFreshOpening(synthesisMs = 2353, expectedDelayMs = 0)
    }

    @Test fun slowerOpeningWaitsOnlyForTheEstimatedShortfall() {
        // 5.5 s for 55 characters predicts 6.2 s for the next 24 + 38.
        // The first 5.25 s of reviewed audio already covers most of that.
        checkFreshOpening(synthesisMs = 5500, expectedDelayMs = 950)
    }

    @Test fun freshOpeningNeverExceedsTheConfiguredMaximumWait() {
        checkFreshOpening(synthesisMs = 9000, expectedDelayMs = 3000)
    }

    private fun checkFreshOpening(synthesisMs: Long, expectedDelayMs: Long) {
        checkOpening("م".repeat(24), synthesisMs, expectedDelayMs,
            first = "م".repeat(55), third = "م".repeat(38), samples = 525, start = 0)
    }

    private fun checkOpening(
        next: String, synthesisMs: Long, expectedWaitMs: Long,
        first: String = "long opening", third: String = "next", samples: Int = 600, start: Int = 1,
    ) {
        // Deliver the opening in small PCM blocks before the consumer
        // inspects its lead, just as Ravi does.
        val text = List(start) { "before" } + listOf(first, next, third)
        val openingReady = CountDownLatch(1)
        val produced = TimeUnit.MILLISECONDS.toNanos(synthesisMs)
        val expectedStart = produced + TimeUnit.MILLISECONDS.toNanos(expectedWaitMs)
        val startedAt = AtomicLong(-1)
        val p = ChunkPipeline(
            chunks = text.map { Chunk(it, 0, it.length) },
            startIndex = start, sampleRate = 100, reserveMs = 3000, sink = sink,
            nanoTime = {
                when {
                    clock.get() == 0L -> clock.getAndSet(produced)
                    filling.count != 0L -> {
                        openingReady.awaitSignal()
                        filling.countDown()
                        clock.get()
                    }
                    else -> clock.updateAndGet { if (it < expectedStart) expectedStart else it + produced }
                }
            },
            synth = { i, _, emit ->
                if (i == start) {
                    for (offset in 0 until samples step 100) {
                        emit(FloatArray(minOf(100, samples - offset)) { 1f })
                    }
                    openingReady.countDown()
                } else {
                    sink.firstWrite.awaitSignal()
                    emit(FloatArray(100) { (i - start + 1).toFloat() })
                }
            },
            onChunkStarted = { if (it == start) startedAt.set(clock.get()) },
            onFinished = { done.countDown() },
            onError = { failure.set(it); done.countDown() },
        )
        try {
            p.start()
            done.awaitSignal()
            assertNull(failure.get())
            assertEquals(expectedStart, startedAt.get())
            assertEquals(List(samples) { 1f } + List(100) { 2f } + List(100) { 3f }, sink.output)
        } finally { p.stop() }
    }

    @Test fun shortFirstBurstBuildsALeadAndLongBurstStartsBeforeProducerFinishes() {
        val release = CountDownLatch(1)
        val input = FloatArray(300) { it.toFloat() }
        val pipeline = pipeline { _, emit ->
            emit(input.copyOfRange(0, 33))
            release.awaitSignal()
            emit(input.copyOfRange(33, input.size))
            sink.firstWrite.awaitSignal()
        }
        try {
            pipeline.start()
            filling.awaitSignal()
            assertEquals(1L, sink.firstWrite.count)
            release.countDown()
            done.awaitSignal()
            assertNull(failure.get())
            assertEquals(input.toList(), sink.output)
        } finally {
            release.countDown()
            pipeline.stop()
        }
    }

    @Test fun finishAndChunkBudgetBothReleaseAnUnderfilledReserve() {
        // Thirteen tiny chunks force the producer to wait at the twelve-chunk limit.
        val pipeline = pipeline(13) { i, emit -> emit(floatArrayOf(i.toFloat())) }
        try {
            pipeline.start()
            done.awaitSignal()
            assertNull(failure.get())
            assertEquals(List(13) { it.toFloat() }, sink.output)
        } finally { pipeline.stop() }
    }

    @Test fun oneShortSentenceDrainsWithoutWaitingOutTheTimer() {
        val pipeline = pipeline { _, emit -> emit(floatArrayOf(0.5f)) }
        try {
            pipeline.start()
            done.awaitSignal()
            assertNull(failure.get())
            assertEquals(listOf(0.5f), sink.output)
        } finally { pipeline.stop() }
    }

    @Test fun anExpiredDeadlineReleasesTheFirstPieceEvenIfTheProducerIsStillBusy() {
        stepNanos = TimeUnit.MILLISECONDS.toNanos(3000)
        val pipeline = pipeline { _, emit ->
            emit(floatArrayOf(0.25f))
            sink.firstWrite.awaitSignal()
            emit(floatArrayOf(0.5f))
        }
        try {
            pipeline.start()
            done.awaitSignal()
            assertNull(failure.get())
            assertEquals(listOf(0.25f, 0.5f), sink.output)
        } finally { pipeline.stop() }
    }

    @Test fun stopWhileFillingDoesNotReleaseStaleAudio() {
        val hold = CountDownLatch(1)
        val pipeline = pipeline { _, emit ->
            emit(floatArrayOf(0.5f))
            hold.awaitSignal()
        }
        try {
            pipeline.start()
            filling.awaitSignal()
            pipeline.stop()
            assertTrue(sink.output.isEmpty())
            assertEquals(1L, done.count)
            assertNull(failure.get())
        } finally {
            hold.countDown()
            pipeline.stop()
        }
    }
}
