package app.readly.tts.pocket

import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The Kotlin G2P must produce exactly the torch beam-search strings
 * (`g2p_raw` in `src/test/resources/pocket/v2-golden.jsonl`) on every golden
 * sentence. Runs on the host JVM against the real ONNX files in
 * `src/main/assets/ge2pe/` via the host ORT build — no skips: a missing
 * model or an unloadable runtime fails with its path and error.
 */
class G2pTest {
    private val encoderFile: File by lazy { assetFile("encoder.onnx") }
    private val decoderFile: File by lazy { assetFile("decoder.onnx") }

    private fun assetFile(name: String): File {
        val file = File(System.getProperty("user.dir"), "src/main/assets/ge2pe/$name")
        if (!file.isFile) {
            fail("G2P asset is missing: tried ${file.absolutePath} (copy tools/pocket-export/out/ge2pe/)")
        }
        return file
    }

    private val goldenCleans: List<Pair<String, String>> by lazy {
        val stream = javaClass.getResourceAsStream("/pocket/v2-golden.jsonl")
            ?: throw IllegalStateException("test resource /pocket/v2-golden.jsonl is missing")
        val out = mutableListOf<Pair<String, String>>()
        stream.bufferedReader(Charsets.UTF_8).lineSequence()
            .filter { it.isNotBlank() }
            .forEach { line ->
                val sentences = JSONObject(line).getJSONArray("sentences")
                for (i in 0 until sentences.length()) {
                    val s = sentences.getJSONObject(i)
                    out += s.getString("clean") to s.getString("g2p_raw")
                }
            }
        out
    }

    @Test
    fun byteIdsFollowByt5() {
        // UTF-8 byte b -> id b + 3; 'a' is 0x61.
        assertEquals(listOf(100L), G2p.encodeBytes("a").toList())
        assertEquals(listOf(68L), G2p.encodeBytes("A").toList())
        assertEquals("a", G2p.decodeBytes(listOf(100L)))
        // Multi-byte round trip (U+0633 U+0644 U+0627 U+0645).
        val fa = "سلام"
        val ids = G2p.encodeBytes(fa).toList()
        assertEquals(listOf(219L, 182L, 220L, 135L, 219L, 170L, 220L, 136L), ids)
        assertEquals(fa, G2p.decodeBytes(ids))
        // Specials (pad/eos/unk, sentinels) are skipped on decode.
        assertEquals("a", G2p.decodeBytes(listOf(0L, 1L, 2L, 100L, 259L, 383L)))
        // A truncated multibyte tail is ignored, not an error.
        assertEquals("", G2p.decodeBytes(listOf(219L)))
    }

    @Test
    fun phonemiseMatchesGoldenOnEverySentence() {
        G2p.fromFiles(encoderFile, decoderFile).use { g2p ->
            assertEquals("", g2p.phonemise(""))
            val mismatches = mutableListOf<String>()
            var totalMs = 0L
            for ((clean, want) in goldenCleans) {
                val start = System.nanoTime()
                val got = try {
                    g2p.phonemise(clean)
                } catch (e: IOException) {
                    mismatches += "$clean\n  error: ${e.message}"
                    continue
                }
                totalMs += (System.nanoTime() - start) / 1_000_000
                if (got != want) mismatches += "$clean\n  want: $want\n  got:  $got"
            }
            val count = goldenCleans.size
            println("G2P host timing: $count sentences, ${totalMs} ms total, ${totalMs / count} ms/sentence")
            assertEquals(
                "G2P differs from torch on ${mismatches.size}/$count:\n" + mismatches.joinToString("\n"),
                0,
                mismatches.size,
            )
        }
    }

    @Test
    fun missingModelFailsClearly() {
        try {
            G2p.fromFiles(File("does-not-exist-encoder.onnx"), decoderFile)
            fail("missing encoder must throw")
        } catch (e: IOException) {
            assertTrue(
                "message must name the failure, was: ${e.message}",
                e.message?.startsWith("Couldn't load the Persian pronunciation model: ") == true,
            )
        }
    }

    /** Output of Smart Voices persian_phones (f4d325a), before the voice renders audio. */
    @Test
    fun dornaReadingsMatchSmartVoicesThroughThePocketPlanner() {
        val cases = checkNotNull(javaClass.getResourceAsStream("/pocket/dorna.tsv"))
            .bufferedReader().use { it.readLines() }
        assertTrue(cases.isNotEmpty())
        val differences = mutableListOf<String>()
        G2p.fromFiles(encoderFile, decoderFile).use { g2p ->
            for (line in cases) {
                val (text, expected) = line.split('\t')
                val plan = PocketTextV2.planV2Chunks(
                    PocketTextV2.normalizeForModel(text), PocketTuning(), g2p::phonemise,
                    { it.split(' ').size }, { app.readly.text.LatinFa.phonemeOverrides()[it] },
                )
                val got = plan.chunks.joinToString(" ") { it.text }
                if (got != PocketTextV2.stripEzafe(expected)) differences += "$text → $got"
            }
        }
        assertEquals(differences.joinToString("\n"), 0, differences.size)
    }

