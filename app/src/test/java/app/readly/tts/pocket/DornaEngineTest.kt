package app.readly.tts.pocket

import app.readly.model.VoiceFamily
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DornaEngineTest {
    @Test fun pokkaUsesTheNativeFamilyAndStreamsEveryFrameInOrder() {
        val handle = Pointer.createConstant(1L)
        var closed = false
        val api = object : DornaLibrary {
            override fun dorna_abi() = 1
            override fun dorna_revision() = "revision"
            override fun dorna_open(path: String, family: Int, tuning: String, output: PointerByReference): Int {
                assertEquals(3, family)
                val options = org.json.JSONObject(tuning)
                assertEquals(360, options.getInt("ravi_advice_pause_ms"))
                assertEquals(94, options.getInt("ravi_ezafe_confidence"))
                assertEquals(180, options.getInt("ravi_pitch_hz"))
                assertEquals(3, options.getInt("ravi_attempts"))
                assertEquals(90, options.getInt("ravi_phrase_chars"))
                assertEquals(2177, options.getInt("ravi_mini_seed"))
                assertEquals(0.32, options.getDouble("ravi_mini_temperature"), 0.00001)
                assertEquals(1, options.getInt("ravi_mini_stride"))
                assertEquals("model.safetensors", File(path).name)
                output.value = handle
                return 24000
            }
            override fun dorna_speak(voice: Pointer, text: String, profile: String, speed: Float, prepare: Int, callback: DornaFrame): Int {
                assertEquals(handle, voice)
                assertEquals(0, prepare)
                assertEquals("profile", profile)
                Memory(4L).use { memory ->
                    for (sample in listOf(0.25f, -0.125f)) {
                        memory.setFloat(0L, sample)
                        if (callback.receive(memory, 1) != 0) return 1
                    }
                }
                return 0
            }
            override fun dorna_close(voice: Pointer): Int {
                assertEquals(handle, voice)
                closed = true
                return 0
            }
        }
        DornaEngine(File("model.safetensors"), VoiceFamily.POKKA,
            PocketTuning(performance = PokkaPerformance(raviPhraseChars = 90)), { throw it }, api,
            { "profile" }, "revision").use { engine ->
            val chunks = mutableListOf<Float>()
            val pcm = engine.synthesize("سلام", 1f, { false }) { chunks.add(it.single()) }
            assertEquals(listOf(0.25f, -0.125f), chunks)
            assertEquals(chunks, pcm.toList())
            assertEquals(24000, engine.sampleRate)
            chunks.clear()
            val frames = engine.stream("سلام", 1f, { false }) { chunks.add(it.single()) }
            assertEquals(pcm.size, frames)
            assertEquals(pcm.toList(), chunks)
        }
        assertTrue(closed)
    }

    @Test fun mismatchIdentifiesBothAbiVersionsBeforeAnyModelAccess() {
        val api = object : DornaLibrary {
            override fun dorna_abi() = 2
            override fun dorna_revision(): String = error("ABI must be checked first")
            override fun dorna_open(path: String, family: Int, tuning: String, output: PointerByReference): Int =
                error("must not open a voice")
            override fun dorna_speak(voice: Pointer, text: String, profile: String, speed: Float, prepare: Int, callback: DornaFrame): Int =
                error("must not speak")
            override fun dorna_close(voice: Pointer): Int = error("must not close")
        }
        val error = assertThrows(PersianVoiceError::class.java) {
            DornaEngine(File("unused"), VoiceFamily.POCKET, PocketTuning(), {}, api, { "" }, "unused")
        }
        assertTrue(error.message!!, error.message!!.contains("ABI 2"))
        assertTrue(error.message!!, error.message!!.contains("expected 1"))
    }

    @Test fun configureTheExactInstalledRuntimeBeforeLoadingOrBinding() {
        for (path in listOf("/app/base.apk!/lib/arm64-v8a/libonnxruntime.so", "/app/lib/arm64/libonnxruntime.so")) {
            val calls = mutableListOf<String>()
            val result = loadDornaRuntime(
                path,
                { key, value -> calls += "$key=$value" },
                { calls += "load" },
                { calls += "probe $it" },
                { calls += "bind"; "voice" },
            )
            assertEquals("voice", result)
            assertEquals(listOf("ORT_DYLIB_PATH=$path", "load", "probe $path", "bind"), calls)
        }
    }

    @Test fun missingSymbolNamesTheFunctionAndKeepsPrivatePathsOutOfTheMessage() {
        val cause = UnsatisfiedLinkError("undefined symbol: OrtGetApiBase /private/model")
        val error = assertThrows(PersianVoiceError::class.java) {
            loadDornaRuntime("/runtime", { _, _ -> }, {}, { throw cause }, { error("must not bind") })
        }
        assertEquals("ONNX cannot resolve OrtGetApiBase", error.summary)
        assertEquals("ONNX cannot resolve OrtGetApiBase. Update Readly.", error.message)
        assertSame(cause, error.cause)
    }

    @Test fun missingRuntimeIsDifferentFromMissingVoice() {
        val error = assertThrows(PersianVoiceError::class.java) {
            loadDornaRuntime(null, { _, _ -> error("must not configure") }, {}, {}, { error("must not bind") })
        }
        assertTrue(error.summary.contains("libonnxruntime.so"))
        assertFalse(error.message!!.contains("download", ignoreCase = true))
        val model = dornaFailure(-2, "Tiny Ava", "startup")
        assertEquals("Tiny Ava model file is missing", model.summary)
        assertTrue(model.message!!.contains("Download"))
        assertNotEquals(model.summary, dornaFailure(-4, "Tiny Ava", "startup").summary)
        assertEquals("Pocket Farsi failed during startup (Dorna -9)",
            dornaFailure(-9, "Pocket Farsi", "startup").summary)
    }
}
