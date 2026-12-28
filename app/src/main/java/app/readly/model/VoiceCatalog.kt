package app.readly.model

import android.content.Context
import androidx.annotation.RawRes
import app.readly.R
import java.io.InputStream
import java.util.Locale

/** TTS model family. Decides the required files and the sherpa-onnx config. */
enum class VoiceFamily {
    KOKORO,
    PIPER,
    SUPERTONIC,
    KITTEN,
    TINY_AVA,
    POKKA,
    POCKET,
    PHONON,
}

/** Card order, titles and taglines for the family-grouped Voices screen. */
data class VoiceFamilyInfo(
    val family: VoiceFamily,
    val title: String,
    val tagline: String,
)

/**
 * One downloadable voice pack.
 *
 * @param variant short chip label within its family card (e.g. `v2`, `Full`, `HD`).
 * @param voiceName Piper voice only (e.g. `Lessac (English)`); null for other families.
 * @param modelFile the family's main `.onnx` (PIPER/KITTEN/KOKORO). SUPERTONIC has four
 *   model files instead, so this is `""` and unused for that family.
 * @param speakers display names; the speaker id passed to synthesis is the index.
 * @param rtfNote honest speed note, measured on a Pixel 11 Pro.
 * @param about what sets this version apart from its siblings on the family card;
 *   null when the chip label already says it.
 * @param sampleRes raw resource id of the spoken sample clip (all clips say the same
 *   sentence). The file is `res/raw/<sampleName>.ogg`. `0` when [sampleUrl] is used.
 * @param lang Piper lang code from the JSON (e.g. `en_US`, `fa_IR`), or Pocket's
 *   2-letter code (`fa`); null otherwise.
 * @param sampleUrl remote sample clip for generated Piper packs (the official
 *   piper-samples mp3); null means the bundled [sampleRes] clip.
 * @param fileUrl direct URL of a single raw model file (Pocket on Hugging
 *   Face); null means the pack is a sherpa tar.bz2 archive. A single-file pack
 *   downloads straight to `<topDir>/<modelFile>` instead of being unpacked.
 * @param archiveUrl direct URL of a sherpa-style tar.bz2 archive hosted outside
 *   the sherpa-onnx release (Phonon on Hugging Face); null means the sherpa
 *   `tts-models` release URL. Ignored when [fileUrl] is set.
 */
data class VoicePack(
    val id: String,
    val displayName: String,
    val variant: String,
    val voiceName: String?,
    val family: VoiceFamily,
    val archive: String,
    val sizeBytes: Long,
    val sha256: String,
    val topDir: String,
    val modelFile: String,
    val speakers: List<String>,
    val rtfNote: String,
    @RawRes val sampleRes: Int,
    val lang: String? = null,
    val sampleUrl: String? = null,
    val fileUrl: String? = null,
    val archiveUrl: String? = null,
    val about: String? = null,
    val basePackId: String? = null,
    /** Only the named local profile is shared, never its full-size model dependency. */
    val profileId: String? = null,
) {
    /**
     * Download URL: [fileUrl] for single-file packs, then [archiveUrl] for
     * archives hosted elsewhere, else the sherpa-onnx `tts-models` release.
     */
    val url: String
        get() = fileUrl
            ?: archiveUrl
            ?: "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$archive"

    /** [sizeBytes] in decimal MB, rounded; the progress label shows this total. */
    val sizeMb: Int
        get() = ((sizeBytes + 500_000) / 1_000_000).toInt()

    /**
     * False while the pack has no download host: the file is copied to the
     * phone by hand, so nothing may offer or start a download for it.
     */
    val downloadable: Boolean
        get() = archive.isNotEmpty() || fileUrl != null

    val hasRecording: Boolean get() = sampleRes != 0 || sampleUrl != null

    /** Base name of the sample clip in `res/raw` (`.ogg` suffix not included). */
    val sampleName: String
        get() = "sample_" + id.replace('-', '_')

    /** 2-letter ISO languages this pack can read, for Smart voice ranking. */
    fun languages(): Set<String> {
        if (family == VoiceFamily.PIPER) {
            val code = lang ?: return emptySet()
            if (code == "fa_en") return setOf("fa", "en")
            return setOf(code.substringBefore("_"))
        }
        if (family == VoiceFamily.TINY_AVA || family == VoiceFamily.POKKA) return setOf("fa")
        if (family == VoiceFamily.POCKET) return setOf("fa")
        if (family == VoiceFamily.PHONON) return setOf("en")
        if (id == "supertonic-3") return VoiceCatalog.SUPERTONIC3_LANGS
        return setOf("en")
    }
}

