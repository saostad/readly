package app.readly.playback

import app.readly.text.Chunk
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Audio output for [ChunkPipeline]. Implemented by the `AudioTrack` wrapper in the service
 * and by fakes in tests.
 */
interface AudioSink {
    /** Writes PCM samples, returning early (not throwing) once [isStopped] is true. */
    fun write(samples: FloatArray, isStopped: () -> Boolean)

    /** Android can write part of an array without allocating a copy of every slice. */
    fun writeSlice(samples: FloatArray, from: Int, until: Int, isStopped: () -> Boolean) {
        write(if (from == 0 && until == samples.size) samples else samples.copyOfRange(from, until), isStopped)
    }

    /** A quiet producer queue is not a gap while the audio device still has frames. */
    fun hasPendingAudio(): Boolean = false

    /** Discards buffered audio (called by [ChunkPipeline.stop]). Must not throw. */
    fun flush()

    /** Blocks until buffered audio has finished playing (called after the last chunk). */
    fun drain()
}

/**
 * Synthesizes [chunks] ahead of playback and streams them to [sink].
 *
 * Pure Kotlin and JVM-testable. A producer thread synthesizes into an unbounded queue
 * while the unplayed audio already synthesized stays under a duration budget; a consumer
 * thread writes each chunk to the sink in ~100 ms slices so pause and stop react quickly.
 * [startIndex] lets playback resume mid-document (previous/next sentence).
 *
 * Each chunk's audio arrives in one or more pieces: [synth] emits partial audio through
 * its `emit` callback as it finishes (Pocket streams per piece; sherpa engines emit
 * once at the end), and playback of a chunk starts with its first piece.
 *
 * [reserveMs] targets a lead at startup and recovery and bounds the extra wait
 * after audio first arrives. Ordinary sentence boundaries never wait for a reserve.
 *
 * Threading contract:
 * - [pause]/[resume] block and unblock the consumer only; the producer keeps filling
 *   until the budget is full, then waits.
 * - [stop] sets the generation flag that [isStopped] reads, interrupts both threads,
 *   flushes the sink and joins both threads. It never joins the calling thread, so it is
 *   safe to call from inside a callback. After [stop] returns, no further callback runs.
 * - An exception in [synth] or [sink] reports [onError] once and stops the pipeline.
 * - [onUnderrun] fires with the awaited chunk index when the consumer waited for the
 *   producer mid-playback (the engine can't keep up), at most once per chunk gap; the
 *   initial buffering before the first chunk doesn't count.
 */
