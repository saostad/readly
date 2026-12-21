package app.readly.tts.pocket

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Text and audio helpers for Pocket TTS Farsi v1, ported from the tested Rust engine for
 * the same model (`.agents/handoff/ref/pocket.rs`). Pure Kotlin: no Android or ORT imports.
 */
object PocketAudio {
    /** Silence kept at each end when trimming a chunk (outer ends always keep this). */
    const val TRIM_KEEP_MS = 120L

    /** Gentle silence kept at outer/sentence ends for Tiny Ava. */
    const val GENTLE_TRIM_KEEP_MS = 100L

    /** Silence kept at the cut side of a clause boundary (`،`, `؛`, …). */
    const val TRIM_KEEP_CLAUSE_MS = 60L

    /** Silence kept at the cut side of a mid-sentence cut (no punctuation). */
    const val TRIM_KEEP_MID_MS = 25L

    /** Pause after a sentence-final piece; mid-sentence cuts get no pause. */
    const val PAUSE_SENTENCE_MS = 150L

    /** Gentle pause after a sentence-final piece for Tiny Ava. */
    const val GENTLE_PAUSE_SENTENCE_MS = 140L

    /** Pause after a clause-final piece. */
    const val PAUSE_CLAUSE_MS = 60L

    /** Samples at or below this magnitude count as silence. */
    const val TRIM_THRESHOLD = 0.01f
    private const val GENTLE_TRIM_MIN_THRESHOLD = 0.002f
    private const val GENTLE_TRIM_PEAK_RATIO = 0.015f

    /** Gentle mastering target RMS for Tiny Ava (70 Hz HPF + clamped gain + limiter). */
    const val GENTLE_TARGET_RMS = 0.145
    private const val GENTLE_GAIN_MIN_DB = -12.0
    private const val GENTLE_GAIN_MAX_DB = 12.0

    /** Mastered chunk target: about −10 LUFS after compression and limiting. */
    const val TARGET_LUFS = -10.0

    /** Pre-compressor level: each chunk is gained here first (gain clamped below). */
    const val PRE_TARGET_LUFS = -20.0

    /** Pre-gain clamp in dB, so near-silent chunks can't explode. */
    const val PRE_GAIN_MIN_DB = -12.0
    const val PRE_GAIN_MAX_DB = 24.0

    /** Compressor: threshold, ratio, RMS detector ballistics (ffmpeg-approved chain). */
    const val COMP_THRESHOLD_DB = -28.0
    const val COMP_RATIO = 6.0
    const val COMP_ATTACK_MS = 5.0
    const val COMP_RELEASE_MS = 80.0

    /** Look-ahead limiter ceiling and ballistics; output never exceeds the ceiling. */
    const val PEAK_CEILING = 0.95f
    const val LIMITER_LOOKAHEAD_MS = 5.0
    const val LIMITER_RELEASE_MS = 50.0

    /** Second-order Butterworth high-pass in front of the chain. */
    const val HIGHPASS_FREQ_HZ = 70.0

    /** A generation longer than this share of its length cap never said EOS. */
    const val RUNAWAY_RATIO = 0.97

    private val HARD_BREAKS = setOf('.'.code, '!'.code, '؟'.code)
    private val SOFT_BREAKS = setOf('،'.code, '؛'.code, ':'.code)

    /**
     * Prepare one chunk the way the reference runtime does before tokenizing: flatten line
     * breaks and, unless the model's flags say otherwise, uppercase the first character
     * and close a trailing word character with a period. (Both Farsi configs disable
     * space padding and semicolon removal; v1 capitalizes and punctuates, v2 — whose
     * input is phonemes — does neither, and Persian has no case to change.)
     */
    fun prepareTextPrompt(
        chunk: String,
        capitalizeFirstLetter: Boolean = true,
        appendTerminalPunctuation: Boolean = true,
    ): String {
        var text = trimWhitespace(chunk).replace('\n', ' ').replace('\r', ' ')
        while ("  " in text) {
            text = text.replace("  ", " ")
        }
        if (text.isEmpty()) {
            return text
        }
        if (capitalizeFirstLetter) {
            val first = text.codePointAt(0)
            text = String(Character.toChars(first)).uppercase(Locale.ROOT) +
                text.substring(Character.charCount(first))
        }
        if (appendTerminalPunctuation &&
            Character.isLetterOrDigit(text.codePointBefore(text.length))
        ) {
            text += "."
        }
        return text
    }

