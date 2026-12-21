package app.readly.tts.pocket

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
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
    private val pocket: Boolean,
    tuning: PocketTuning,
    private val onPrefetchError: (Throwable) -> Unit,
    private val api: DornaLibrary = native,
    private val profile: () -> String = { DornaSpeech.source().json },
    expected: String = revision,
) : Closeable {
    private val lifetime = ReentrantReadWriteLock()
    private var voice: Pointer? = null
    private val sequence = AtomicLong()
    private val ahead = if (pocket) Executors.newSingleThreadExecutor() else null
    val sampleRate: Int

    init {
        tuning.validate()
        if (api.dorna_abi() != 1 || api.dorna_revision() != expected) {
            throw IOException("Persian voice components do not match. Update Readly.")
        }
        val out = PointerByReference()
        sampleRate = api.dorna_open(model.absolutePath, if (pocket) 1 else 2, tuning.coreJson(), out)
        if (sampleRate <= 0 || out.value == null) throw failure(sampleRate)
        voice = out.value
    }

    private fun failure(code: Int) = IOException(when (code) {
        -1 -> "Invalid Persian voice settings. Check Pocket settings."
        -2, -4 -> "The Persian voice could not be loaded. Check its download."
        -3 -> "ONNX runtime unavailable. Update Readly."
        -5, -6 -> "Persian pronunciation failed. Check the sentence and its spacing."
        -7 -> "The Persian voice returned no audio. Check the text."
        -8 -> "Incompatible Persian speech data. Check for updates in Pocket settings."
        else -> "The Persian voice stopped unexpectedly. Reopen Readly."
    })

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
        if (status != 0 && status != 1) throw failure(status)
    }

    fun synthesize(text: String, speed: Float, stopped: () -> Boolean, onChunk: ((FloatArray) -> Unit)?): FloatArray =
        lifetime.read {
            val handle = voice ?: throw IOException("Reopen the Persian voice.")
            val parts = ArrayList<FloatArray>()
            run(handle, text, speed, false, stopped) {
                parts.add(it)
                onChunk?.invoke(it)
            }
            if (parts.size == 1) return@read parts.single()
            val result = FloatArray(parts.sumOf { it.size })
            var index = 0
            for (part in parts) {
                part.copyInto(result, index)
                index += part.size
            }
            result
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
            if (status != 0) throw failure(status)
        }
    }

    companion object {
        val revision: String by lazy {
            DornaEngine::class.java.getResourceAsStream("/app/readly/persian/core.txt")
                ?.bufferedReader()?.use { it.readText().trim() }
                ?: throw IOException("Missing Persian speech revision. Update Readly.")
        }

        private val native by lazy {
            System.loadLibrary("onnxruntime")
            Native.load("dorna", DornaLibrary::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
        }
    }
}
