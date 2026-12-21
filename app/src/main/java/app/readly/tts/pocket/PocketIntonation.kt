package app.readly.tts.pocket

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pocket v2 only sees phonemes. Preserve the source full stop and give the last
 * voiced part of a statement a falling contour, as in Smart Voices. The pitch
 * synchronous overlap-add keeps the original sample count for reader timing.
 */
internal object PocketIntonation {
    fun fullStop(text: String): Boolean {
        val tail = text.trimEnd { it.isWhitespace() || it in "»”’\"')]}" }
        return tail.length > 1 && tail.last() == '.' && tail[tail.lastIndex - 1] !in ".؟?!…،؛,:"
    }

    // Prefer the earliest strong autocorrelation peak so two cycles of a vowel
    // aren't mistaken for a single long period. Zero means unvoiced.
    private fun period(y: FloatArray, at: Int, shortest: Int, hop: Int, confidence: Float, scores: FloatArray): Float {
        var best = confidence
        for (lag in shortest - 1..hop + 1) {
            var xy = 0f
            var energy = 0f
            var i = at
            while (i < at + 4 * hop - lag) {
                val a = y[i]
                val b = y[i + lag]
                xy += a * b
                energy += a * a + b * b
                i += shortest / 12
            }
            scores[lag] = 2f * xy / energy.coerceAtLeast(Math.ulp(1f))
        }
        fun peak(lag: Int) = scores[lag] >= confidence &&
            scores[lag] > scores[lag - 1] && scores[lag] >= scores[lag + 1]
        for (lag in shortest..hop) if (peak(lag)) best = maxOf(best, scores[lag])
        val cutoff = best * sqrt(confidence)
        for (lag in shortest..hop) if (scores[lag] >= cutoff && peak(lag)) return lag.toFloat()
        return 0f
    }

    private fun median(periods: FloatArray, indices: IntRange): Float? {
        val voiced = indices.map { periods[it] }.filter { it > 0f }.sorted()
        return voiced.getOrNull(voiced.size / 2)
    }

    fun settle(y: FloatArray, rate: Int, tuning: PocketTuning, profile: DornaSpeech = DornaSpeech.source()) {
        if (tuning.sentenceFallSemitones == 0f) return
        y.reverse()
        shape(y, rate, tuning, profile, opening = true)
        y.reverse()
        shape(y, rate, tuning, profile, opening = false)
    }

    private fun shape(y: FloatArray, rate: Int, tuning: PocketTuning, profile: DornaSpeech, opening: Boolean) {
        val shortest = rate / tuning.pitchCeilingHz
        val hop = rate / tuning.pitchFloorHz
        val window = 4 * hop
        val span = tuning.sentenceFallMs * rate / 1000
        if (shortest < 12 || y.size < window || span < window) return
        val peak = y.maxOf { abs(it) }
        if (peak == 0f) return
        val floor = peak / 100f
        val end = y.indexOfLast { abs(it) > floor } + 1
        val start = maxOf(0, end - span * 5)
        if (end - start < window) return
        val scores = FloatArray(hop + 2)
        val periods = FloatArray((end - start - window) / hop + 1) { n ->
            val at = start + n * hop
            if ((at until at + window).none { abs(y[it]) > floor }) 0f
            else period(y, at, shortest, hop, tuning.voicingThreshold, scores)
        }
        val last = (periods.lastIndex downTo 3).firstOrNull { n ->
            (n - 3..n).all { periods[it] > 0f }
        } ?: return
        fun center(i: Int) = start + i * hop + window / 2
        if (end - center(last) > span) return
        var first = last
        while (first > 0 && periods[first - 1] != 0f && last - first < span / hop) first--
        val reference = median(periods, 0 until last - 3) ?: return
        val ending = median(periods, last - 3..last) ?: return
        val fall = tuning.sentenceFallSemitones
        val target = if (opening) {
            reference * 2f.pow(-fall * profile.entrance / 12f)
        } else {
            val local = median(periods, maxOf(0, first - span / hop) until first) ?: reference
            val step = 2f.pow(fall * profile.localFall / 12f)
            val baseline = reference * 2f.pow(fall / 12f)
            maxOf(baseline, minOf(local * step, baseline * step))
        }
        if (ending >= target) return

        // Space successive output pulses further apart toward the end of the
        // last voiced run. Each uses the nearest recorded pulse in time.
        val a = center(first)
        val b = center(last)
        fun pitchPeriod(x: Int): Float {
            val n = (x - a) / hop + first
            val t = ((x - a) % hop).toFloat() / hop
            return periods[n] * (1f - t) + periods[minOf(n + 1, last)] * t
        }
        val sum = FloatArray(b - a + 2 * hop)
        val weight = FloatArray(sum.size)
        var src = a
        var dst = a.toFloat()
        var lastMark = a
        while (dst.roundToInt() <= b) {
            val pos = dst.roundToInt()
            while (src + (pitchPeriod(src) * 0.5f).roundToInt() < pos) {
                val next = src + pitchPeriod(src).roundToInt()
                if (next > b) break
                src = next
            }
            lastMark = pos
            val radius = pitchPeriod(src).roundToInt()
            for (i in 0 until 2 * radius) {
                val w = 0.5f - 0.5f * cos(PI * i / radius).toFloat()
                val j = pos - a + hop + i - radius
                sum[j] += y[src + i - radius] * w
                weight[j] += w
            }
            val t = (pos - a).toFloat() / (b - a)
            val strength = t * t * (3f - 2f * t)
            val base = pitchPeriod(pos)
            dst += base + (minOf(target, base * 1.5f) - base).coerceAtLeast(0f) * strength
        }
        val gain = 10f.pow(-fall * profile.release / 20f)
        for (i in sum.indices) {
            val w = weight[i]
            if (w <= 0f) continue
            val blend = if (i in hop..lastMark - a + hop) 1f else w.coerceAtMost(1f)
            val j = a - hop + i
            val t = ((i - hop).toFloat() / (b - a)).coerceIn(0f, 1f)
            val level = 1f + (gain - 1f) * t * t * (3f - 2f * t)
            y[j] += (sum[i] / w * level - y[j]) * blend
        }
    }
}