/**
 * Voice packs: 6 hand-written packs plus the generated Piper list from
 * `assets/piper_voices.json` (see `scripts/gen_piper_catalog.py`).
 *
 * The Piper list needs a [Context] to load, so call [ensureLoaded] from
 * `Application.onCreate` before anything touches [ALL]; tests use [loadForTests].
 */
object VoiceCatalog {
    private val models = org.json.JSONObject(
        requireNotNull(VoiceCatalog::class.java.getResourceAsStream("/app/readly/persian/models.json")) {
            "Missing Persian weight catalog. Reinstall Readly."
        }.bufferedReader().use { it.readText() },
    )
    private fun modelDir(id: String): String {
        val record = models.getJSONObject(id)
        val sha = record.getString("sha256")
        require(sha.matches(Regex("[a-f0-9]{64}"))) { "Invalid Persian voice revision." }
        return if (sha == record.getString("original")) id else "$id-$sha"
    }

    private fun avaProfile(name: String, label: String, bytes: Long, sha: String) = VoicePack(
        id = "tiny-ava-v2-$name",
        displayName = "Tiny Ava",
        variant = label,
        voiceName = null,
        family = VoiceFamily.TINY_AVA,
        archive = "",
        sizeBytes = bytes,
        sha256 = sha,
        topDir = "tiny-ava-v2-$name",
        modelFile = "$name.ava",
        speakers = listOf(label),
        rtfNote = "Local Persian voice",
        sampleRes = 0,
        lang = "fa",
        basePackId = "tiny-ava-v2",
    )

    /** Fresh installs download this pack. */
    const val DEFAULT_ID = "supertonic-2"

    /** The only pack before pack switching; kept as the default when already installed. */
    const val KOKORO_ID = "kokoro-en"

    /**
     * Install dirs of voices removed from the catalog. Nothing can list or delete
     * them any more, so [VoiceModelStore.deleteRetired] frees the space.
     */
    val RETIRED_DIRS = listOf("pocket-farsi-v1", "tiny-ava")

    /** The 31 language codes Supertonic 3 covers (sherpa's example list). */
    val SUPERTONIC3_LANGS: Set<String> = setOf(
        "en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es", "et",
        "fi", "fr", "hi", "hr", "hu", "id", "it", "lt", "lv", "nl", "pl",
        "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi",
    )

    /**
     * Phonon voice names, in speaker-id order: the speaker id is the index into
     * this list, and each name is both the file `voices/<name>.safetensors` and
     * the name passed to `ptts_set_voice`.
     */
    val PHONON_VOICE_FILES =
        listOf("zoey", "everly", "easton", "micah", "freya", "alfie", "hadley", "preston")

    private fun numberedVoices(n: Int): List<String> = (1..n).map { "Voice $it" }

    private val KOKORO_SPEAKERS = listOf(
        "Default (American, female)",
        "Bella (American, female)",
        "Nicole (American, female)",
        "Sarah (American, female)",
        "Sky (American, female)",
        "Adam (American, male)",
        "Michael (American, male)",
        "Emma (British, female)",
        "Isabella (British, female)",
        "George (British, male)",
        "Lewis (British, male)",
    )