    /**
     * Split normalized text into chunks of at most [maxTokens], breaking at sentence
     * punctuation first, then clause punctuation, then words — a port of `split_text` in
     * the model's `farsi_tts.py` (with the default `keep_punct_boundaries=false`, so
     * neighbours merge back while they fit).
     */
    fun splitText(text: String, countTokens: (String) -> Int, maxTokens: Int): List<String> {
        val clean = splitWhitespace(text).joinToString(" ")
        if (clean.isEmpty()) {
            return emptyList()
        }
        val parts = splitRecurse(clean, countTokens, maxTokens)
        val merged = mutableListOf<String>()
        for (chunk in parts) {
            val last = merged.lastOrNull()
            if (last != null) {
                val trial = "$last $chunk"
                if (countTokens(trial) <= maxTokens) {
                    merged[merged.size - 1] = trial
                    continue
                }
            }
            merged += chunk
        }
        return merged
    }

    private fun splitRecurse(
        piece: String,
        countTokens: (String) -> Int,
        maxTokens: Int,
    ): List<String> {
        if (countTokens(piece) <= maxTokens) {
            return listOf(piece)
        }
        for (breaks in listOf(HARD_BREAKS, SOFT_BREAKS)) {
            val parts = splitAfter(piece, breaks)
            if (parts.isNotEmpty()) {
                return parts.flatMap { splitRecurse(it, countTokens, maxTokens) }
            }
        }
        val out = mutableListOf<String>()
        var current = ""
        for (word in splitWhitespace(piece)) {
            val trial = if (current.isEmpty()) word else "$current $word"
            if (current.isNotEmpty() && countTokens(trial) > maxTokens) {
                out += current
                current = word
            } else {
                current = trial
            }
        }
        if (current.isNotEmpty()) {
            out += current
        }
        return out
    }