class ChunkPipeline(
    private val chunks: List<Chunk>,
    private val startIndex: Int,
    private val sampleRate: Int,
    private val synth: (index: Int, isStopped: () -> Boolean, emit: (FloatArray) -> Unit) -> Unit,
    private val sink: AudioSink,
    private val onChunkStarted: (Int) -> Unit,
    private val onFinished: () -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onUnderrun: (Int) -> Unit = {},
    private val reserveMs: Int = 0,
    private val onRefilled: () -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
    private val maxExtraSeconds: Int = 0,
) {
    /** One partial piece of a chunk's audio, played in arrival order. */
    private data class Piece(val index: Int, val samples: FloatArray)

    /** End of a chunk's audio (emitted even when no piece arrived). */
    private data class ChunkDone(val index: Int)

    private object Finish

    /** ~100 ms of audio per sink write. */
    private val sliceSamples = (sampleRate / 10).coerceAtLeast(1)

    private val queue = LinkedBlockingQueue<Any>()

    /**
     * Duration budget for synthesized-but-not-yet-played audio (queued chunks plus the
     * rest of the chunk being written), counted in samples. The producer synthesizes
     * while [budgetedSamples] is under the duration limit and fewer than 12 chunks
     * are ahead. The consumer gives budget back slice by slice as it writes.
     * At 24 kHz mono each 20 s costs 1.92 MB, plus at most one overshooting chunk.
     */
    private val budgetLock = Object()
    private var budgetedSamples = 0L
    private var budgetedChunks = 0
    private var lastAudioIndex = -1
    private val baseSamples = BUDGET_SECONDS * sampleRate.toLong()
    private var budgetSamples = baseSamples
    private val reserveSamples = (reserveMs.toLong() * sampleRate / 1000).coerceIn(0, budgetSamples)
    private var producerDone = false
    // Published to the consumer by the first queue.put, after any initial pause.
    private var firstSynthesisStart = 0L

    private val stopped = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val pauseLock = Object()

    @Volatile
    private var paused = false

    @Volatile
    private var producer: Thread? = null

    @Volatile
    private var consumer: Thread? = null

    /** Generation flag: true once this pipeline was stopped. Passed to [synth]/[sink]. */
    val isStopped: () -> Boolean = { stopped.get() }

    fun start() {
        val producerThread = Thread(::runProducer, "readly-producer")
        val consumerThread = Thread(::runConsumer, "readly-consumer")
        producer = producerThread
        consumer = consumerThread
        producerThread.start()
        consumerThread.start()
    }

    /** Blocks the consumer (pauses output); the producer keeps filling the queue. */
    fun pause() {
        synchronized(pauseLock) { paused = true }
    }

    /** Unblocks the consumer after [pause]. */
    fun resume() {
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
    }

    /**
     * Stops the pipeline and joins both worker threads. Never joins the calling thread,
     * so calling it from inside a callback cannot deadlock. Never throws.
     */
    fun stop() {
        requestStop()
        val self = Thread.currentThread()
        try {
            producer?.let { if (it !== self) it.join() }
            consumer?.let { if (it !== self) it.join() }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun requestStop() {
        stopped.set(true)
        synchronized(pauseLock) { pauseLock.notifyAll() }
        synchronized(budgetLock) { budgetLock.notifyAll() }
        producer?.interrupt()
        consumer?.interrupt()
        try {
            sink.flush()
        } catch (_: Exception) {
            // Terminal state: stop() must still join the threads.
        }
    }

    /** Reports [onError] once, unless the pipeline was already stopped. */
    private fun fail(e: Throwable) {
        if (stopped.get()) return
        if (!errorReported.compareAndSet(false, true)) return
        requestStop()
        try {
            onError(e)
        } catch (_: Exception) {
            // A throwing callback must not take the worker thread down silently... it
            // already did its damage; there is nowhere else to report it.
        }
    }

    private fun runProducer() {
        try {
            // Rebuilding a paused PDF after a mode switch must not start synthesis.
            if (!waitIfPaused()) return
            var index = startIndex.coerceIn(0, chunks.size)
            while (index < chunks.size && !stopped.get()) {
                synchronized(budgetLock) {
                    while (!stopped.get() &&
                        (budgetedSamples >= budgetSamples || budgetedChunks >= MAX_AHEAD_CHUNKS)
                    ) {
                        try {
                            budgetLock.wait()
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                    if (stopped.get()) return
                }
                val measureOpening = index == startIndex && reserveSamples > 0 && index + 2 < chunks.size
                val start = if (maxExtraSeconds > 0 || measureOpening) nanoTime() else 0L
                if (measureOpening) firstSynthesisStart = start
                try {
                    synth(index, isStopped) { piece -> emitPiece(index, piece) }
                } catch (e: Throwable) {
                    if (e is InterruptedException && stopped.get()) {
                        Thread.currentThread().interrupt()
                        return
                    }
                    fail(e)
                    return
                }
                if (stopped.get()) return
                synchronized(budgetLock) {
                    if (stopped.get()) return
                    // A reviewed take can take longer than the original queue.
                    // Allow the producer to bank one slow synthesis during this
                    // reading. Never count waits for queue space or raise the
                    // startup/refill target, and keep the chunk cap in force.
                    if (maxExtraSeconds > 0) {
                        val elapsed = (nanoTime() - start).coerceIn(0L, TimeUnit.SECONDS.toNanos(maxExtraSeconds.toLong()))
                        val extra = TimeUnit.NANOSECONDS.toMillis(elapsed) * sampleRate / 1000
                        budgetSamples = maxOf(budgetSamples, baseSamples + extra)
                    }
                    budgetedChunks += 1
                    if (budgetedChunks == MAX_AHEAD_CHUNKS) budgetLock.notifyAll()
                }
                try {
                    queue.put(ChunkDone(index))
                } catch (_: InterruptedException) {
                    return
                }
                index++
            }
            if (!stopped.get()) {
                try {
                    synchronized(budgetLock) {
                        producerDone = true
                        budgetLock.notifyAll()
                    }
                    queue.put(Finish)
                } catch (_: InterruptedException) {
                    // Stopped while finishing; the consumer is leaving anyway.
                }
            }
        } catch (e: Throwable) {
            // Unexpected death must still stop the pipeline and report once.
            fail(e)
        }
    }

    /**
     * Queues one partial piece of chunk [index], accounting its samples against the
     * duration budget. Pieces arriving after [stop] are dropped: a stopped synth can still
     * emit from another thread (Pocket's `onChunk` runs on `readly-tts`).
     */
    private fun emitPiece(index: Int, samples: FloatArray) {
        if (stopped.get()) return
        synchronized(budgetLock) {
            if (stopped.get()) return
            budgetedSamples += samples.size
            if (samples.isNotEmpty()) lastAudioIndex = index
            if (reserveSamples > 0 && budgetedSamples >= reserveSamples) budgetLock.notifyAll()
        }
        try {
            queue.put(Piece(index, samples))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * The second sentence is short. At the beginning, estimate how long the
     * next two sentences will take at this phone's measured synthesis rate.
     * Give credit for every queued frame, including multiple blocks from
     * one approved take. Keep the full safety margin when resuming mid-text.
     */
    private fun openingWaitNanos(elapsed: Long, maxWait: Long): Long {
        val limit = elapsed.coerceIn(0L, maxWait)
        if (startIndex != 0) return limit
        val firstChars = chunks.first().text.length
        if (firstChars == 0) return limit
        val upcomingChars = chunks[1].text.length.toLong() + chunks[2].text.length
        val predicted = elapsed.toDouble() * upcomingChars / firstChars
        val queued = TimeUnit.SECONDS.toNanos(budgetedSamples) / sampleRate
        return (predicted.toLong() - queued).coerceIn(0L, limit)
    }

    /**
     * Build a lead at startup and after real starvation. The first reviewed take
     * often fills the reserve at once. Never wait past the time limit, end of
     * input, or either producer cap, even for very short or silent chunks.
     */
    private fun awaitReserve(initial: Boolean) {
        if (reserveSamples == 0L) return
        val now = nanoTime()
        val maxWait = TimeUnit.MILLISECONDS.toNanos(reserveMs.toLong())
        val lookAhead = initial && startIndex + 2 < chunks.size
        synchronized(budgetLock) {
            while (!stopped.get() && !producerDone && budgetedSamples < budgetSamples &&
                budgetedChunks < MAX_AHEAD_CHUNKS
            ) {
                // The normal reserve still applies to a short first sentence
                // and to recovery. Extra protection ends with the next audio.
                val wait = when {
                    budgetedSamples < reserveSamples -> maxWait
                    lookAhead && lastAudioIndex == startIndex &&
                        budgetedSamples * chunks[startIndex + 1].text.length <
                        reserveSamples * chunks[startIndex].text.length ->
                        openingWaitNanos(now - firstSynthesisStart, maxWait)
                    else -> break
                }
                if (wait == 0L) break
                val remaining = wait - (nanoTime() - now)
                if (remaining <= 0) break
                TimeUnit.NANOSECONDS.timedWait(budgetLock, remaining)
            }
        }
    }

    private fun runConsumer() {
        try {
            var audioStarted = false
            var nextIndex = startIndex.coerceIn(0, chunks.size)
            var startedIndex: Int? = null
            var underrunFired = false
            while (true) {
                if (stopped.get()) return
                val item = try {
                    queue.poll(UNDERRUN_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                }
                if (item == null) {
                    // Queue empty while active: the producer can't keep up. The initial
                    // fill before the first piece is expected buffering, not an underrun.
                    // Mid-chunk, the awaited chunk is the one still streaming pieces.
                    if (audioStarted && !underrunFired && !paused && !stopped.get() && !sink.hasPendingAudio()) {
                        underrunFired = true
                        onUnderrun(startedIndex ?: nextIndex)
                    }
                    continue
                }
                if (item === Finish) break
                if (item is Piece && (!audioStarted || underrunFired)) awaitReserve(!audioStarted)
                if (!waitIfPaused()) return
                when (item) {
                    is Piece -> {
                        if (underrunFired) onRefilled()
                        audioStarted = true
                        underrunFired = false
                        if (startedIndex != item.index) {
                            startedIndex = item.index
                            try {
                                onChunkStarted(item.index)
                            } catch (e: Throwable) {
                                fail(e)
                                return
                            }
                        }
                        if (!writeSlices(item.samples)) return
                    }
                    is ChunkDone -> {
                        if (startedIndex != item.index) {
                            // No piece arrived (empty audio): the chunk still starts.
                            startedIndex = item.index
                            try {
                                onChunkStarted(item.index)
                            } catch (e: Throwable) {
                                fail(e)
                                return
                            }
                        }
                        startedIndex = null
                        nextIndex = item.index + 1
                        synchronized(budgetLock) {
                            budgetedChunks = (budgetedChunks - 1).coerceAtLeast(0)
                            budgetLock.notifyAll()
                        }
                    }
                    else -> throw IllegalStateException("unexpected queue item $item")
                }
            }
            if (stopped.get()) return
            // A pause landing on the last slice must hold the finish too: draining a
            // paused (frozen) track would spin until resume.
            if (!waitIfPaused()) return
            try {
                sink.drain()
            } catch (e: Throwable) {
                fail(e)
                return
            }
            if (stopped.get()) return
            try {
                onFinished()
            } catch (_: Throwable) {
                // Terminal callback; nothing left to report to.
            }
        } catch (e: Throwable) {
            // Unexpected death must still stop the pipeline and report once.
            fail(e)
        }
    }

    /**
     * Writes one piece in ~100 ms slices, giving duration budget back slice by slice.
     * The chunk count goes back when the chunk's [ChunkDone] arrives. Returns false
     * when stopped.
     */
    private fun writeSlices(samples: FloatArray): Boolean {
        var offset = 0
        while (offset < samples.size) {
            if (stopped.get()) return false
            if (!waitIfPaused()) return false
            val end = (offset + sliceSamples).coerceAtMost(samples.size)
            try {
                sink.writeSlice(samples, offset, end, isStopped)
            } catch (e: Throwable) {
                fail(e)
                return false
            }
            synchronized(budgetLock) {
                budgetedSamples = (budgetedSamples - (end - offset)).coerceAtLeast(0)
                budgetLock.notifyAll()
            }
            offset = end
        }
        return !stopped.get()
    }

    /** Parks while paused. Returns false when stopped. */
    private fun waitIfPaused(): Boolean {
        synchronized(pauseLock) {
            while (paused && !stopped.get()) {
                try {
                    pauseLock.wait()
                } catch (_: InterruptedException) {
                    return false
                }
            }
            return !stopped.get()
        }
    }

    companion object {
        private const val UNDERRUN_POLL_MS = 200L
        private const val BUDGET_SECONDS = 20L
        private const val MAX_AHEAD_CHUNKS = 12
    }
}
