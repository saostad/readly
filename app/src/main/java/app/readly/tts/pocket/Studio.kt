package app.readly.tts.pocket

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Same per-piece speech mix as Smart Voices and Dorna. All buffers belong to one synthesis. */
internal object Studio {
    // Reference level before broadcast gain in Dorna, in dBFS.
    private const val REFERENCE_DB = -17.0
    private val eps = Math.ulp(1.0)

    fun process(input: FloatArray, rate: Int, mix: PocketTuning): FloatArray {
        if (mix.noiseDb == 0f && mix.presenceDb == 0f) return input
        val total = input.sumOf { it.toDouble() * it }
        if (total == 0.0) return input
        val floor = total / input.size * 10.0.pow((mix.noiseFloorDb - REFERENCE_DB) / 10)
        val hop = (rate * .016).roundToInt().coerceAtLeast(1)
        val fft = FrameFft(2 * hop)
        val bins = fft.size / 2 + 1
        val count = (input.size + hop - 1) / hop + 1
        val window = DoubleArray(2 * hop) { sin(PI * it / (2 * hop)) }
        val spectrum = Array(count) { DoubleArray(2 * fft.size) }
        val mask = Array(count) { DoubleArray(bins) }
        val background = DoubleArray(bins)
        val quiet = DoubleArray(count)
        val hz = DoubleArray(bins) { it.toDouble() * rate / fft.size }
        var weights = 0.0
        var weightedEnergy = 0.0
        for (i in spectrum.indices) {
            val frame = spectrum[i]
            var energy = 0.0
            for (j in window.indices) {
                val at = (i - 1) * hop + j
                if (at in input.indices) {
                    val s = input[at] * window[j]
                    frame[2 * j] = s
                    energy += s * s
                }
            }
            if (energy == 0.0) continue
            energy /= hop
            fft.transform(frame, false)
            val weight = (1 + energy / floor).pow(-2)
            weights += weight
            weightedEnergy += weight * energy
            var low = 0.0
            var sum = 0.0
            for (k in 0 until bins) {
                val re = frame[2 * k]
                val im = frame[2 * k + 1]
                val power = re * re + im * im
                mask[i][k] = power
                background[k] += weight * power
                if (hz[k] < 2200) low += power
                sum += power
            }
            // Protect soft fricatives whose energy is mostly in the upper bands.
            quiet[i] = low / (sum + eps) * floor / (floor + energy)
        }
        val denominator = max(weights, weightedEnergy / floor)
        val eq = DoubleArray(bins) { k ->
            val octave = log2(max(hz[k], 1.0))
            fun band(center: Double, width: Double) = exp(-((octave - log2(center)) / width).pow(2))
            mix.presenceDb * (band(3200.0, .8) - .6 * band(300.0, 1.1))
        }
        for (i in mask.indices) {
            for (k in 0 until bins) {
                val noise = background[k] / denominator
                val ratio = noise / (noise + mask[i][k] + eps)
                mask[i][k] = ratio + (1 - ratio) * quiet[i]
            }
        }
        val temporal = DoubleArray(bins)
        val output = FloatArray(input.size)
        for (i in spectrum.indices) {
            val frame = spectrum[i]
            val prev = mask[max(0, i - 1)]
            val next = mask[minOf(count - 1, i + 1)]
            for (k in 0 until bins) {
                temporal[k] = (prev[k] + 2 * mask[i][k] + next[k]) / 4
            }
            for (k in 0 until bins) {
                val amount = (temporal[max(0, k - 1)] + 2 * temporal[k] + temporal[minOf(bins - 1, k + 1)]) / 4
                val gain = 10.0.pow((eq[k] - mix.noiseDb * amount) / 20)
                frame[2 * k] *= gain
                frame[2 * k + 1] *= gain
                if (k > 0 && k < bins - 1) {
                    val mirror = 2 * (fft.size - k)
                    frame[mirror] = frame[2 * k]
                    frame[mirror + 1] = -frame[2 * k + 1]
                }
            }
            fft.transform(frame, true)
            // Two overlapping squared sine windows sum to unity, even at the edges.
            for (j in window.indices) {
                val pos = (i - 1) * hop + j
                if (pos in output.indices) {
                    output[pos] += (frame[2 * j] * window[j] / fft.size).toFloat()
                }
            }
        }
        val gain = sqrt(total / output.sumOf { it.toDouble() * it }).toFloat()
        for (i in output.indices) output[i] *= gain
        return PocketAudio.applyLimiter(output, rate)
    }
}

/**
 * A 32 ms frame at 24 kHz contains 768 samples. Split into three interleaved
 * 256-point transforms, then combine with the three roots of unity. Work space
 * and twiddles are reused for both directions over the entire utterance.
 */
internal class FrameFft(samples: Int) {
    private val part = Integer.highestOneBit((samples - 1) / 3).coerceAtLeast(1) * 2
    val size = 3 * part
    private val work = DoubleArray(2 * size)
    private val order = IntArray(part) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(part)) }
    private val cosine = DoubleArray(size) { cos(2 * PI * it / size) }
    private val sine = DoubleArray(size) { sin(2 * PI * it / size) }

    fun transform(frame: DoubleArray, inverse: Boolean) {
        val sign = if (inverse) 1.0 else -1.0
        for (r in 0..2) {
            val base = r * part
            for (i in order.indices) {
                val src = 2 * (3 * order[i] + r)
                work[2 * (base + i)] = frame[src]
                work[2 * (base + i) + 1] = frame[src + 1]
            }
            var half = 1
            while (half < part) {
                val stride = size / (2 * half)
                for (start in base until base + part step 2 * half) {
                    for (k in 0 until half) {
                        val a = 2 * (start + k)
                        val b = a + 2 * half
                        val c = cosine[k * stride]
                        val s = sign * sine[k * stride]
                        val x = work[b] * c - work[b + 1] * s
                        val y = work[b] * s + work[b + 1] * c
                        work[b] = work[a] - x
                        work[b + 1] = work[a + 1] - y
                        work[a] += x
                        work[a + 1] += y
                    }
                }
                half *= 2
            }
        }
        for (k in 0 until size) {
            val base = 2 * (k % part)
            var re = work[base]
            var im = work[base + 1]
            for (r in 1..2) {
                val p = base + 2 * r * part
                val c = cosine[r * k % size]
                val s = sign * sine[r * k % size]
                re += work[p] * c - work[p + 1] * s
                im += work[p] * s + work[p + 1] * c
            }
            frame[2 * k] = re
            frame[2 * k + 1] = im
        }
    }
}
