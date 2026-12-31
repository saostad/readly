package app.readly.tts.pocket

import java.io.File
import java.io.IOException

/** Read only the synthesis thread's allowed CPUs. The runtime can count cores
 * Android reserves for a foreground activity, even during background playback. */
internal data class PokkaCpu(val available: Int, val equivalentCores: Int) {
    companion object {
        fun detect(
            runtimeCount: Int,
            read: (String) -> String = { File(it).readText() },
            onLimited: (String, Exception?) -> Unit,
        ): PokkaCpu {
            var available = runtimeCount.coerceAtLeast(1)
            var source = "affinity"
            fun limited(cause: Exception? = null): PokkaCpu {
                onLimited(source, cause)
                return PokkaCpu(available, available)
            }
            try {
                // Cpus_allowed is a hex bitmap, including sparse CPU IDs and
                // optional commas between groups of 32 bits.
                val hex = read("/proc/thread-self/status").lineSequence()
                    .firstOrNull { it.startsWith("Cpus_allowed:") }
                    ?.substringAfter(':')?.trim()?.replace(",", "") ?: return limited()
                val mask = hex.toBigIntegerOrNull(16)?.takeIf { it.signum() > 0 } ?: return limited()
                available = minOf(available, mask.bitCount())
                if (available == 1) return PokkaCpu(1, 1)

                source = "capacity"
                var peak = 0
                var sum = 0L
                for (id in 0 until mask.bitLength()) {
                    if (!mask.testBit(id)) continue
                    val capacity = read("/sys/devices/system/cpu/cpu$id/cpu_capacity")
                        .trim().toIntOrNull()?.takeIf { it > 0 } ?: return limited()
                    peak = maxOf(peak, capacity)
                    sum += capacity
                }
                // Estimate whole cores at the speed of the fastest allowed core.
                return PokkaCpu(available, minOf(available, (sum / peak).toInt()))
            } catch (e: IOException) {
                return limited(e)
            } catch (e: SecurityException) {
                return limited(e)
            }
        }
    }
}
