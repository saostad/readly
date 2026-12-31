package app.readly.tts.pocket

import android.system.Os
import android.util.Log

/** Pokka uses one process-wide pool for all three voices. The caller participates
 * in every job. Leave a CPU available for playback and the system when possible. */
data class PokkaPerformance(
    val maxWorkers: Int = 5,
    val raviBufferMs: Int = 3000,
) {
    fun validate() {
        require(maxWorkers in 1..8) { "Choose 1–8 Pokka workers." }
        require(raviBufferMs in 0..10000) { "Choose a Ravi buffer between 0 and 10000 ms." }
    }

    fun workers(available: Int): Int {
        validate()
        return minOf(maxWorkers, (available - 1).coerceAtLeast(1))
    }

    /**
     * pokka-core reads RAYON_NUM_THREADS once, when it creates its native pool.
     * Only the serialized owner thread initializes engines. Restore the process
     * environment before another engine (particularly Phonon) can initialize.
     */
    internal fun <T> withWorkers(block: () -> T): T {
        val key = "RAYON_NUM_THREADS"
        val previous = Os.getenv(key)
        val available = Runtime.getRuntime().availableProcessors()
        val count = workers(available)
        fun set(value: String?) {
            try {
                if (value == null) Os.unsetenv(key) else Os.setenv(key, value, true)
            } catch (error: android.system.ErrnoException) {
                Log.e("Readly", "Could not configure Pokka CPU workers", error)
                throw PersianVoiceError("Could not configure Pokka playback", "Restart Readly and try again.", error)
            }
        }
        set(count.toString())
        try {
            Log.i("Readly", "Pokka CPU pool workers=$count available=$available")
            return block()
        } finally {
            set(previous)
        }
    }
}
