package app.readly.playback

import app.readly.text.Chunk
import app.readly.tts.pocket.dornaFailure
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkPipelineTest {

    private companion object {
        const val SAMPLE_RATE = 1000 // 100-sample slices (~100 ms)
        const val TIMEOUT_S = 10L
    }

    private fun chunks(n: Int): List<Chunk> =
        List(n) { i -> Chunk("sentence $i", i, i + 1) }

    private fun samples(n: Int): FloatArray = FloatArray(n) { 0.1f }

    /** Sink that records writes and can block the first write until released. */
    private class FakeSink : AudioSink {
        val writes = Collections.synchronizedList(mutableListOf<Int>())
        val releaseFirstWrite = CountDownLatch(1)

        /** Trips after the first write lands. */
        val firstWriteDone = CountDownLatch(1)

        @Volatile
        var blockFirstWrite = false

        @Volatile
        var flushed = false

        @Volatile
        var drained = false

        override fun write(samples: FloatArray, isStopped: () -> Boolean) {
            if (blockFirstWrite) {
                blockFirstWrite = false
                assertTrue(releaseFirstWrite.await(TIMEOUT_S, TimeUnit.SECONDS))
            }
            writes.add(samples.size)
            firstWriteDone.countDown()
        }

        override fun flush() {
            flushed = true
        }

        override fun drain() {
            drained = true
        }

        fun totalSamples(): Int = writes.sum()
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_S * 1000
        while (!condition()) {
            assertTrue(message, System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    @Test
    fun exhaustedRaviTakeDoesNotFlushEarlierAudioOrLoseTheNextSentence() {
        val sink = FakeSink()
        val rejected = mutableListOf<Int>()
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(3),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { index, _, emit ->
                readSentence(
                    synthesize = {
                        emit(samples(100))
                        if (index == 1) throw dornaFailure(-10, "Ravi", "synthesis")
                    },
                    onRejected = { rejected.add(index) },
                )
            },
            sink = sink,
            onChunkStarted = {},
            onFinished = { finished.countDown() },
            onError = { throw AssertionError(it) },
        )
        try {
            pipeline.start()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertEquals(listOf(1), rejected)
            assertEquals(300, sink.totalSamples())
            assertTrue(sink.drained)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pdfOnlyRecoversSentenceErrorsDuringSynthesis() {
        for (code in listOf(-10, -7, -5)) {
            val failure = dornaFailure(code, "Ravi", "synthesis")
            var reported = false
            readSentence({ throw failure }, { reported = it === failure }, pdf = true)
            assertTrue(reported)
            for (operation in listOf("startup", "preparation", "shutdown")) {
                org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                    readSentence({ throw dornaFailure(code, "Ravi", operation) }, { failRecovery() }, pdf = true)
                }
            }
        }
        for (code in listOf(-1, -2, -3, -4, -6, -8, -9)) {
            org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                readSentence({ throw dornaFailure(code, "Ravi", "synthesis") }, { failRecovery() }, pdf = true)
            }
        }
    }

    private fun failRecovery(): Nothing = throw AssertionError("Unexpected sentence recovery")

    @Test
    fun missingModelStillStopsTheReader() {
        val failure = dornaFailure(-2, "Ravi", "startup")
        val actual = org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            readSentence({ throw failure }, { throw AssertionError("unexpected recovery") })
        }
        assertEquals(failure, actual)
    }

    @Test
    fun pipeline_reportsChunksInOrderThenFinishes() {
        val sink = FakeSink()
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = CountDownLatch(1)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val pipeline = ChunkPipeline(
            chunks = chunks(5),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, _, emit -> emit(samples(250)) },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = { errors.add(it) },
        )
        try {
            pipeline.start()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertEquals(listOf(0, 1, 2, 3, 4), started)
            assertTrue(errors.isEmpty())
            assertTrue(sink.drained)
            assertEquals(5 * 250, sink.totalSamples())
            // 250 samples at 100-sample slices = 3 writes per chunk.
            assertEquals(5 * 3, sink.writes.size)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_synthesizesWithin20sDurationBudget() {
        val sink = FakeSink().apply { blockFirstWrite = true }
        val synthCalls = Collections.synchronizedList(mutableListOf<Int>())
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(6),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { index, _, emit ->
                synthCalls.add(index)
                emit(samples(5 * SAMPLE_RATE))
            },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
        )
        try {
            pipeline.start()
            // The consumer is stuck writing chunk 0 (5 s); the 20 s budget holds
            // 4 chunks total (20 s / 5 s), then the producer must stall.
            waitFor("producer stalls at the 20 s budget") { synthCalls.size == 4 }
            Thread.sleep(300)
            assertEquals(listOf(0, 1, 2, 3), synthCalls)
            assertEquals(listOf(0), started)
            sink.releaseFirstWrite.countDown()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertEquals(listOf(0, 1, 2, 3, 4, 5), started)
            assertEquals(listOf(0, 1, 2, 3, 4, 5), synthCalls)
        } finally {
            sink.releaseFirstWrite.countDown()
            pipeline.stop()
        }
    }

    @Test
    fun slowSynthesisAddsOneBoundedLeadWithoutDelayingTheFirstWrite() {
        // Each take produces five seconds. With output held still, the queue
        // should reach the base 20 s plus one synthesis, never their sum.
        for ((cost, extra, expected) in listOf(Triple(5, 20, 5), Triple(20, 10, 6), Triple(30, 0, 4))) {
            val sink = FakeSink().apply { blockFirstWrite = true }
            val calls = Collections.synchronizedList(mutableListOf<Int>())
            val producer = AtomicReference<Thread>()
            val failure = AtomicReference<Throwable>()
            val started = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val clock = AtomicLong()
            val pipeline = ChunkPipeline(
                chunks = chunks(10), startIndex = 0, sampleRate = SAMPLE_RATE,
                maxExtraSeconds = extra, nanoTime = clock::get, sink = sink,
                synth = { index, _, emit ->
                    producer.set(Thread.currentThread())
                    calls.add(index)
                    clock.addAndGet(TimeUnit.SECONDS.toNanos(cost.toLong()))
                    emit(samples(5 * SAMPLE_RATE))
                },
                onChunkStarted = { started.countDown() }, onFinished = { finished.countDown() },
                onError = { failure.set(it); finished.countDown() },
            )
            try {
                pipeline.start()
                assertTrue(started.await(TIMEOUT_S, TimeUnit.SECONDS))
                waitFor("producer should park at the duration limit") {
                    producer.get().state == Thread.State.WAITING || calls.size > expected
                }
                assertEquals((0 until expected).toList(), calls)
                sink.releaseFirstWrite.countDown()
                assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
                assertEquals(null, failure.get())
                assertEquals(50 * SAMPLE_RATE, sink.totalSamples())
            } finally {
                sink.releaseFirstWrite.countDown()
                pipeline.stop()
            }
        }
    }

    @Test
    fun pipeline_shortChunks_hit12ChunkCapBeforeDurationBudget() {
        val sink = FakeSink().apply { blockFirstWrite = true }
        val synthCalls = Collections.synchronizedList(mutableListOf<Int>())
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(16),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { index, _, emit ->
                synthCalls.add(index)
                emit(samples(SAMPLE_RATE))
            },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
        )
        try {
            pipeline.start()
            // 1 s chunks: 12 s is under the 20 s budget, so the 12-chunk cap
            // stalls the producer at 12 chunks total.
            waitFor("producer stalls at the 12-chunk cap") { synthCalls.size == 12 }
            Thread.sleep(300)
            assertEquals((0..11).toList(), synthCalls)
            assertEquals(listOf(0), started)
            sink.releaseFirstWrite.countDown()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertEquals((0..15).toList(), started)
            assertEquals((0..15).toList(), synthCalls)
        } finally {
            sink.releaseFirstWrite.countDown()
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_stopDuringSynthesis_returnsQuicklyWithNoCallbacks() {
        val sink = FakeSink()
        val enteredSynth = CountDownLatch(1)
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = AtomicBooleanLatch()
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val pipeline = ChunkPipeline(
            chunks = chunks(4),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, isStopped, _ ->
                enteredSynth.countDown()
                while (!isStopped()) Thread.sleep(10)
            },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = { errors.add(it) },
        )
        try {
            pipeline.start()
            assertTrue(enteredSynth.await(TIMEOUT_S, TimeUnit.SECONDS))
            val begin = System.currentTimeMillis()
            pipeline.stop()
            assertTrue(
                "stop took ${System.currentTimeMillis() - begin} ms",
                System.currentTimeMillis() - begin < 5000,
            )
            Thread.sleep(200)
            assertTrue(started.isEmpty())
            assertTrue(errors.isEmpty())
            assertTrue(!finished.isDone)
            assertTrue(sink.flushed)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_synthException_reachesOnErrorOnce() {
        val sink = FakeSink()
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = AtomicBooleanLatch()
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val errorArrived = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(4),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { index, _, emit ->
                if (index == 1) {
                    // Let chunk 0 finish playing first so the state is deterministic.
                    Thread.sleep(300)
                    throw RuntimeException("boom-1")
                }
                emit(samples(100))
            },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = {
                errors.add(it)
                errorArrived.countDown()
            },
        )
        try {
            pipeline.start()
            assertTrue(errorArrived.await(TIMEOUT_S, TimeUnit.SECONDS))
            pipeline.stop()
            Thread.sleep(200)
            assertEquals(listOf(0), started)
            assertEquals(1, errors.size)
            assertEquals("boom-1", errors[0].message)
            assertTrue(!finished.isDone)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_pauseHoldsOutputAndResumeContinues() {
        val sink = FakeSink()
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(3),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, _, emit -> emit(samples(400)) },
            sink = sink,
            onChunkStarted = {},
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
        )
        try {
            pipeline.start()
            waitFor("first slice written") { sink.writes.isNotEmpty() }
            pipeline.pause()
            Thread.sleep(100) // let an in-flight slice land
            val held = sink.writes.size
            Thread.sleep(300)
            assertEquals(held, sink.writes.size)
            pipeline.resume()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            // 400 samples at 100-sample slices = 4 writes per chunk.
            assertEquals(3 * 4, sink.writes.size)
            assertEquals(3 * 400, sink.totalSamples())
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_slowProducer_reportsUnderrunThenFinishes() {
        val sink = FakeSink()
        val underruns = Collections.synchronizedList(mutableListOf<Int>())
        val underrunArrived = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(3),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, _, emit ->
                Thread.sleep(500)
                emit(samples(50))
            },
            sink = sink,
            onChunkStarted = {},
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
            onUnderrun = { index ->
                underruns.add(index)
                underrunArrived.countDown()
            },
        )
        try {
            pipeline.start()
            assertTrue(underrunArrived.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertTrue(underruns.isNotEmpty())
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_underrun_reportsAwaitedIndexAndRefillsOncePerGap() {
        val sink = FakeSink()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(3),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, _, emit ->
                // 700 ms per chunk vs the 200 ms consumer poll: several empty
                // polls per gap, but only one report each, naming the chunk
                // the consumer is waiting for.
                Thread.sleep(700)
                emit(samples(50))
            },
            sink = sink,
            reserveMs = 50,
            onChunkStarted = { events.add("chunk:$it") },
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
            onUnderrun = { events.add("gap:$it") },
            onRefilled = { events.add("ready") },
        )
        try {
            pipeline.start()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            // Each gap clears before its sentence starts. Initial buffering
            // must never trigger either callback.
            assertEquals(
                listOf("chunk:0", "gap:1", "ready", "chunk:1", "gap:2", "ready", "chunk:2"),
                events,
            )
            assertEquals(150, sink.totalSamples())
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_pieces_playInOrderAsTheyArrive() {
        // Values prove piece order; the synth holds the later pieces until the
        // first one has played, proving playback starts before synth returns.
        val played = Collections.synchronizedList(mutableListOf<Float>())
        val firstPiecePlayed = CountDownLatch(1)
        val sink = object : AudioSink {
            override fun write(samples: FloatArray, isStopped: () -> Boolean) {
                for (s in samples) played.add(s)
                if (played.size >= 100) firstPiecePlayed.countDown()
            }

            override fun flush() {}
            override fun drain() {}
        }
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(1),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, _, emit ->
                emit(FloatArray(100) { 1f })
                assertTrue(firstPiecePlayed.await(TIMEOUT_S, TimeUnit.SECONDS))
                emit(FloatArray(100) { 2f })
                emit(FloatArray(50) { 3f })
            },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
        )
        try {
            pipeline.start()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertEquals(listOf(0), started)
            assertEquals(250, played.size)
            assertEquals(List(100) { 1f } + List(100) { 2f } + List(50) { 3f }, played)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_firstPiece_startsTheChunkBeforeSynthReturns() {
        val sink = FakeSink()
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val startedLatch = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(1),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, _, emit ->
                emit(samples(100))
                // If the chunk only started after synth returned, this would hang.
                assertTrue(startedLatch.await(TIMEOUT_S, TimeUnit.SECONDS))
                emit(samples(100))
            },
            sink = sink,
            onChunkStarted = {
                started.add(it)
                startedLatch.countDown()
            },
            onFinished = { finished.countDown() },
            onError = { throw AssertionError("unexpected error", it) },
        )
        try {
            pipeline.start()
            assertTrue(finished.await(TIMEOUT_S, TimeUnit.SECONDS))
            assertEquals(listOf(0), started)
            assertEquals(200, sink.totalSamples())
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_stopMidChunk_stopsEmittingAndPlaying() {
        val sink = FakeSink()
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val finished = AtomicBooleanLatch()
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val pipeline = ChunkPipeline(
            chunks = chunks(2),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { _, isStopped, emit ->
                emit(samples(100))
                while (!isStopped()) Thread.sleep(10)
                // After stop: this piece must be dropped, never played.
                emit(samples(100))
            },
            sink = sink,
            onChunkStarted = { started.add(it) },
            onFinished = { finished.countDown() },
            onError = { errors.add(it) },
        )
        try {
            pipeline.start()
            waitFor("first piece played") { sink.totalSamples() >= 100 }
            pipeline.stop()
            Thread.sleep(200)
            assertEquals(listOf(0), started)
            assertEquals(100, sink.totalSamples())
            assertTrue(sink.flushed)
            assertTrue(errors.isEmpty())
            assertTrue(!finished.isDone)
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun pipeline_errorAfterPieces_isReportedOnce() {
        val sink = FakeSink()
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val startedLatch = CountDownLatch(1)
        val synthCalls = Collections.synchronizedList(mutableListOf<Int>())
        val finished = AtomicBooleanLatch()
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val errorArrived = CountDownLatch(1)
        val pipeline = ChunkPipeline(
            chunks = chunks(2),
            startIndex = 0,
            sampleRate = SAMPLE_RATE,
            synth = { index, _, emit ->
                synthCalls.add(index)
                emit(samples(100))
                // The piece has started playing, and its audio reached the sink, before
                // the throw lands (onChunkStarted fires just before the write).
                assertTrue(startedLatch.await(TIMEOUT_S, TimeUnit.SECONDS))
                assertTrue(sink.firstWriteDone.await(TIMEOUT_S, TimeUnit.SECONDS))
                throw RuntimeException("boom-piece")
            },
            sink = sink,
            onChunkStarted = {
                started.add(it)
                startedLatch.countDown()
            },
            onFinished = { finished.countDown() },
            onError = {
                errors.add(it)
                errorArrived.countDown()
            },
        )
        try {
            pipeline.start()
            assertTrue(errorArrived.await(TIMEOUT_S, TimeUnit.SECONDS))
            pipeline.stop()
            Thread.sleep(200)
            assertEquals(listOf(0), started)
            assertEquals(1, errors.size)
            assertEquals("boom-piece", errors[0].message)
            assertEquals(listOf(0), synthCalls)
            assertTrue(!finished.isDone)
            assertEquals(100, sink.totalSamples())
        } finally {
            pipeline.stop()
        }
    }

    /** A CountDownLatch(1) that also reports whether it fired. */
    private class AtomicBooleanLatch {
        private val latch = CountDownLatch(1)

        @Volatile
        var isDone = false
            private set

        fun countDown() {
            isDone = true
            latch.countDown()
        }
    }
}
