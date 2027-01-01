package app.readly.tts.pocket

import app.readly.model.VoiceFamily
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import org.json.JSONObject

/** Synchronous, borrowed PCM. Returning nonzero also stops the next ONNX step. */
internal fun interface DornaFrame : Callback {
    fun receive(samples: Pointer?, count: Int): Int
}

internal interface DornaLibrary : Library {
    fun dorna_abi(): Int
    fun dorna_revision(): String
    fun dorna_open(path: String, family: Int, tuning: String, output: PointerByReference): Int
    fun dorna_speak(voice: Pointer, text: String, profile: String, speed: Float, prepare: Int, callback: DornaFrame): Int
    fun dorna_close(voice: Pointer): Int
}

private fun PocketTuning.coreJson(): String = JSONObject()
    .put("ravi_ezafe_confidence", ravi.ezafeConfidence)
    .put("ravi_advice_pause_ms", ravi.advicePauseMs)
    .put("ravi_pitch_hz", ravi.pitchHz)
    .put("ravi_pitch_ms", ravi.pitchMs)
    .put("ravi_periodicity", ravi.periodicity)
    .put("ravi_voiced", ravi.voiced)
    .put("ravi_attempts", ravi.attempts)
    .put("ravi_phrase_chars", performance.raviPhraseChars)
    .put("ravi_ms_per_char", ravi.msPerChar)
    .put("ravi_mini_seed", mini.seed)
    .put("ravi_mini_stride", mini.stride)
    .put("ravi_mini_temperature", mini.temperature.toDouble())
    .put("max_tokens", maxTokens).put("min_tokens", minTokens)
    .put("g2p_window_chars", g2pWindowChars).put("temperature", temperature.toDouble())
    .put("eos_threshold", eosThreshold.toDouble()).put("frames_after_eos", framesAfterEos)
    .put("decode_steps", decodeSteps).put("sentence_fall_semitones", sentenceFallSemitones.toDouble())
    .put("sentence_fall_ms", sentenceFallMs).put("pitch_floor_hz", pitchFloorHz)
    .put("pitch_ceiling_hz", pitchCeilingHz).put("voicing_threshold", voicingThreshold.toDouble())
    .put("presence_db", presenceDb.toDouble()).put("noise_db", noiseDb.toDouble())
    .put("noise_floor_db", noiseFloorDb.toDouble()).toString()

internal class DornaEngine(
    model: File,
    family: VoiceFamily,
    tuning: PocketTuning,
    private val onPrefetchError: (Throwable) -> Unit,
    private val api: DornaLibrary = native,
    private val profile: () -> String = { DornaSpeech.source().json },
    expected: String = revision,
    packId: String? = null,
) : Closeable {
    private val lifetime = ReentrantReadWriteLock()
    private var voice: Pointer? = null
    private val sequence = AtomicLong()
    private val ahead = if (family == VoiceFamily.POCKET) Executors.newSingleThreadExecutor() else null
    val sampleRate: Int

    // Stable IDs from dorna_open. Never use the Kotlin enum ordinal.
    private val nativeVoice = when (family) {
        VoiceFamily.POCKET -> 1 to "Pocket Farsi"
        VoiceFamily.TINY_AVA -> 2 to "Tiny Ava"
        VoiceFamily.POKKA -> 3 to when {
            packId == "pokka-ravi-mini" -> "Pokka · Ravi Mini"
            model.name == "ravi.pokka" -> "Pokka · Ravi"
            else -> "Pokka · Mana"
        }
        else -> error("Unsupported Persian voice family")
    }
    private val voiceName = nativeVoice.second

    init {
        try {
            tuning.validate()
        } catch (e: IllegalArgumentException) {
            // validate() reports only the setting key and the accepted range.
            throw PersianVoiceError(e.message ?: "Invalid Pocket setting", "Check Pocket settings.", e)
        }
        val abi = api.dorna_abi()
        if (abi != 1) throw PersianVoiceError("Persian engine ABI $abi, expected 1", "Update Readly.")
        if (api.dorna_revision() != expected) {
            throw PersianVoiceError("Persian engine and speech data versions differ", "Update Readly.")
        }
        val out = PointerByReference()
        sampleRate = api.dorna_open(model.absolutePath, nativeVoice.first, tuning.coreJson(), out)
        if (sampleRate <= 0) throw dornaFailure(sampleRate, voiceName, "startup")
        voice = out.value ?: throw PersianVoiceError("$voiceName opened without a voice handle", "Restart Readly.")
    }

    private fun run(
        handle: Pointer, text: String, speed: Float, prepare: Boolean,
        stopped: () -> Boolean, consume: (FloatArray) -> Unit,
    ) {
        if (stopped()) return
        // An exception must not unwind through a JNA callback or be treated as success.
        var callbackFailure: Throwable? = null
        val callback = DornaFrame { pcm, count ->
            try {
                if (stopped()) 1 else {
                    if (pcm != null && count > 0) consume(pcm.getFloatArray(0, count))
                    0
                }
            } catch (e: Throwable) {
                callbackFailure = e
                1
            }
        }
        val status = api.dorna_speak(handle, text.replace("\u0000", ""), profile(), speed, if (prepare) 1 else 0, callback)
        callbackFailure?.let { throw it }
        if (status != 0 && status != 1) throw dornaFailure(status, voiceName, if (prepare) "preparation" else "synthesis")
    }

    /** The playback queue owns each emitted array. Count frames without holding on
     * to them or allocating a second copy of the full sentence after playback starts. */
    fun stream(text: String, speed: Float, stopped: () -> Boolean, emit: (FloatArray) -> Unit): Int =
        lifetime.read {
            val handle = voice ?: throw IOException("Reopen the Persian voice.")
            var frames = 0
            run(handle, text, speed, false, stopped) {
                frames += it.size
                emit(it)
            }
            frames
        }

    fun synthesize(text: String, speed: Float, stopped: () -> Boolean, onChunk: ((FloatArray) -> Unit)?): FloatArray {
        val parts = ArrayList<FloatArray>()
        val frames = stream(text, speed, stopped) {
            parts.add(it)
            onChunk?.invoke(it)
        }
        if (parts.size == 1) return parts.single()
        val result = FloatArray(frames)
        var index = 0
        for (part in parts) {
            part.copyInto(result, index)
            index += part.size
        }
        return result
    }

    fun prefetch(text: String) {
        lifetime.read {
            if (voice == null || ahead == null) return
            val id = sequence.incrementAndGet()
            ahead.execute {
                try {
                    lifetime.read {
                        val handle = voice ?: return@execute
                        run(handle, text, 1f, true, { sequence.get() != id }) {}
                    }
                } catch (e: Exception) {
                    onPrefetchError(e)
                } catch (e: LinkageError) {
                    onPrefetchError(e)
                }
            }
        }
    }

    fun cancelPrefetch() { sequence.incrementAndGet() }

    override fun close() {
        cancelPrefetch()
        lifetime.write {
            ahead?.shutdownNow()
            val handle = voice ?: return
            voice = null
            val status = api.dorna_close(handle)
            if (status != 0) throw dornaFailure(status, voiceName, "shutdown")
        }
    }

    companion object {
        val revision: String by lazy {
            DornaEngine::class.java.getResourceAsStream("/app/readly/persian/core.txt")
                ?.bufferedReader()?.use { it.readText().trim() }
                ?: throw PersianVoiceError("Persian speech revision is missing", "Update Readly.")
        }

        private val native by lazy { androidDornaLibrary() }
    }
}
