package app.readly.tts.pocket

import app.readly.input.sites.SiteVersions
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.json.JSONObject

/** Versioned data shared with Smart Voices, never code or article content. */
internal class DornaSpeech private constructor(val json: String) {
    private val data = JSONObject(json)
    val version = data.getString("version")
    val words = data.getJSONObject("words").let { map ->
        map.keys().asSequence().associateWith { word ->
            require(word.isNotEmpty() && word.all { it in NormalizeFa.PERSIAN_LETTERS || it == '\u200C' })
            map.getString(word).also { require(phones.matches(it) && (!it.endsWith('1') || it.endsWith("e1"))) }
        }
    }
    private val takes = data.getJSONObject("pocket24k").let { map ->
        map.keys().asSequence().associateWith { key ->
            require(key in words.values && !key.endsWith('1'))
            val bytes = Base64.getDecoder().decode(map.getString(key))
            require(bytes.size in 2..MAX_WORD_BYTES && bytes.size % 2 == 0)
            val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(bytes.size / 2) { pcm.short / 32768f }.also { require(it.any { v -> v != 0f }) }
        }
    }
    private fun factor(key: String): Float =
        data.getJSONObject("cadence").getDouble(key).toFloat().also { require(it in 0f..1f) }
    val localFall = factor("localFall")
    val release = factor("release")
    val entrance = factor("entrance")

    init {
        require(data.getInt("schema") == 1 && SiteVersions.isValidVersion(version))
        require(words.isNotEmpty())
    }

    fun take(phones: String): FloatArray? = takes[phones]?.copyOf()

    /** Split at whole phone groups. Only the last group inherits the original punctuation. */
    fun pieces(chunk: TextChunk): List<TextChunk> {
        val result = mutableListOf<TextChunk>()
        var start = 0
        var next = 0
        for (word in chunk.text.split(' ')) {
            val at = next
            next += word.length + 1
            if (word !in takes) continue
            val before = chunk.text.substring(start, at).trim()
            if (before.isNotEmpty()) result += TextChunk(before, PocketAudio.PieceEnd.MID)
            result += TextChunk(word, PocketAudio.PieceEnd.MID)
            start = at + word.length
        }
        if (start == 0) return listOf(chunk)
        val rest = chunk.text.substring(start).trim()
        if (rest.isNotEmpty()) result += chunk.copy(text = rest)
        else result[result.lastIndex] = chunk.copy(text = result.last().text)
        return result
    }

    override fun equals(other: Any?) = other is DornaSpeech && other.json == json
    override fun hashCode() = json.hashCode()

    companion object {
        // PCM16 mono at 24 kHz, at most one second per word in format v1.
        private const val MAX_WORD_BYTES = 24_000 * 2
        private val phones = Regex("[aAeoiubptjsCxdrz;Sftqkglmnvhy?Z]+1?")
        val bundled by lazy {
            val stream = DornaSpeech::class.java.getResourceAsStream("/app/readly/persian/speech.json")
                ?: throw IOException("Missing Persian speech data. Reinstall Readly.")
            parse(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        }
        // Installed once by ReadlyApp. Host tests and the offline engine use the same bundle.
        @Volatile var source: () -> DornaSpeech = { bundled }
        fun parse(json: String): DornaSpeech = DornaSpeech(json)
    }
}
