package app.readly.tts.pocket

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import app.readly.model.VoiceCatalog
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos

/**
 * The private S3Gen pack consumes Mana's 24 kHz PCM. Its graphs embed the radio
 * reference, initial noise and Perth watermark. Only the solver is repeated.
 * EngineManager serializes inference and disposal on the TTS thread.
 */
internal class ManaDariush(private val dir: File, private val tuning: PocketTuning) : Closeable {
    private val sessions = mutableMapOf<String, OrtSession>()

    private fun session(name: String): OrtSession = sessions.getOrPut(name) {
        OrtSession.SessionOptions().use { options ->
            OrtEnvironment.getEnvironment().createSession(File(dir, name).absolutePath, options)
        }
    }

    private fun tensor(data: FloatArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), FloatBuffer.wrap(data), shape)

    fun render(pcm: FloatArray, stopped: () -> Boolean, emit: ((FloatArray) -> Unit)?): FloatArray =
        convertSpeech(pcm, stopped, emit) { block ->
            val input = if (block.size < FRAME) block.copyOf(FRAME) else block
            val prepared = stage("speech analysis") {
                tensor(input, 1, input.size.toLong()).use {
                    session(VoiceCatalog.PREPARE).run(mapOf("pcm" to it))
                }
            }
            prepared.use {
                val mu = it[0] as OnnxTensor
                val state = (it[1] as OnnxTensor).samples()
                val complete = solveFlow(tuning.dariushSteps, stopped) { t, dt ->
                    stage("voice conversion") {
                        tensor(state, *mu.info.shape).use { x ->
                            tensor(floatArrayOf(t), 1).use { time ->
                                tensor(floatArrayOf(dt), 1).use { delta ->
                                    val inputs = mapOf("x" to x, "mu" to mu, "t" to time, "dt" to delta)
                                    session(VoiceCatalog.STEP).run(inputs).use { result ->
                                        (result[0] as OnnxTensor).floatBuffer.get(state)
                                    }
                                }
                            }
                        }
                    }
                }
                if (!complete) return@convertSpeech FloatArray(0)
                stage("audio rendering") {
                    tensor(state, *mu.info.shape).use { x ->
                        session(VoiceCatalog.VOCODER).run(mapOf("state" to x)).use { result ->
                            val audio = (result[0] as OnnxTensor).samples()
                            check(audio.isNotEmpty() && audio.all { sample -> sample.isFinite() } && audio.any { sample -> sample != 0f })
                            PocketAudio.masterChunkGentle(audio, RATE)
                        }
                    }
                }
            }
        }

    private fun OnnxTensor.samples(): FloatArray = floatBuffer.let { buffer ->
        FloatArray(buffer.remaining()).also { buffer.get(it) }
    }

    private inline fun <T> stage(name: String, action: () -> T): T {
        try {
            return action()
        } catch (e: LinkageError) {
            throw failure(name, "Update Readly and restart it.", e)
        } catch (e: Exception) {
            throw failure(name, "Check the private voice files.", e)
        }
    }

    private fun failure(name: String, remedy: String, error: Throwable): PersianVoiceError {
        Log.e("Readly", "Mana → Dariush $name failed (${error.javaClass.simpleName})")
        return PersianVoiceError("Mana → Dariush $name failed", remedy, error)
    }

    override fun close() = stage("shutdown") {
        val active = sessions.values.toList()
        sessions.clear()
        fun dispose(index: Int) {
            if (index < active.size) active[index].use { dispose(index + 1) }
        }
        dispose(0)
    }
}

private const val RATE = 24_000
private const val FRAME = RATE / 25 // one S3 token
private const val MAX_PCM = 30 * RATE // S3TokenizerV2 single-window input limit

/** Cosine Euler schedule from the radio's non-meanflow checkpoint. */
internal fun solveFlow(steps: Int, stopped: () -> Boolean, advance: (Float, Float) -> Unit): Boolean {
    var t = 0.0
    for (i in 1..steps) {
        if (stopped()) return false
        val next = 1.0 - cos(PI * i / (2 * steps))
        advance(t.toFloat(), (next - t).toFloat())
        t = next
    }
    return !stopped()
}

/** Keep pauses inside a reading. Only oversized inputs need a cut, at the quietest token. */
internal fun convertSpeech(
    pcm: FloatArray,
    stopped: () -> Boolean,
    emit: ((FloatArray) -> Unit)?,
    convert: (FloatArray) -> FloatArray,
): FloatArray {
    val parts = mutableListOf<FloatArray>()
    var offset = 0
    while (offset < pcm.size && !stopped()) {
        val end = if (pcm.size - offset <= MAX_PCM) pcm.size else {
            val frames = MAX_PCM / FRAME
            val cut = (frames / 2 until frames).minBy { index ->
                val start = offset + index * FRAME
                (start until start + FRAME).sumOf { (pcm[it] * pcm[it]).toDouble() }
            }
            offset + cut * FRAME + FRAME / 2
        }
        val input = if (offset == 0 && end == pcm.size) pcm else pcm.copyOfRange(offset, end)
        val audio = convert(input)
        if (stopped() || audio.isEmpty()) break
        emit?.invoke(audio)
        parts.add(audio)
        offset = end
    }
    if (parts.size == 1) return parts.single()
    val result = FloatArray(parts.sumOf { it.size })
    var cursor = 0
    for (part in parts) {
        part.copyInto(result, cursor)
        cursor += part.size
    }
    return result
}