    /** Hand-written packs in catalog order, before the generated Piper block. */
    private val CORE_BEFORE_PIPER: List<VoicePack> = listOf(
        VoicePack(
            id = "supertonic-2",
            displayName = "Supertonic 2",
            variant = "v2",
            voiceName = null,
            family = VoiceFamily.SUPERTONIC,
            archive = "sherpa-onnx-supertonic-tts-int8-2026-03-06.tar.bz2",
            sizeBytes = 84692981L,
            sha256 = "8c74359f63edd5045d47747f65331f0f6dbcbc91d7e898dd756d631295fe3259",
            topDir = "sherpa-onnx-supertonic-tts-int8-2026-03-06",
            modelFile = "",
            speakers = numberedVoices(10),
            rtfNote = "About 12× faster than real time",
            sampleRes = R.raw.sample_supertonic_2,
            about = "Fastest, English only",
        ),
        VoicePack(
            id = "supertonic-3",
            displayName = "Supertonic 3",
            variant = "v3",
            voiceName = null,
            family = VoiceFamily.SUPERTONIC,
            archive = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
            sizeBytes = 128774318L,
            sha256 = "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427",
            topDir = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11",
            modelFile = "",
            speakers = numberedVoices(10),
            rtfNote = "About 3× faster than real time",
            sampleRes = R.raw.sample_supertonic_3,
            about = "More natural, 31 languages",
        ),
        VoicePack(
            id = "kokoro-en",
            displayName = "Kokoro",
            variant = "Full",
            voiceName = null,
            family = VoiceFamily.KOKORO,
            archive = "kokoro-en-v0_19.tar.bz2",
            sizeBytes = 319625534L,
            sha256 = "912804855a04745fa77a30be545b3f9a5d15c4d66db00b88cbcd4921df605ac7",
            topDir = "kokoro-en-v0_19",
            modelFile = "model.onnx",
            speakers = KOKORO_SPEAKERS,
            rtfNote = "About 1.5–2× faster than real time",
            sampleRes = R.raw.sample_kokoro_en,
        ),
        VoicePack(
            id = "kokoro-en-compact",
            displayName = "Kokoro Compact",
            variant = "Compact",
            voiceName = null,
            family = VoiceFamily.KOKORO,
            archive = "kokoro-int8-en-v0_19.tar.bz2",
            sizeBytes = 103248205L,
            sha256 = "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd",
            topDir = "kokoro-int8-en-v0_19",
            modelFile = "model.int8.onnx",
            speakers = KOKORO_SPEAKERS,
            rtfNote = "About real time on a Pixel 11 Pro; may pause between sentences on slower phones",
            sampleRes = R.raw.sample_kokoro_en_compact,
        ),
    )

