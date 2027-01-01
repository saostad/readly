package app.readly.tts.pocket

import android.system.Os
import android.util.Log

/** Pokka uses one process-wide pool for all three voices. The caller participates
 * in every job. Leave a CPU available for playback and the system when possible. */
data class PokkaPerformance(
    val maxWorkers: Int = 0,
    val raviBufferMs: Int = 3000,
    val raviPhraseChars: Int = 120,
    val raviExtraSeconds: Int = 20,
) {
    companion object {
        // pokka-core's desired_workers clamps RAYON_NUM_THREADS to 64.
        private const val NATIVE_MAX = 64
    }

    fun validate() {
        require(maxWorkers in 0..NATIVE_MAX) { "Choose 1–$NATIVE_MAX workers or clear the limit for Auto." }
        require(raviBufferMs in 0..10000) { "Choose a Ravi buffer between 0 and 10000 ms." }
        require(raviPhraseChars == 0 || raviPhraseChars in 60..300) {
            "Choose 60–300 characters, or 0 to disable phrase splitting."
        }
        require(raviExtraSeconds in 0..40) { "Choose 0–40 seconds of extra Ravi audio." }
    }

    fun workers(available: Int, equivalentCores: Int = available): Int {
        validate()
        val limit = if (maxWorkers == 0) NATIVE_MAX else maxWorkers
        return minOf(limit, available - 1, equivalentCores).coerceAtLeast(1)
    }

    /**
     * pokka-core reads RAYON_NUM_THREADS once, when it creates its native pool.
     * Only the serialized owner thread initializes engines. Restore the process
     * environment before another engine (particularly Phonon) can initialize.
     */
    internal fun <T> withWorkers(cpu: PokkaCpu, block: () -> T): T {
        val key = "RAYON_NUM_THREADS"
        val previous = Os.getenv(key)
        val count = workers(cpu.available, cpu.equivalentCores)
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
            Log.i("Readly", "Pokka CPU pool workers=$count available=${cpu.available} " +
                "equivalent=${cpu.equivalentCores} auto=${maxWorkers == 0}")
            return block()
        } finally {
            set(previous)
        }
    }
}
