package app.readly.tts.pocket

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DornaEngineTest {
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
            DornaEngine(File("unused"), true, PocketTuning(), {}, api, { "" }, "unused")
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
