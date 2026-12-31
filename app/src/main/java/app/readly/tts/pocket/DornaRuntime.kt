package app.readly.tts.pocket

import android.system.Os
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import dalvik.system.BaseDexClassLoader
import java.io.IOException

/** The toast has two lines. Keep the cause first and the remedy in the expanded error. */
internal class PersianVoiceError(
    val summary: String,
    action: String,
    cause: Throwable? = null,
    val unstableTake: Boolean = false,
    val sentenceFailure: Boolean = unstableTake,
) : IOException("$summary. $action", cause)

private const val UPDATE = "Update Readly."

/** Use the installed library, including the APK entry when Android doesn't extract native code.
 * Loading it in Java alone doesn't tell the Rust ONNX loader which library to open.
 */
internal fun <T> loadDornaRuntime(
    path: String?,
    setEnvironment: (String, String) -> Unit,
    loadRuntime: () -> Unit,
    checkApi: (String) -> Unit,
    bind: () -> T,
): T {
    if (path.isNullOrBlank()) throw PersianVoiceError("Readly is missing libonnxruntime.so", UPDATE)
    try {
        setEnvironment("ORT_DYLIB_PATH", path)
    } catch (e: Exception) {
        throw PersianVoiceError("Android could not set the ONNX library path", "Restart Readly.", e)
    }
    try {
        loadRuntime()
    } catch (e: LinkageError) {
        throw PersianVoiceError("Android could not load libonnxruntime.so", UPDATE, e)
    }
    try {
        checkApi(path)
    } catch (e: UnsatisfiedLinkError) {
        throw PersianVoiceError("ONNX cannot resolve OrtGetApiBase", UPDATE, e)
    }
    try {
        return bind()
    } catch (e: LinkageError) {
        throw PersianVoiceError("Android could not load libdorna.so", UPDATE, e)
    }
}

internal fun androidDornaLibrary(): DornaLibrary {
    val loader = DornaEngine::class.java.classLoader as? BaseDexClassLoader
    return loadDornaRuntime(
        path = loader?.findLibrary("onnxruntime"),
        setEnvironment = { key, value -> Os.setenv(key, value, true) },
        loadRuntime = { System.loadLibrary("onnxruntime") },
        checkApi = { NativeLibrary.getInstance(it).getFunction("OrtGetApiBase") },
        bind = { Native.load("dorna", DornaLibrary::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")) },
    )
}

internal fun dornaFailure(code: Int, voice: String, operation: String): PersianVoiceError = when (code) {
    -1 -> PersianVoiceError("$voice rejected the speech settings", "Check Pocket settings.")
    -2 -> PersianVoiceError("$voice model file is missing", "Download the voice in Readly.")
    -3 -> PersianVoiceError("$voice could not start ONNX Runtime", UPDATE)
    -4 -> PersianVoiceError("$voice could not open its model", "Check the voice download.")
    -5 -> PersianVoiceError("Persian pronunciation failed", "Check the sentence and its spacing.", sentenceFailure = operation == "synthesis")
    -6 -> PersianVoiceError("$voice could not process the voice data", UPDATE)
    -10 -> PersianVoiceError("$voice could not keep a stable reading", "Check Ravi settings or shorten the sentence.", unstableTake = operation == "synthesis")
    -7 -> PersianVoiceError("$voice returned no audio", "Check the text.", sentenceFailure = operation == "synthesis")
    -8 -> PersianVoiceError("Persian speech data is incompatible", "Check for updates in Pocket settings.")
    else -> PersianVoiceError("$voice failed during $operation (Dorna $code)", "Restart Readly.")
}
