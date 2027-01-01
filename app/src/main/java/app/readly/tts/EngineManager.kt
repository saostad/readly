package app.readly.tts

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import app.readly.R
import app.readly.model.VoiceCatalog
import app.readly.model.VoiceFamily
import app.readly.model.VoiceModelStore
import app.readly.playback.ReaderService
import app.readly.tts.pocket.PocketTuning
import app.readly.tts.pocket.PocketTuningPrefs
import app.readly.tts.pocket.PokkaCpu
import app.readly.tts.pocket.RaviPhrasing
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/**
 * App-level speech engine owner: the LRU of loaded engines, the single `readly-tts`
 * owner thread, and the per-pack RTF persistence. Held by
 * [ReadlyApp][app.readly.ReadlyApp] and shared by
 * [ReaderService][app.readly.playback.ReaderService] and the system TTS service;
 * synth calls from both are serialized on `readly-tts`.
 *
 * [preload], [synthesize] and [closeAll] run their engine work on `readly-tts` and
 * block the caller, so they must never be called on the main thread. Calls made on
 * `readly-tts` itself run inline.
 */
class EngineManager(appContext: Context) {

    companion object {
        /** Loaded engines kept: English↔Persian alternation stays cached. */
        const val MAX_ENGINES = 2

        /** Per-pack RTF EMA key (`rtf.<packId>`, float) in the `settings` prefs. */
        fun rtfKey(packId: String): String = "rtf.$packId"

        /** Same prefs file the reader settings live in. */
        private const val PREFS_NAME = "settings"
    }