    /** Hand-written packs after the Piper block. */
    private val CORE_AFTER_PIPER: List<VoicePack> = listOf(
        VoicePack(
            id = "kitten-mini",
            displayName = "Kitten Mini",
            variant = "Mini",
            voiceName = null,
            family = VoiceFamily.KITTEN,
            archive = "kitten-mini-en-v0_8.tar.bz2",
            sizeBytes = 67547594L,
            sha256 = "518f9b130320f690d5b5476df77bde4215fca67773cda16710318e5081234b9d",
            topDir = "kitten-mini-en-v0_8",
            modelFile = "model.onnx",
            speakers = numberedVoices(8),
            rtfNote = "About 2× faster than real time",
            sampleRes = R.raw.sample_kitten_mini,
        ),
        VoicePack(
            id = "tiny-ava-v2",
            displayName = "Tiny Ava",
            variant = "Mana",
            voiceName = null,
            family = VoiceFamily.TINY_AVA,
            archive = "",
            sizeBytes = models.getJSONObject("tiny-ava-v2").getLong("size"),
            sha256 = models.getJSONObject("tiny-ava-v2").getString("sha256"),
            topDir = modelDir("tiny-ava-v2"),
            modelFile = "tiny-ava-v2.onnx",
            speakers = listOf("Mana"),
            rtfNote = "Persian · Mana",
            sampleRes = 0,
            lang = "fa",
            fileUrl = models.getJSONObject("tiny-ava-v2").getString("url"),
        ),
        VoicePack(
            id = "pokka-mana",
            displayName = "Pokka",
            variant = "Mana",
            voiceName = null,
            family = VoiceFamily.POKKA,
            archive = "",
            sizeBytes = models.getJSONObject("pokka-mana").getLong("size"),
            sha256 = models.getJSONObject("pokka-mana").getString("sha256"),
            topDir = modelDir("pokka-mana"),
            modelFile = "model.safetensors",
            speakers = listOf("Mana"),
            rtfNote = "Persian · Mana",
            sampleRes = 0,
            lang = "fa",
            fileUrl = models.getJSONObject("pokka-mana").getString("url"),
        ),
        VoicePack(
            id = "pokka-ravi",
            displayName = "Pokka",
            variant = "Ravi",
            voiceName = null,
            family = VoiceFamily.POKKA,
            archive = "",
            sizeBytes = 127_630_230L,
            sha256 = "62c0314714ca7657ec1efe06d81046bd2dfa01809a1368cc1541f206a655197b",
            topDir = "pokka-ravi",
            modelFile = "ravi.pokka",
            speakers = listOf("Ravi"),
            rtfNote = "Local Persian voice",
            sampleRes = 0,
            lang = "fa",
            basePackId = "pokka-mana",
        ),
        VoicePack(
            id = "pokka-ravi-mini",
            displayName = "Pokka",
            variant = "Ravi Mini",
            voiceName = null,
            family = VoiceFamily.POKKA,
            archive = "",
            sizeBytes = models.getJSONObject("pokka-ravi-mini").getLong("size"),
            sha256 = models.getJSONObject("pokka-ravi-mini").getString("sha256"),
            topDir = modelDir("pokka-ravi-mini"),
            modelFile = "model.safetensors",
            speakers = listOf("Ravi Mini"),
            rtfNote = "Persian · Ravi Mini",
            sampleRes = 0,
            lang = "fa",
            fileUrl = models.getJSONObject("pokka-ravi-mini").getString("url"),
            profileId = "pokka-ravi",
        ),
        VoicePack(
            id = "tiny-ava-v2-dariush-neural",
            displayName = "Tiny Ava",
            variant = "Dariush · Neural",
            voiceName = null,
            family = VoiceFamily.TINY_AVA,
            archive = "",
            sizeBytes = 68_753_308L,
            sha256 = "6b771396867debd8503d12589195f5e883d49049c4b31950f4d1a3df614ea36a",
            topDir = "tiny-ava-v2-dariush-neural",
            modelFile = "dariush-neural.onnx",
            speakers = listOf("Dariush · Neural"),
            rtfNote = "Local Persian voice",
            sampleRes = 0,
            lang = "fa",
        ),
        avaProfile(
            "dariush", "Dariush · Fast", 137_825L,
            "8e6745f67554586328b8dc3de3b1d0797e1161ac2442cdb3fdef7c9a476e9aad",
        ),
        avaProfile(
            "parisa", "Parisa", 73L,
            "967f5d32a5771ec56137da56fe03ee8db8d1a7ced42ddfaa8a500489f2858091",
        ),
        VoicePack(
            id = "pocket-farsi-v2",
            displayName = "Pocket Farsi",
            variant = "v2",
            voiceName = null,
            family = VoiceFamily.POCKET,
            archive = "",
            sizeBytes = models.getJSONObject("pocket-farsi-v2").getLong("size"),
            sha256 = models.getJSONObject("pocket-farsi-v2").getString("sha256"),
            topDir = modelDir("pocket-farsi-v2"),
            modelFile = "pocket-farsi-v2.onnx",
            speakers = listOf("Voice A"),
            rtfNote = "Speed on phones not measured yet",
            sampleRes = R.raw.sample_pocket_farsi_v2,
            lang = "fa",
            fileUrl = models.getJSONObject("pocket-farsi-v2").getString("url"),
        ),
        VoicePack(
            id = "pocket-v2-dariush",
            displayName = "Pocket Farsi",
            variant = "Dariush",
            voiceName = null,
            family = VoiceFamily.POCKET,
            archive = "",
            sizeBytes = 226_386_655L,
            sha256 = "d08ff559a9b29a6d16b4e74f17e59affb3916d5452d6df59cf5b0fc0fe329f8f",
            topDir = "pocket-v2-dariush",
            modelFile = "dariush.onnx",
            speakers = listOf("Dariush"),
            rtfNote = "Local Persian voice",
            sampleRes = 0,
            lang = "fa",
        ),
        VoicePack(
            id = "phonon-31m-en",
            displayName = "Phonon English",
            variant = "31m",
            voiceName = null,
            family = VoiceFamily.PHONON,
            archive = "phonon-31m-en.tar.bz2",
            archiveUrl = "https://huggingface.co/saostad/readly-voices/resolve/main/phonon-31m-en/phonon-31m-en.tar.bz2",
            sizeBytes = 52_850_882L,
            // SHA-256 of the archive.
            sha256 = "a7afb1bb47bf99b233875795bacb43b9911c88f8c9e7e5f3f3692769df46dae0",
            topDir = "phonon-31m-en",
            modelFile = "model.q8.gguf",
            speakers = listOf(
                "Zoey (American, female)",
                "Everly (American, female)",
                "Easton (American, male)",
                "Micah (American, male)",
                "Freya (British, female)",
                "Alfie (British, male)",
                "Hadley (American, female)",
                "Preston (American, male)",
            ),
            rtfNote = "About 3.5× faster than real time on a Pixel 11 Pro",
            sampleRes = R.raw.sample_phonon_31m_en,
            lang = null,
        ),
    )