    private fun splitAfter(text: String, breaks: Set<Int>): List<String> {
        val chars = text.codePoints().toArray()
        val parts = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < chars.size) {
            if (chars[i] in breaks && i + 1 < chars.size && isWhitespaceCp(chars[i + 1])) {
                val piece = trimWhitespace(String(chars, start, i + 1 - start))
                if (piece.isNotEmpty()) {
                    parts += piece
                }
                i += 1
                while (i < chars.size && isWhitespaceCp(chars[i])) {
                    i += 1
                }
                start = i
            } else {
                i += 1
            }
        }
        if (start < chars.size) {
            val piece = trimWhitespace(String(chars, start, chars.size - start))
            if (piece.isNotEmpty()) {
                parts += piece
            }
        }
        return if (parts.size > 1) parts else emptyList()
    }

    /**
     * How the boundary after a piece sounds: a full stop keeps the old 120 ms
     * keeps and 150 ms pause, a clause mark keeps 60 ms and pauses 60 ms, and
     * a mid-sentence cut keeps 25 ms at each cut side with no pause.
     */
    enum class PieceEnd {
        SENTENCE,
        CLAUSE,
        MID,
    }

    /**
     * Classify a piece's end by its last character: sentence punctuation (`.`,
     * `!`, `؟`, `?`), clause marks (`،`, `؛`, `:`, `,`, `;`), or a mid-sentence
     * cut (anything else, including empty text).
     */
    fun classifyPieceEnd(text: String): PieceEnd = when (text.lastOrNull()) {
        '.', '!', '؟', '?' -> PieceEnd.SENTENCE
        '،', '؛', ':', ',', ';' -> PieceEnd.CLAUSE
        else -> PieceEnd.MID
    }

    private fun trimKeepMsWith(end: PieceEnd, outerKeepMs: Long): Long = when (end) {
        PieceEnd.SENTENCE -> outerKeepMs
        PieceEnd.CLAUSE -> TRIM_KEEP_CLAUSE_MS
        PieceEnd.MID -> TRIM_KEEP_MID_MS
    }

    /** Silence kept where a piece meets a boundary of [end] (outer ends keep [TRIM_KEEP_MS]). */
    fun trimKeepMs(end: PieceEnd): Long = trimKeepMsWith(end, TRIM_KEEP_MS)

    private fun pauseAfterMsWith(end: PieceEnd, sentencePauseMs: Long): Long = when (end) {
        PieceEnd.SENTENCE -> sentencePauseMs
        PieceEnd.CLAUSE -> PAUSE_CLAUSE_MS
        PieceEnd.MID -> 0L
    }

    /** Pause after a piece ending with [end] (mid-sentence cuts get none). */
    fun pauseAfterMs(end: PieceEnd): Long = pauseAfterMsWith(end, PAUSE_SENTENCE_MS)

    private fun trimSilenceWithThreshold(
        samples: FloatArray,
        sampleRate: Int,
        keepStartMs: Long,
        keepEndMs: Long,
        threshold: Float,
    ): FloatArray {
        val keepStart = (keepStartMs / 1000.0 * sampleRate).roundToInt()
        val keepEnd = (keepEndMs / 1000.0 * sampleRate).roundToInt()
        val first = samples.indexOfFirst { abs(it) > threshold }
        val last = samples.indexOfLast { abs(it) > threshold }
        if (first < 0 || last < 0) {
            return samples.copyOfRange(0, minOf(keepStart + keepEnd, samples.size))
        }
        val start = maxOf(0, first - keepStart)
        val end = minOf(last + 1 + keepEnd, samples.size)
        return samples.copyOfRange(start, end)
    }

    /**
     * Trim leading/trailing silence (samples at or below the threshold) while keeping
     * [keepStartMs] of it at the start and [keepEndMs] at the end (both default to
     * [TRIM_KEEP_MS]). An all-silent input stays as-is shortened to the kept ends, so a
     * silent chunk still has its shape.
     */
    fun trimSilence(
        samples: FloatArray,
        sampleRate: Int,
        keepStartMs: Long = TRIM_KEEP_MS,
        keepEndMs: Long = TRIM_KEEP_MS,
    ): FloatArray = trimSilenceWithThreshold(samples, sampleRate, keepStartMs, keepEndMs, TRIM_THRESHOLD)

    /** Relative silence trim for low-RMS source-filter voices (Tiny Ava). */
    fun trimSilenceRelative(
        samples: FloatArray,
        sampleRate: Int,
        keepStartMs: Long = GENTLE_TRIM_KEEP_MS,
        keepEndMs: Long = GENTLE_TRIM_KEEP_MS,
    ): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        val threshold = maxOf(GENTLE_TRIM_MIN_THRESHOLD, peak * GENTLE_TRIM_PEAK_RATIO)
        return trimSilenceWithThreshold(samples, sampleRate, keepStartMs, keepEndMs, threshold)
    }

    /** Resample by linear interpolation so playback lasts `1/speed` as long. */
    fun applySpeed(samples: FloatArray, speed: Float): FloatArray {
        if (!speed.isFinite() || abs(speed - 1f) < Math.ulp(1f) || samples.size < 2) {
            return samples.copyOf()
        }
        val outLen = maxOf(1, (samples.size / speed).roundToInt())
        return FloatArray(outLen) { i ->
            val pos = i * speed
            val index = maxOf(0, floor(pos).toInt())
            val frac = pos - index
            val a = samples[index.coerceAtMost(samples.size - 1)]
            val b = samples[(index + 1).coerceAtMost(samples.size - 1)]
            a + (b - a) * frac
        }
    }

    /**
     * ITU-R BS.1770-4 integrated loudness in LUFS: K-weighting (high-shelf pre-filter +
     * RLB high-pass, coefficients computed for [sampleRate] with the libebur128/pyloudnorm
     * formulas), 400 ms blocks with 75 % overlap, −70 LUFS absolute gate and −10 LU
     * relative gate. Shorter than one 400 ms block: one ungated block over the whole
     * input. All-silent input returns [Double.NEGATIVE_INFINITY].
     */
    fun measureLufs(samples: FloatArray, sampleRate: Int): Double {
        if (samples.isEmpty() || sampleRate <= 0) {
            return Double.NEGATIVE_INFINITY
        }
        val input = DoubleArray(samples.size) { samples[it].toDouble() }
        var weighted = applyBiquad(input, kShelfCoeffs(sampleRate))
        weighted = applyBiquad(weighted, kHighPassCoeffs(sampleRate))
        val blockSize = sampleRate * 400 / 1000
        val hopSize = sampleRate * 100 / 1000
        if (blockSize <= 0 || hopSize <= 0) {
            return Double.NEGATIVE_INFINITY
        }
        if (weighted.size < blockSize) {
            val meanSquare = meanSquare(weighted, 0, weighted.size)
            if (meanSquare <= 0.0) return Double.NEGATIVE_INFINITY
            return -0.691 + 10.0 * log10(meanSquare)
        }
        val blocks = ArrayList<Double>()
        var start = 0
        while (start + blockSize <= weighted.size) {
            blocks += meanSquare(weighted, start, start + blockSize)
            start += hopSize
        }
        if (blocks.isEmpty()) return Double.NEGATIVE_INFINITY
        val absGate = 10.0.pow((-70.0 + 0.691) / 10.0)
        val gated = blocks.filter { it > absGate }
        if (gated.isEmpty()) return Double.NEGATIVE_INFINITY
        val relativeLoudness = -0.691 + 10.0 * log10(gated.average())
        val relGate = 10.0.pow((relativeLoudness - 10.0 + 0.691) / 10.0)
        val kept = gated.filter { it > relGate }
        if (kept.isEmpty()) return Double.NEGATIVE_INFINITY
        return -0.691 + 10.0 * log10(kept.average())
    }

    /**
     * Master one chunk to about [TARGET_LUFS]: 70 Hz high-pass, pre-gain to
     * [PRE_TARGET_LUFS] (clamped), 6:1 compression, make-up gain to [TARGET_LUFS], and a
     * look-ahead peak limiter at [PEAK_CEILING]. The limiter shaves loudness off the
     * peaks it catches, so the output is measured once more after limiting and the
     * deficit is topped up at 4× as headroom — hotter peaks catch the final
     * limit harder, so only part survives (the fixture's 1.8 LU deficit lands
     * at −10.6) — before that final limit; the limiter still runs last, so no
     * output sample exceeds [PEAK_CEILING]. Output length equals input length.
     * All-zero input passes through unchanged.
     */
    fun masterChunk(samples: FloatArray, sampleRate: Int): FloatArray {
        if (samples.isEmpty()) {
            return FloatArray(0)
        }
        var allZero = true
        for (s in samples) {
            if (s != 0f) {
                allZero = false
                break
            }
        }
        if (allZero) {
            return samples.copyOf()
        }
        var out = applyHighPass(samples, sampleRate)
        val preLoudness = measureLufs(out, sampleRate)
        if (preLoudness.isInfinite() && preLoudness < 0.0) {
            return samples.copyOf()
        }
        out = applyGainDb(out, (PRE_TARGET_LUFS - preLoudness).coerceIn(PRE_GAIN_MIN_DB, PRE_GAIN_MAX_DB))
        out = applyCompressor(out, sampleRate)
        val postLoudness = measureLufs(out, sampleRate)
        if (postLoudness.isInfinite() && postLoudness < 0.0) {
            return samples.copyOf()
        }
        out = applyGainDb(out, TARGET_LUFS - postLoudness)
        // Limiting only ever lowers loudness; without this the −10 target measured
        // −11.8 on the fixture (the limiter caught 1.8 LU of peaks). The top-up
        // quadruples the deficit as headroom: hotter peaks catch the final limit
        // harder, so only part of the top-up survives on real speech.
        out = applyLimiter(out, sampleRate)
        val limited = measureLufs(out, sampleRate)
        if (!limited.isInfinite() && limited < TARGET_LUFS - 0.1) {
            out = applyLimiter(applyGainDb(out, (TARGET_LUFS - limited) * 4.0), sampleRate)
        }
        return out
    }

    /**
     * Gentle distortion-free mastering for source-filter voices like Tiny Ava:
     * 70 Hz high-pass, clamped linear gain toward [GENTLE_TARGET_RMS], and
     * look-ahead peak limiting at [PEAK_CEILING] with no 6:1 compressor or
     * −10 LUFS overdrive.
     */
    fun masterChunkGentle(samples: FloatArray, sampleRate: Int): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)
        if (samples.all { it == 0f }) return samples.copyOf()
        val out = applyHighPass(samples, sampleRate)
        var sumSq = 0.0
        for (s in out) {
            val d = s.toDouble()
            sumSq += d * d
        }
        val rms = sqrt(sumSq / out.size)
        if (rms <= 1e-6) return out
        val gainDb = (20.0 * log10(GENTLE_TARGET_RMS / rms)).coerceIn(GENTLE_GAIN_MIN_DB, GENTLE_GAIN_MAX_DB)
        return applyLimiter(applyGainDb(out, gainDb), sampleRate)
    }

    /**
     * Length cap for one chunk's audio, in seconds: the token count at [tokensPerSecond]
     * plus [paddingSeconds], rounded up to whole frames at [frameRate], times [ratio]. A
     * generation longer than this share of its cap never said EOS (see `generate_chunk`
     * in the reference runtime).
     */
    fun runawayLimitSeconds(
        tokenCount: Int,
        tokensPerSecond: Double = 3.0,
        paddingSeconds: Double = 2.0,
        frameRate: Double = 12.5,
        ratio: Double = RUNAWAY_RATIO,
    ): Double = ceil((tokenCount / tokensPerSecond + paddingSeconds) * frameRate) / frameRate * ratio

    /**
     * Raw generated audio for one piece, plus how its end sounds (decided from its
     * text by the caller: [classifyPieceEnd] for v1, sentence position for v2).
     */
    data class RawPiece(val audio: FloatArray, val end: PieceEnd)

    /** Finished audio plus the time spent in [masterChunk] (for the `synthesize:` log). */
    data class FinishedSpeech(val audio: FloatArray, val masterMs: Long)

    /**
     * Finish raw pieces into playable audio: per piece, trim (the first
     * piece's start keeps [TRIM_KEEP_MS]; the last piece's end keeps
     * [TRIM_KEEP_CLAUSE_MS] when it ends [PieceEnd.CLAUSE] and
     * [TRIM_KEEP_MS] otherwise; cut sides keep [trimKeepMs] of their
     * boundary), then speed, then [masterChunk]; between pieces, the
     * boundary's pause ([pauseAfterMs], none mid-sentence). At a
     * mid-sentence boundary the kept silences are overlap-added instead
     * of butt-joined: the previous piece's last `n` samples fade out
     * while the next piece's first `n` fade in with weights
     * `(k+1)/(n+1)` and the two are summed, where `n` is the smallest of
     * the [TRIM_KEEP_MID_MS] length in samples after speed, the previous
     * piece's length and the next piece's length, so the output is `n`
     * samples shorter per mid boundary. A piece's incoming plus outgoing
     * overlap never exceeds its length (the outgoing one shrinks to
     * fit). Each piece is emitted as soon as it is finished; only the
     * last `t` samples of a mid-ended piece are held back (`t` = the
     * smaller of the [TRIM_KEEP_MID_MS] length after speed and the
     * piece's length minus its incoming overlap) until the next piece
     * is finished, when the first `t − n` held samples go out unchanged
     * and the last `n` are overlap-added with the next piece's head.
     * If the sequence ends or [isStopped] turns true while a tail is
     * held, the tail is emitted as it is. Each finished piece and pause
     * also goes to [onChunk] as it is ready, and [onChunk] receives
     * exactly the audio that is returned, in order. The pause after a
     * piece is skipped once [isStopped] is true. [clockMs] times the
     * mastering.
     */
    private data class FinishChain(
        val trimKeepMs: Long,
        val pauseSentenceMs: Long,
        val relativeTrim: Boolean,
        val gentleMaster: Boolean,
    )

    private val STANDARD_CHAIN = FinishChain(
        trimKeepMs = TRIM_KEEP_MS,
        pauseSentenceMs = PAUSE_SENTENCE_MS,
        relativeTrim = false,
        gentleMaster = false,
    )

    private val GENTLE_CHAIN = FinishChain(
        trimKeepMs = GENTLE_TRIM_KEEP_MS,
        pauseSentenceMs = GENTLE_PAUSE_SENTENCE_MS,
        relativeTrim = true,
        gentleMaster = true,
    )

    fun finishSpeech(
        pieces: Sequence<RawPiece>,
        sampleRate: Int,
        speed: Float,
        isStopped: () -> Boolean,
        onChunk: ((FloatArray) -> Unit)? = null,
        tuning: PocketTuning? = null,
        clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    ): FinishedSpeech = finishSpeechWith(pieces, sampleRate, speed, isStopped, onChunk, clockMs, STANDARD_CHAIN, tuning)

    /** Gentle variant of [finishSpeech] for Tiny Ava (relative silence trim + uncompressed mastering). */
    fun finishSpeechGentle(
        pieces: Sequence<RawPiece>,
        sampleRate: Int,
        speed: Float,
        isStopped: () -> Boolean,
        onChunk: ((FloatArray) -> Unit)? = null,
        tuning: PocketTuning? = null,
        clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    ): FinishedSpeech = finishSpeechWith(pieces, sampleRate, speed, isStopped, onChunk, clockMs, GENTLE_CHAIN, tuning)

    private fun finishSpeechWith(
        pieces: Sequence<RawPiece>,
        sampleRate: Int,
        speed: Float,
        isStopped: () -> Boolean,
        onChunk: ((FloatArray) -> Unit)?,
        clockMs: () -> Long,
        chain: FinishChain,
        tuning: PocketTuning?,
    ): FinishedSpeech {
        val pauses = mapOf(
            PieceEnd.SENTENCE to FloatArray((chain.pauseSentenceMs / 1000.0 * sampleRate).toInt()),
            PieceEnd.CLAUSE to FloatArray((PAUSE_CLAUSE_MS / 1000.0 * sampleRate).toInt()),
        )
        val out = ArrayList<FloatArray>()
        var masterMs = 0L
        fun emit(part: FloatArray) {
            onChunk?.invoke(part)
            out += part
        }
        val midKeep = (TRIM_KEEP_MID_MS / 1000.0 * sampleRate).roundToInt()
        val midAfterSpeed = if (speed.isFinite() && speed > 0f) {
            (midKeep.toFloat() / speed).roundToInt()
        } else {
            midKeep
        }
        val iter = pieces.iterator()
        var raw = if (iter.hasNext()) iter.next() else null
        var prevEnd: PieceEnd? = null
        var heldTail: FloatArray? = null
        var pendingPause: FloatArray? = null
        while (raw != null) {
            val current = raw
            val nextRaw = if (iter.hasNext()) iter.next() else null
            if (heldTail != null && isStopped()) {
                emit(heldTail!!)
                heldTail = null
                pendingPause = null
                break
            }
            val keepStart = if (prevEnd == null) chain.trimKeepMs else trimKeepMsWith(prevEnd, chain.trimKeepMs)
            val keepEnd = if (nextRaw == null) {
                if (current.end == PieceEnd.CLAUSE) TRIM_KEEP_CLAUSE_MS else chain.trimKeepMs
            } else {
                trimKeepMsWith(current.end, chain.trimKeepMs)
            }
            var piece = if (chain.relativeTrim) {
                trimSilenceRelative(current.audio, sampleRate, keepStart, keepEnd)
            } else {
                trimSilence(current.audio, sampleRate, keepStart, keepEnd)
            }
            piece = applySpeed(piece, speed)
            val t0 = clockMs()
            piece = if (chain.gentleMaster) {
                masterChunkGentle(piece, sampleRate)
            } else {
                masterChunk(piece, sampleRate)
            }
            if (tuning != null) piece = Studio.process(piece, sampleRate, tuning)
            masterMs += clockMs() - t0
            if (heldTail == null && current.end == PieceEnd.MID && nextRaw != null && isStopped()) {
                emit(piece)
                pendingPause = null
                break
            }
            val held = heldTail
            if (held != null) {
                val n = minOf(held.size, piece.size)
                val tailHold = if (current.end == PieceEnd.MID && nextRaw != null) {
                    minOf(midAfterSpeed, piece.size - n).coerceAtLeast(0)
                } else {
                    0
                }
                val bodyEnd = piece.size - tailHold
                val chunk = FloatArray(held.size - n + bodyEnd)
                held.copyInto(chunk, 0, 0, held.size - n)
                for (k in 0 until n) {
                    val fadeIn = (k + 1).toFloat() / (n + 1).toFloat()
                    chunk[held.size - n + k] = held[held.size - n + k] * (1f - fadeIn) + piece[k] * fadeIn
                }
                if (bodyEnd > n) piece.copyInto(chunk, held.size, n, bodyEnd)
                emit(chunk)
                heldTail = if (tailHold > 0) piece.copyOfRange(bodyEnd, piece.size) else null
            } else {
                val pause = pendingPause
                pendingPause = null
                if (pause != null && !isStopped()) emit(pause.copyOf())
                val tailHold = if (current.end == PieceEnd.MID && nextRaw != null) {
                    minOf(midAfterSpeed, piece.size).coerceAtLeast(0)
                } else {
                    0
                }
                val bodyEnd = piece.size - tailHold
                emit(piece.copyOfRange(0, bodyEnd))
                heldTail = if (tailHold > 0) piece.copyOfRange(bodyEnd, piece.size) else null
            }
            pendingPause = if (nextRaw != null) pauses[current.end] else null
            prevEnd = current.end
            raw = nextRaw
        }
        val tail = heldTail
        if (tail != null) emit(tail)
        var total = 0
        for (part in out) total += part.size
        val audio = FloatArray(total)
        var offset = 0
        for (part in out) {
            part.copyInto(audio, offset)
            offset += part.size
        }
        return FinishedSpeech(audio, masterMs)
    }

    /** Second-order direct-form biquad: y = b0·x + b1·x1 + b2·x2 − a1·y1 − a2·y2. */
    private data class Biquad(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
    )

    /** K-weighting high-shelf pre-filter (libebur128/pyloudnorm formula for [sampleRate]). */
    private fun kShelfCoeffs(sampleRate: Int): Biquad {
        val f0 = 1681.974450955533
        val gain = 3.737636852614458
        val q = 0.7071752369554196
        val k = tan(PI * f0 / sampleRate)
        val vh = 10.0.pow(gain / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val a0 = 1.0 + k / q + k * k
        return Biquad(
            (vh + vb * k / q + k * k) / a0,
            2.0 * (k * k - vh) / a0,
            (vh - vb * k / q + k * k) / a0,
            2.0 * (k * k - 1.0) / a0,
            (1.0 - k / q + k * k) / a0,
        )
    }

    /** K-weighting RLB high-pass (libebur128/pyloudnorm formula for [sampleRate]). */
    private fun kHighPassCoeffs(sampleRate: Int): Biquad =
        highPassCoeffs(38.13547087602444, 0.5003270373238773, sampleRate)

    /** Second-order high-pass with cutoff [f0] Hz and Q [q] at [sampleRate]. */
    private fun highPassCoeffs(f0: Double, q: Double, sampleRate: Int): Biquad {
        val k = tan(PI * f0 / sampleRate)
        val a0 = 1.0 + k / q + k * k
        return Biquad(
            1.0 / a0,
            -2.0 / a0,
            1.0 / a0,
            2.0 * (k * k - 1.0) / a0,
            (1.0 - k / q + k * k) / a0,
        )
    }

    private fun applyBiquad(input: DoubleArray, c: Biquad): DoubleArray {
        val out = DoubleArray(input.size)
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (n in input.indices) {
            val x0 = input[n]
            val y0 = c.b0 * x0 + c.b1 * x1 + c.b2 * x2 - c.a1 * y1 - c.a2 * y2
            out[n] = y0
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
        }
        return out
    }

    private fun applyHighPass(samples: FloatArray, sampleRate: Int): FloatArray {
        // Second-order Butterworth: Q = 1/sqrt(2).
        val c = highPassCoeffs(HIGHPASS_FREQ_HZ, 0.7071067811865475, sampleRate)
        val out = FloatArray(samples.size)
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (n in samples.indices) {
            val x0 = samples[n].toDouble()
            val y0 = c.b0 * x0 + c.b1 * x1 + c.b2 * x2 - c.a1 * y1 - c.a2 * y2
            out[n] = y0.toFloat()
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
        }
        return out
    }

    private fun applyGainDb(samples: FloatArray, gainDb: Double): FloatArray {
        if (gainDb == 0.0) return samples.copyOf()
        val gain = 10.0.pow(gainDb / 20.0).toFloat()
        return FloatArray(samples.size) { samples[it] * gain }
    }

    /**
     * Downward compressor with an RMS detector: the squared signal is smoothed with the
     * attack/release ballistics, then the static 6:1 curve above the threshold is applied.
     * The threshold test runs in the power domain, so below-threshold samples skip the
     * sqrt/pow entirely; above it the gain is one pow, with no log.
     */
    private fun applyCompressor(samples: FloatArray, sampleRate: Int): FloatArray {
        val attack = 1.0 - exp(-1.0 / (COMP_ATTACK_MS / 1000.0 * sampleRate))
        val release = 1.0 - exp(-1.0 / (COMP_RELEASE_MS / 1000.0 * sampleRate))
        val threshPower = 10.0.pow(COMP_THRESHOLD_DB / 10.0)
        val threshLin = 10.0.pow(COMP_THRESHOLD_DB / 20.0)
        // gainDb = k·(thr − detDb), so gain = (thrLin/detector)^k.
        val curve = 1.0 - 1.0 / COMP_RATIO
        val out = FloatArray(samples.size)
        var envelope = 0.0
        for (n in samples.indices) {
            val x = samples[n].toDouble()
            val squared = x * x
            envelope += (if (squared > envelope) attack else release) * (squared - envelope)
            if (envelope < threshPower) {
                out[n] = samples[n]
                continue
            }
            out[n] = (x * (threshLin / sqrt(envelope)).pow(curve)).toFloat()
        }
        return out
    }

    /**
     * Look-ahead peak limiter: each sample's gain sees the peak [LIMITER_LOOKAHEAD_MS]
     * ahead, attacks instantly and releases over [LIMITER_RELEASE_MS]. Offline, so the
     * look-ahead delay is compensated (no extra samples); the final clamp guarantees the
     * ceiling against float error. The look-ahead peak is a sliding-window maximum over
     * [n, n + lookAhead] with a monotonic deque, O(n).
     */
    internal fun applyLimiter(samples: FloatArray, sampleRate: Int): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)
        val lookAhead = maxOf(1, (LIMITER_LOOKAHEAD_MS / 1000.0 * sampleRate).roundToInt())
        val release = 1.0 - exp(-1.0 / (LIMITER_RELEASE_MS / 1000.0 * sampleRate))
        val targets = FloatArray(samples.size)
        // Indices with decreasing |sample|; each sample enters and leaves once.
        val deque = IntArray(samples.size)
        var head = 0
        var tail = 0
        val firstEnd = minOf(samples.size, lookAhead + 1)
        for (i in 0 until firstEnd) {
            while (tail > head && abs(samples[deque[tail - 1]]) <= abs(samples[i])) tail--
            deque[tail++] = i
        }
        for (n in samples.indices) {
            val peak = abs(samples[deque[head]])
            targets[n] = if (peak < 1e-10f) 1f else minOf(1f, PEAK_CEILING / peak)
            if (deque[head] == n) head++
            val incoming = n + lookAhead + 1
            if (incoming < samples.size) {
                while (tail > head && abs(samples[deque[tail - 1]]) <= abs(samples[incoming])) tail--
                deque[tail++] = incoming
            }
        }
        val out = FloatArray(samples.size)
        var smooth = 1.0
        for (n in samples.indices) {
            val target = targets[n].toDouble()
            smooth = if (target < smooth) target else smooth + (target - smooth) * release
            var y = (samples[n] * smooth).toFloat()
            if (y > PEAK_CEILING) y = PEAK_CEILING else if (y < -PEAK_CEILING) y = -PEAK_CEILING
            out[n] = y
        }
        return out
    }

    private fun meanSquare(samples: DoubleArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) {
            sum += samples[i] * samples[i]
        }
        return sum / (to - from)
    }

    /** Rust `char::is_whitespace` (Unicode White_Space) for a code point. */
    private fun isWhitespaceCp(cp: Int): Boolean = when (cp) {
        0x09, 0x0A, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680,
        0x2028, 0x2029, 0x202F, 0x205F, 0x3000,
        -> true
        in 0x2000..0x200A -> true
        else -> false
    }

    private fun splitWhitespace(text: String): List<String> {
        val out = mutableListOf<String>()
        var start = -1
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isWhitespaceCp(cp)) {
                if (start >= 0) {
                    out += text.substring(start, i)
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
            i += Character.charCount(cp)
        }
        if (start >= 0) {
            out += text.substring(start)
        }
        return out
    }

    private fun trimWhitespace(text: String): String {
        var start = 0
        while (start < text.length) {
            val cp = text.codePointAt(start)
            if (!isWhitespaceCp(cp)) break
            start += Character.charCount(cp)
        }
        var end = text.length
        while (end > start) {
            val cp = text.codePointBefore(end)
            if (!isWhitespaceCp(cp)) break
            end -= Character.charCount(cp)
        }
        return text.substring(start, end)
    }
}