    private val app = appContext.applicationContext
    private val ttsThread = HandlerThread("readly-tts").also { it.start() }
    private val ttsHandler = Handler(ttsThread.looper)
    private var pokkaPoolConfigured = false
    // The native pool is process-wide. Probe once on readly-tts, never on the UI thread.
    private val pokkaCpu by lazy {
        PokkaCpu.detect(Runtime.getRuntime().availableProcessors()) { source, error ->
            val message = "fallback=true attempted=pokka_cpu_$source " +
                "reason=${error?.javaClass?.simpleName ?: "unavailable"} taken=core_count"
            if (error == null) Log.w("Readly", message) else Log.e("Readly", message, error)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, R.string.pokka_cpu_limited, Toast.LENGTH_LONG).show()
            }
        }
    }

    private data class EngineSlot(val engine: SpeechEngine, val rate: Int)

    /**
     * Loaded engines by pack id, LRU (access order), at most [MAX_ENGINES].
     * Touched on `readly-tts` ONLY; other threads use the snapshots below. A Piper
     * engine holds about 70–120 MB of model weights, so the 2-engine cap matters:
     * alternating documents stay cached without ballooning memory.
     */
    private val engines = LinkedHashMap<String, EngineSlot>(4, 0.75f, true)

    /** Pack ids with a loaded engine. Written on `readly-tts`, read anywhere. */
    @Volatile
    var loadedPackIds: Set<String> = emptySet()
        private set

    /** True once any engine is loaded. Written on `readly-tts`, read anywhere. */
    @Volatile
    var engineLoaded = false
        private set

    /** Sample rate by loaded pack id; written on `readly-tts`, read anywhere. */
    @Volatile
    private var rateByPack: Map<String, Int> = emptyMap()

    /**
     * Loaded engines by pack id. Written on `readly-tts`, read anywhere; lets
     * [prefetch]/[cancelPrefetch] reach the engine without queueing behind a
     * running synthesis on `readly-tts` (which would erase the head start).
     */
    @Volatile
    private var engineSnapshot: Map<String, SpeechEngine> = emptyMap()

    /** True when [packId]'s engine is currently loaded (snapshot read, never blocks). */
    fun isLoaded(packId: String): Boolean = packId in loadedPackIds

    /** Loaded engine's sample rate, or null when [packId] isn't loaded (never blocks). */
    fun sampleRateIfLoaded(packId: String): Int? = rateByPack[packId]

    /**
     * Loads [packId]'s engine unless loaded and returns its sample rate. Blocks the
     * caller; the load runs on `readly-tts`. Throws on load failure.
     */
    fun preload(packId: String): Int =
        runOnTtsThreadAndWait({ withEngine(packId) { it.sampleRate } })!!

    /**
     * Synthesizes [text] with [packId]'s voice (loading it first when needed) and
     * records the measured RTF in the per-pack EMA unless [recordRtf] is false (the
     * warm-up throwaway). Blocks the caller; the engine call runs on `readly-tts`.
     * [lang] is the 2-letter document language. [onChunk] streams partial audio from
     * sherpa's callback (on `readly-tts`); generation stops early once [isStopped]
     * returns true.
     */
    fun synthesize(
        packId: String,
        text: String,
        speakerId: Int,
        speed: Float,
        lang: String,
        isStopped: () -> Boolean,
        onChunk: ((FloatArray) -> Unit)? = null,
        recordRtf: Boolean = true,
    ): FloatArray {
        val begin = SystemClock.elapsedRealtime()
        // engineFor (not a cached engine): another pack's load may have evicted
        // this one; reloading is then silent.
        val audio = runOnTtsThreadAndWait({
            withEngine<FloatArray>(packId, generated = { it.isNotEmpty() }) {
                it.synthesize(text, speakerId, speed, isStopped, lang, onChunk)
            }
        }) ?: return FloatArray(0)
        if (recordRtf && !isStopped()) recordTiming(packId, begin, audio.size)
        return audio
    }

    /** Runs on the same owner queue as previews and system speech. */
    fun stream(
        packId: String, text: String, speakerId: Int, speed: Float, lang: String,
        isStopped: () -> Boolean, emit: (FloatArray) -> Unit,
    ): Int {
        val begin = SystemClock.elapsedRealtime()
        val frames = runOnTtsThreadAndWait({
            val tuning = ReaderService.pocketTuning(app)
            withEngine<Int>(packId, tuning, generated = { it > 0 }) { engine ->
                val phrases = if (packId == "pokka-ravi" && lang == "fa") {
                    RaviPhrasing.split(text, tuning.performance.raviPhraseChars)
                } else listOf(text)
                var count = 0
                for (phrase in phrases) {
                    if (isStopped()) break
                    count += engine.stream(phrase, speakerId, speed, isStopped, lang, emit)
                }
                count
            }
        }) ?: return 0
        if (!isStopped()) recordTiming(packId, begin, frames)
        return frames
    }

    private fun recordTiming(packId: String, begin: Long, frames: Int) {
        val rate = rateByPack[packId] ?: return
        if (frames <= 0 || rate <= 0) return
        val elapsed = SystemClock.elapsedRealtime() - begin
        val audioMs = frames * 1000.0 / rate
        updateRtf(packId, elapsed / audioMs)
        Log.i("Readly", "Speech pack=$packId synthMs=$elapsed audioMs=${audioMs.toLong()}")
    }

    /**
     * Starts pronouncing [text] ahead for [packId]'s voice (Pocket v2 only;
     * no-op when the engine isn't loaded or isn't v2). Non-blocking and
     * thread-safe: it reads the engine snapshot, so the producer thread can
     * start the next chunk's G2P while the current chunk synthesizes. Never
     * throws.
     */
    fun prefetch(packId: String, text: String) {
        engineSnapshot[packId]?.prefetch(text)
    }

    /** Cancels prefetched work on every loaded engine. Non-blocking. */
    fun cancelPrefetch() {
        for (engine in engineSnapshot.values) engine.cancelPrefetch()
    }

    /** Closes every loaded engine on `readly-tts`. Blocks the caller. */
    fun closeAll() {
        try {
            runOnTtsThreadAndWait({
                for ((id, slot) in engines) {
                    try {
                        slot.engine.close()
                    } catch (e: Exception) {
                        Log.w("Readly", "Closing the $id voice failed", e)
                    }
                }
                engines.clear()
                publishSnapshot()
            })
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w("Readly", "Engine shutdown was interrupted", e)
        }
    }

    /** Pool initialization can happen during loading or lazily on the first
     * utterance. A cancelled preload or empty utterance must not disarm the limit. */
    private fun <T> withEngine(
        packId: String, tuning: PocketTuning = ReaderService.pocketTuning(app),
        generated: (T) -> Boolean = { false }, block: (SpeechEngine) -> T,
    ): T {
        if (pokkaPoolConfigured || VoiceCatalog.byId(packId)?.family != VoiceFamily.POKKA) {
            return block(engineFor(packId, tuning))
        }
        return tuning.performance.withWorkers(pokkaCpu) {
            block(engineFor(packId, tuning)).also { if (generated(it)) pokkaPoolConfigured = true }
        }
    }

    /**
     * Loads or returns the engine for [packId], evicting the LRU engine past the cap.
     * Must run on `readly-tts`.
     */
    private fun engineFor(packId: String, tuning: PocketTuning): SpeechEngine {
        // Read the Pocket tuning fresh: when it differs from the one a
        // loaded Pocket engine was built with, that engine is rebuilt, so a
        // settings change applies to the next reading with no restart.
        // Tiny Ava also shares the three sound settings.
        engines[packId]?.let { slot ->
            val family = VoiceCatalog.byId(packId)?.family
            if (!PocketTuningPrefs.rebuildNeeded(family, slot.engine.pocketTuning, tuning, packId)) {
                return slot.engine
            }
            engines.remove(packId)
            try {
                slot.engine.close()
            } catch (e: Exception) {
                Log.w("Readly", "Closing the $packId voice for new Pocket tuning failed", e)
            }
            publishSnapshot()
        }
        val pack = VoiceCatalog.byId(packId) ?: throw IllegalStateException("Unknown voice pack $packId")
        val store = VoiceModelStore(pack, File(app.noBackupFilesDir, "voices"), VoiceModelStore::httpUrlOpener)
        // Only Pocket v2 uses the shared Dorna pronunciation cache.
        val engine = SpeechEngine(store, { error ->
            Log.w("Readly", "fallback=true attempted=persian_prefetch reason=${error.javaClass.simpleName} taken=inline_synthesis")
            Handler(Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, "Persian prefetch failed. Preparing the next sentence during playback.", android.widget.Toast.LENGTH_LONG).show()
            }
        }, tuning)
        engines[packId] = EngineSlot(engine, engine.sampleRate)
        while (engines.size > MAX_ENGINES) {
            val eldest = engines.entries.iterator().next()
            engines.remove(eldest.key)
            try {
                eldest.value.engine.close()
            } catch (e: Exception) {
                Log.w("Readly", "Closing the idle ${eldest.key} voice failed", e)
            }
            Log.i("Readly", "Closed the idle ${eldest.key} voice (keeping at most $MAX_ENGINES loaded)")
        }
        publishSnapshot()
        return engine
    }

    /** Refreshes the cross-thread snapshots. Must run on `readly-tts`. */
    private fun publishSnapshot() {
        loadedPackIds = engines.keys.toSet()
        rateByPack = engines.mapValues { it.value.rate }
        engineSnapshot = engines.mapValues { it.value.engine }
        engineLoaded = engines.isNotEmpty()
    }

    /** Updates the per-pack RTF EMA (α = 0.3) after each synthesized chunk. */
    private fun updateRtf(packId: String, rtf: Double) {
        if (rtf <= 0 || !rtf.isFinite()) return
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val old = prefs.getFloat(rtfKey(packId), -1f)
        val ema = if (old < 0) rtf.toFloat() else (old * 0.7f + rtf.toFloat() * 0.3f)
        prefs.edit().putFloat(rtfKey(packId), ema).apply()
    }

    /** Posts [block] to `readly-tts` and waits. Rethrows the cause unwrapped. */
    private fun <T> runOnTtsThreadAndWait(block: () -> T): T? {
        if (Looper.myLooper() == ttsThread.looper) return block()
        val task = FutureTask(Callable(block))
        if (!ttsHandler.post(task)) {
            throw IllegalStateException("TTS thread is gone")
        }
        try {
            return task.get()
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            throw (e as? ExecutionException)?.cause ?: e
        }
    }
}