    @Volatile
    private var piperPacks: List<VoicePack>? = null

    /** Loads the generated Piper list from assets once; call from `Application.onCreate`. */
    @Synchronized
    fun ensureLoaded(context: Context) {
        if (piperPacks == null) {
            context.assets.open(PiperCatalogJson.ASSET_NAME).use { stream ->
                piperPacks = streamToPacks(stream)
            }
        }
    }

    /** Test hook: loads the Piper list from any stream. */
    @Synchronized
    fun loadForTests(stream: InputStream) {
        stream.use { piperPacks = streamToPacks(it) }
    }

    private fun streamToPacks(stream: InputStream): List<VoicePack> =
        PiperCatalogJson.parse(stream.readBytes().toString(Charsets.UTF_8)).map(::packFromEntry)

    /** All packs (hand-written + generated Piper); fails fast before [ensureLoaded]. */
    val ALL: List<VoicePack>
        get() = CORE_BEFORE_PIPER + requirePiper() + CORE_AFTER_PIPER

    private fun requirePiper(): List<VoicePack> =
        piperPacks ?: error("VoiceCatalog is not loaded: call ensureLoaded(context) first")

    /** Keep saved voice assignments when a pack is replaced or renamed. */
    val PACK_ALIASES: Map<String, String> = mapOf(
        "tiny-ava" to "tiny-ava-v2",
        "piper-lessac" to "piper-en_US-lessac-medium",
        "piper-ryan" to "piper-en_US-ryan-medium",
        "piper-amy" to "piper-en_US-amy-medium",
        "piper-alba" to "piper-en_GB-alba-medium",
        "piper-lessac-high" to "piper-en_US-lessac-high",
        "piper-lessac-compact" to "piper-en_US-lessac-medium-compact",
    )

    /**
     * Canonical id for [id]: follows [PACK_ALIASES] when the target exists in the
     * catalog, otherwise [id] unchanged.
     */
    fun resolvePackId(id: String): String {
        val target = PACK_ALIASES[id] ?: return id
        return if (ALL.any { it.id == target }) target else id
    }

    /** The pack with [id], following [PACK_ALIASES]; null when unknown. */
    fun byId(id: String): VoicePack? =
        ALL.find { it.id == id }
            ?: PACK_ALIASES[id]?.let { target -> ALL.find { it.id == target } }

    /** Maps one generated entry to a [VoicePack]. Pure; also covered by tests. */
    fun packFromEntry(e: PiperVoiceEntry): VoicePack {
        val variant = when {
            !e.compact -> when (e.quality) {
                "x_low" -> "Tiny"
                "low" -> "Low"
                "medium" -> "Standard"
                else -> "HD" // "high"; the generator only emits the four qualities
            }
            e.quality == "medium" -> "Compact"
            // A voice can ship int8 builds of several qualities (e.g. Thorsten
            // low/medium/high): qualify those so chips stay unambiguous.
            e.quality == "low" -> "Low Compact"
            e.quality == "high" -> "HD Compact"
            else -> "Tiny Compact" // x_low
        }
        val voiceName = "${voiceTitle(e.voice)} (${langShort(e.lang)})"
        return VoicePack(
            id = e.id,
            displayName = "Piper $voiceName",
            variant = variant,
            voiceName = voiceName,
            family = VoiceFamily.PIPER,
            archive = e.archive,
            sizeBytes = e.sizeBytes,
            sha256 = e.sha256,
            topDir = e.topDir,
            modelFile = e.modelFile,
            speakers = listOf("Default"),
            rtfNote = when {
                e.compact -> "About 5× faster than real time"
                e.quality == "high" -> "About 2.5× faster than real time"
                else -> "About 11× faster than real time"
            },
            sampleRes = 0,
            lang = e.lang,
            sampleUrl = piperSampleUrl(e.lang, e.voice, e.quality),
        )
    }

