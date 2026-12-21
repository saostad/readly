package app.readly.tts.pocket

import app.readly.input.sites.JsonRuleStorage
import app.readly.input.sites.RuleUpdateResult
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DornaSpeechTest {
    private class Storage : JsonRuleStorage {
        var data: String? = null
        var status: String? = null
        override fun readPolicyJson() = data
        override fun readStatusJson() = status
        override fun writePolicyJson(json: String) { data = json }
        override fun writeStatusJson(json: String) { status = json }
    }

    @Test fun exactNameUsesRecordedAudioAndKeepsPunctuation() {
        val profile = DornaSpeech.bundled
        val end = PocketAudio.PieceEnd.SENTENCE
        val mid = PocketAudio.PieceEnd.MID
        val source = TextChunk("rAdio dornA xabar", end, true)
        assertEquals(
            listOf(TextChunk("rAdio", mid), TextChunk("dornA", mid), TextChunk("xabar", end, true)),
            profile.pieces(source),
        )
        val name = TextChunk("dornA", end, true)
        assertEquals(listOf(TextChunk("dornA", mid), name), profile.pieces(name.copy(text = "dornA dornA")))
        assertNull(profile.take("dornAye"))
        val samples = checkNotNull(profile.take(name.text))
        assertTrue(samples.size > 2400 && samples.any { it > 0.1f })
        samples.fill(0f)
        assertTrue(checkNotNull(profile.take(name.text)).any { it > 0.1f })
    }

    @Test fun onlyOutlyingAttacksAreTamed() {
        val audio = FloatArray(24000) { i ->
            (sin(2 * PI * (if (i < 6000) 300 else 180) * i / 24000) / 2).toFloat()
        }
        val original = audio.copyOf()
        PocketIntonation.settle(audio, 24000, PocketTuning())
        assertFalse(original.take(2400) == audio.take(2400))
        assertArrayEquals(original.copyOfRange(9000, 15000), audio.copyOfRange(9000, 15000), 0f)
        assertTrue(audio.all { it.isFinite() })
    }

    @Test fun sameVersionWithDifferentDataCannotOverrideTheBundledProfileOnStartup() {
        val cache = Storage()
        val edited = JSONObject(DornaSpeech.bundled.json)
        edited.getJSONObject("words").put("هلو", "helu")
        cache.data = edited.toString()
        val warnings = mutableListOf<String>()
        val store = speechStore(cache, { error("Offline") }, { warnings.add(it) })
        assertEquals(DornaSpeech.bundled, store.policy())
        assertNotNull(store.startupNotice)
        assertTrue(warnings.isNotEmpty())
    }

    @Test fun validatedUpdatesSurviveOfflineRestartsAndBadDownloads() {
        val storage = Storage()
        val newer = JSONObject(DornaSpeech.bundled.json).put("version", "1000.1")
        newer.getJSONObject("words").put("دانه", "dAne")
        var response = newer.toString()
        val warnings = mutableListOf<String>()
        var checks = 0
        fun store() = speechStore(storage, { url ->
            assertEquals(SPEECH_URL, url)
            checks++
            response.toByteArray()
        }, { warnings.add(it) })
        val first = store()
        assertTrue(first.checkForUpdates() is RuleUpdateResult.Checked)
        val rebooted = store()
        assertEquals("dAne", rebooted.policy().words["دانه"])
        assertTrue(rebooted.checkForUpdates() is RuleUpdateResult.Throttled)
        assertEquals(1, checks)
        val saved = storage.data
        val bad = JSONObject(response)
        bad.getJSONObject("pocket24k").put("dornA", "AA==")
        val reissued = JSONObject(response)
        reissued.getJSONObject("words").put("دانه", "dAneye1")
        for (candidate in listOf(reissued.toString(), bad.toString(), DornaSpeech.bundled.json, "{")) {
            response = candidate
            assertTrue(rebooted.checkForUpdates(manual = true) is RuleUpdateResult.Failed)
            assertEquals(saved, storage.data)
            assertEquals("1000.1", rebooted.policy().version)
            assertNotNull(rebooted.status().lastError)
        }
        assertTrue(warnings.isNotEmpty())
    }
}
