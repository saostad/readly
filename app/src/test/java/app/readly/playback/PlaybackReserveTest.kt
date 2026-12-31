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