    /** `ganji_adabi` → `Ganji Adabi`; hyphenated parts keep their hyphen. */
    fun voiceTitle(voice: String): String =
        voice.split("_").joinToString(" ") { part ->
            part.split("-").joinToString("-") { word ->
                word.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
            }
        }

    /** Short language name for voice names, e.g. `Persian`, `English`. */
    fun langShort(lang: String): String = when (lang) {
        "fa_en" -> "Persian + English"
        "fa" -> "Persian"
        else -> Locale(lang.substringBefore("_")).getDisplayLanguage(Locale.US)
            .replaceFirstChar { it.titlecase(Locale.US) }.ifEmpty { lang }
    }

    /** Full language name for the Language spinner, e.g. `Persian (Iran)`. */
    fun langDisplay(lang: String): String = when (lang) {
        "fa_en" -> "Persian + English"
        "fa" -> "Persian"
        else -> {
            val short = langShort(lang)
            val region = lang.substringAfter("_", "")
            if (region.isEmpty()) {
                short
            } else {
                "$short (${Locale("", region).getDisplayCountry(Locale.US).ifEmpty { region }})"
            }
        }
    }

    /**
     * Official Piper sample clip for ([lang], [voice], [quality]). [quality] is the
     * base quality: compacts reuse their voice's non-compact clip. Best effort for
     * region-less langs (`fa`).
     */
    fun piperSampleUrl(lang: String, voice: String, quality: String): String {
        val first = if (Regex("[a-z]{2,3}_[A-Z]{2}").matches(lang)) {
            lang.substringBefore("_")
        } else {
            lang
        }
        return "https://rhasspy.github.io/piper-samples/samples/$first/$lang/$voice/$quality/speaker_0.mp3"
    }

    /** Family cards in display order (the Piper tagline is computed from the JSON). */
    val FAMILIES: List<VoiceFamilyInfo> by lazy {
        listOf(
            VoiceFamilyInfo(VoiceFamily.SUPERTONIC, "Supertonic", "Fastest, natural · 10 voices"),
            VoiceFamilyInfo(VoiceFamily.KOKORO, "Kokoro", "Most natural · 11 voices"),
            VoiceFamilyInfo(VoiceFamily.PIPER, "Piper", piperTagline()),
            VoiceFamilyInfo(VoiceFamily.KITTEN, "Kitten", "Compact · 8 voices"),
            VoiceFamilyInfo(VoiceFamily.POKKA, "Pokka", "Persian"),
            VoiceFamilyInfo(VoiceFamily.TINY_AVA, "Tiny Ava", "Fast, lightweight Persian"),
            VoiceFamilyInfo(VoiceFamily.POCKET, "Pocket", "Natural Persian"),
            VoiceFamilyInfo(VoiceFamily.PHONON, "Phonon", "Natural English, experimental · 8 voices"),
        )
    }

    /** `Light and fast · 179 voices in 50 languages`, counted from the JSON. */
    fun piperTagline(): String {
        val packs = requirePiper()
        val standard = packs.count { it.variant in NON_COMPACT_VARIANTS }
        val langs = packs.mapNotNull { it.lang }.distinct().size
        return "Light and fast · $standard voices in $langs languages"
    }

    private val NON_COMPACT_VARIANTS = setOf("Tiny", "Low", "Standard", "HD")

    /** Card info for [family]. */
    fun familyInfo(family: VoiceFamily): VoiceFamilyInfo =
        FAMILIES.first { it.family == family }

    /** Packs in [family], in catalog order. */
    fun packsFor(family: VoiceFamily): List<VoicePack> =
        ALL.filter { it.family == family }

    /** Piper lang codes: en_US, en_GB, fa_IR first, then the rest A–Z by display name. */
    fun piperLangs(): List<String> {
        val langs = requirePiper().mapNotNull { it.lang }.distinct()
        val pinned = listOf("en_US", "en_GB", "fa_IR").filter { it in langs }
        return pinned + (langs - pinned.toSet()).sortedBy { langDisplay(it) }
    }

    /** Distinct Piper [VoicePack.voiceName]s for [lang], in catalog order. */
    fun piperVoices(lang: String): List<String> =
        requirePiper().filter { it.lang == lang }.mapNotNull { it.voiceName }.distinct()