    @Test
    fun writtenVowelsAndContextOverrideTheWrongBaseButPreserveEzafe() {
        assertEquals("gole1", DornaG2p.vowels("گُلِ", "gel"))
        assertEquals("sadd", DornaG2p.vowels("سَدّ", "sod"))
        assertEquals("dars", DornaG2p.vowels("دَرْس", "doros"))
        assertEquals("گُل، گِل", PocketTextV2.normalizeForModel("گُل،گِل"))
        val reading = DornaG2p.pronounce("گل قرمز توی باغ", { "gele1 qermez tuye baq" }, { null })
        assertEquals("gole1", reading.phones.first())
    }

    @Test
    fun aMergedWordDoesNotMoveTheNameToItsNeighbour() {
        val raw = mapOf("سلام دنیا، ابی خواند" to "s/lamdony/a @abi xand",
            "سلام دنیا،" to "s/lam donya", "ابی خواند" to "@abi xand")
        val reading = DornaG2p.pronounce("سلام دنیا، ابی خواند", raw::getValue, { null })
        assertEquals(listOf("salAm", "donyA", "?ebi", "xAnd"), reading.phones)
        assertEquals(listOf(1, 1, 1, 1), reading.counts)
    }

    @Test
    fun aJoinedNumberKeepsTheCompleteReadingWithoutRetryingInIsolation() {
        val text = "بیست و شش آذر با مصر برای همکاری"
        val calls = mutableListOf<String>()
        val reading = DornaG2p.pronounce(text, {
            calls.add(it)
            if (it == text) "bisto \$e\$e1 @az/r ba mesr b/raye h/mkari" else "ba moserr"
        }, { null })
        assertEquals(listOf(text), calls)
        assertEquals(listOf("bist", "?o", "SeSe1", "?Azar", "bA", "mesr", "barAye", "hamkAri"), reading.phones)
        assertEquals(List(8) { 1 }, reading.counts)
    }

    @Test
    fun newsContextDoesNotForceTheSameReadingEverywhere() {
        val examples = listOf(
            Triple("پایان جنگ فرسایشی", 1, "jange1"),
            Triple("جنگ شادی برای کودکان", 0, "jong"),
            Triple("بر نظر خود مصر است", 3, "moserr"),
            Triple("کار را از سر خواهد گرفت", 3, "sar"),
            Triple("دیدار با مصر برای صلح", 2, "mesr"),
            Triple("خبر آیزنکوت رسید", 1, "?Ayzenkut"),
            Triple("در گرو تصمیم", 1, "gerove1"),
            Triple("برنده بازی را برد", 3, "x"),
        )
        for ((text, i, expected) in examples) {
            val reading = DornaG2p.pronounce(text, { s -> s.split(' ').joinToString(" ") { "x" } }, { null })
            assertEquals(text, expected, reading.phones[i])
        }
    }

    @Test
    fun aFullNameMayCrossAnArtificialCutButNotAComma() {
        fun read(first: String) = DornaG2p.prepare(listOf(first, "کوپر")).flatMap {
            DornaG2p.pronounce(it, { s -> if (s.startsWith("برد")) "borde1" else "koper" }, { null }).phones
        }
        assertEquals(listOf("brad", "kuper"), read("برد"))
        assertEquals(listOf("borde1", "koper"), read("برد،"))
    }

    @Test
    fun newsReadingsSurviveRealNeuralPronunciationAndWindowCuts() {
        val text = "آیزنکوت و ترامپ با برد کوپر دیدار کردند. " +
            "پس از جنگ فرسایشی دولت کار را از سر خواهد گرفت. " +
            "توافق با مصر برای آموزش در گرو همکاری است."
        G2p.fromFiles(encoderFile, decoderFile).use { g2p ->
            for (size in listOf(40, 120, 240)) {
                val plan = PocketTextV2.planV2Chunks(
                    PocketTextV2.normalizeForModel(text), PocketTuning(g2pWindowChars = size),
                    g2p::phonemise, { it.split(' ').size },
                )
                val got = plan.chunks.joinToString(" ") { it.text }.split(' ')
                for (word in listOf("?Ayzenkut", "terAmp", "brad", "kuper", "jange", "sar", "mesr", "gerove")) {
                    assertEquals("window $size, expected $word in $got", 1, got.count { it == word })
                }
            }
        }
    }
}