    /** The Piper pack for [lang] + [voiceName] + [variant], or null when missing. */
    fun piperPack(lang: String, voiceName: String, variant: String): VoicePack? =
        requirePiper().find {
            it.lang == lang && it.voiceName == voiceName && it.variant == variant
        }

    /** Canonical Piper quality order for the Quality segments. */
    val PIPER_QUALITY_ORDER = listOf("Tiny", "Low", "Standard", "HD")

    /**
     * Base quality of a Piper [VoicePack.variant]: `"Compact"` is Standard's
     * int8 build, `"Low Compact"` Low's, and the rest are their own quality.
     * Piper variants only (other families reuse the word differently).
     */
    fun baseQuality(variant: String): String = when {
        variant == "Compact" -> "Standard"
        variant.endsWith(" Compact") -> variant.removeSuffix(" Compact")
        else -> variant
    }

    /**
     * True for the Piper int8 builds (`"Compact"`, `"Low Compact"`, …).
     * Piper variants only.
     */
    fun isCompactVariant(variant: String): Boolean = variant.endsWith("Compact")

    /**
     * One-line control labels for the Voices screen. Every one fits without
     * truncation: ButtonOneLineTest sweeps the whole catalog at ≤ 18 chars.
     */

    /** Any segment's [label], with a check mark when it holds the voice in use. */
    fun markInUse(label: String, inUse: Boolean): String = if (inUse) "✓ $label" else label

    /** A two-part voice label already uses the second slot for its variant. */
    fun segmentLabel(variant: String, sizeMb: Int): String =
        if (sizeMb == 0 || '·' in variant || ' ' in variant) variant else "$variant · $sizeMb MB"

    /** Piper Size segment: `"Full · 67 MB"` or `"Compact · 21 MB"`. */
    fun sizeLabel(compact: Boolean, sizeMb: Int): String =
        "${if (compact) "Compact" else "Full"} · $sizeMb MB"

    /** Main download button: `"Download · 21 MB"`. */
    fun downloadLabel(sizeMb: Int): String = "Download · $sizeMb MB"

    /**
     * Piper language chip: `"<Language> (<REGION CODE>)"`, e.g. `"English (US)"`;
     * region-less codes show only the language. The list sheet keeps [langDisplay].
     */
    fun langChipLabel(lang: String): String {
        if (lang == "fa_en") return langShort(lang)
        val region = lang.substringAfter("_", "")
        return if (region.isEmpty()) langShort(lang) else "${langShort(lang)} ($region)"
    }

    /** Voice names longer than this show their first word in the voice chip. */
    const val VOICE_CHIP_MAX_CHARS = 14

    /**
     * Piper voice chip: the full name up to [VOICE_CHIP_MAX_CHARS] chars, else
     * the first word (`"Lessac (English)"` → `"Lessac"`). A hyphenated single
     * token splits on `"-"` too, so the longest catalog name still fits one line.
     */
    fun voiceChipLabel(voiceName: String): String {
        if (voiceName.length <= VOICE_CHIP_MAX_CHARS) return voiceName
        return voiceName.substringBefore(" ").substringBefore("-")
    }

    /**
     * Short display name for the Storage list and the main screen, e.g.
     * `"Supertonic v2"`, `"Kokoro (Full)"`, `"Piper Lessac (HD)"`, `"Piper Ryan"`.
     * Piper Standard omits the variant.
     */
    fun shortName(pack: VoicePack): String {
        val title = familyInfo(pack.family).title
        if (pack.family == VoiceFamily.TINY_AVA || pack.id == "pocket-v2-dariush") return "$title v2 · ${pack.variant}"
        return when (pack.family) {
            VoiceFamily.POKKA -> "$title · ${pack.variant}"
            VoiceFamily.SUPERTONIC, VoiceFamily.KITTEN, VoiceFamily.TINY_AVA, VoiceFamily.POCKET, VoiceFamily.PHONON ->
                "$title ${pack.variant}"
            VoiceFamily.KOKORO -> "$title (${pack.variant})"
            VoiceFamily.PIPER -> {
                val short = pack.voiceName?.substringBefore(" (") ?: pack.displayName
                if (pack.variant == "Standard") "$title $short" else "$title $short (${pack.variant})"
            }
        }
    }
}
