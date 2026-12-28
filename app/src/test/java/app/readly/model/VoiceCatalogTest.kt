package app.readly.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VoiceCatalogTest {

    @Test
    fun pokkaIsASeparatePersianDownloadWithTheSharedManaWeights() {
        val pack = VoiceCatalog.packsFor(VoiceFamily.POKKA).single { it.id == "pokka-mana" }
        assertEquals("pokka-mana", pack.id)
        assertEquals("model.safetensors", pack.modelFile)
        assertEquals(setOf("fa"), pack.languages())
        assertEquals("Pokka · Mana", VoiceCatalog.shortName(pack))
        assertTrue(ReadingVoices.matches("پوکا", pack))
        assertTrue(ReadingVoices.matches("Pokka", pack))
        checkDornaModel(pack)
    }

    @Test
    fun raviRequiresLocalInstallationAndDoesNotChangeTheDownload() {
        val packs = VoiceCatalog.packsFor(VoiceFamily.POKKA)
        val ravi = packs.single { it.id == "pokka-ravi" }
        val mana = packs.single { it.id == "pokka-mana" }
        assertEquals("ravi.pokka", ravi.modelFile)
        assertEquals(mana.id, ravi.basePackId)
        assertFalse(ravi.downloadable)
        assertFalse(ravi.hasRecording)
        assertEquals("Pokka · Ravi", ReadingVoices.label(ravi, 0))
        assertTrue(ReadingVoices.matches("پوکا راوی", ravi))
        assertFalse(ReadingVoices.matches("مانا", ravi))
        assertEquals(listOf(mana), ReadingVoices.available("fa", packs, emptySet()))
        val all = packs.map { it.id }.toSet()
        assertTrue(ravi in ReadingVoices.available("fa", packs, all))
        assertEquals(ravi, ReadingVoices.assigned("fa", ravi.id, packs))
        assertTrue(ReadingVoices.available("en", packs, all).isEmpty())
        assertEquals(SmartVoice.rank(mana), SmartVoice.rank(ravi))
    }

    @Test
    fun miniHasItsOwnDownloadAndNeedsTheLocalProfile() {
        val packs = VoiceCatalog.packsFor(VoiceFamily.POKKA)
        val mini = packs.single { it.id == "pokka-ravi-mini" }
        checkDornaModel(mini)
        assertEquals("pokka-ravi", mini.profileId)
        assertEquals("Pokka · Ravi Mini", ReadingVoices.label(mini, 0))
        assertTrue(ReadingVoices.matches("راوی مینی", mini))
        assertTrue(ReadingVoices.matches("Ravi Mini", mini))
        assertFalse(ReadingVoices.matches("مانا", mini))
        assertFalse(mini in ReadingVoices.available("fa", packs, emptySet()))
        assertTrue(mini in ReadingVoices.available("fa", packs, setOf("pokka-ravi")))
        assertEquals(mini, ReadingVoices.assigned("fa", mini.id, packs))
        assertFalse(mini in ReadingVoices.available("en", packs, setOf(mini.id)))
    }

    private fun checkDornaModel(pack: VoicePack) {
        val json = javaClass.getResourceAsStream("/app/readly/persian/models.json")!!
            .bufferedReader().use { it.readText() }
        val model = JSONObject(json).getJSONObject(pack.id)
        val sha = model.getString("sha256")
        val dir = if (sha == model.getString("original")) pack.id else "${pack.id}-$sha"
        assertEquals(dir, pack.topDir)
        assertEquals(model.getLong("size"), pack.sizeBytes)
        assertEquals(model.getString("url"), pack.url)
        assertEquals(sha, pack.sha256)
        assertTrue(pack.downloadable)
    }

    @Before
    fun loadCatalog() = TestVoices.loadCatalog()

    @Test
    fun ids_areUnique() {
        val ids = VoiceCatalog.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun defaultId_exists() {
        assertNotNull(VoiceCatalog.byId(VoiceCatalog.DEFAULT_ID))
    }

    @Test
    fun urls_endWithArchiveName() {
        for (pack in VoiceCatalog.ALL) {
            // Single-file packs (Pocket) use their direct host URL instead.
            if (pack.fileUrl != null) continue
            assertTrue("${pack.id}: ${pack.url}", pack.url.endsWith("/${pack.archive}"))
        }
    }

    @Test
    fun url_usesSherpaReleaseForBareArchive() {
        val pack = testPack(archive = "test-pack.tar.bz2")
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/test-pack.tar.bz2",
            pack.url,
        )
    }

    @Test
    fun url_usesArchiveUrlForHostedArchive() {
        val pack = testPack(
            archive = "phonon-31m-en.tar.bz2",
            archiveUrl = "https://huggingface.co/example/phonon-31m-en.tar.bz2",
        )
        assertEquals("https://huggingface.co/example/phonon-31m-en.tar.bz2", pack.url)
    }

    @Test
    fun url_prefersFileUrlOverArchiveUrl() {
        val pack = testPack(
            archive = "unused.tar.bz2",
            archiveUrl = "https://example.com/unused.tar.bz2",
            fileUrl = "https://example.com/model.onnx",
        )
        assertEquals("https://example.com/model.onnx", pack.url)
    }

    @Test
    fun sha256_is64LowercaseHex() {
        val hex64 = Regex("[0-9a-f]{64}")
        for (pack in VoiceCatalog.ALL) {
            if (!pack.downloadable) continue
            assertTrue("${pack.id}: ${pack.sha256}", hex64.matches(pack.sha256))
        }
    }

    @Test
    fun speakerCounts_matchFamily() {
        val expected = mapOf(
            VoiceFamily.KOKORO to 11,
            VoiceFamily.PIPER to 1,
            VoiceFamily.SUPERTONIC to 10,
            VoiceFamily.KITTEN to 8,
            VoiceFamily.POKKA to 1,
            VoiceFamily.TINY_AVA to 1,
            VoiceFamily.POCKET to 1,
            VoiceFamily.PHONON to 8,
        )
        for (pack in VoiceCatalog.ALL) {
            assertEquals(pack.id, expected[pack.family], pack.speakers.size)
        }
    }

    @Test
    fun sizeMb_isDecimalRounded() {
        assertEquals(320, VoiceCatalog.byId("kokoro-en")!!.sizeMb)
        assertEquals(85, VoiceCatalog.byId("supertonic-2")!!.sizeMb)
        assertEquals(21, VoiceCatalog.byId("piper-en_US-lessac-medium-compact")!!.sizeMb)
    }

    @Test
    fun kokoroCompact_sitsAfterKokoroAndUsesInt8Model() {
        val compact = VoiceCatalog.byId("kokoro-en-compact")!!
        assertEquals(VoiceFamily.KOKORO, compact.family)
        assertEquals(11, compact.speakers.size)
        assertEquals(11, VoiceCatalog.byId(VoiceCatalog.KOKORO_ID)!!.speakers.size)
        assertEquals("model.int8.onnx", compact.modelFile)
        assertEquals("kokoro-int8-en-v0_19", compact.topDir)
        assertEquals(103, compact.sizeMb)
        val ids = VoiceCatalog.ALL.map { it.id }
        assertEquals(ids.indexOf("kokoro-en") + 1, ids.indexOf("kokoro-en-compact"))
    }

    @Test
    fun everyPack_hasVariant() {
        for (pack in VoiceCatalog.ALL) {
            assertTrue("${pack.id}: blank variant", pack.variant.isNotBlank())
        }
    }

    @Test
    fun voiceName_onlyOnPiper() {
        for (pack in VoiceCatalog.ALL) {
            if (pack.family == VoiceFamily.PIPER) {
                assertTrue("${pack.id}: blank voiceName", !pack.voiceName.isNullOrBlank())
            } else {
                assertEquals("${pack.id}: non-Piper must not have a voiceName", null, pack.voiceName)
            }
        }
    }

    @Test
    fun piperLangVoiceVariant_areUnique() {
        val keys = VoiceCatalog.packsFor(VoiceFamily.PIPER)
            .map { Triple(it.lang, it.voiceName, it.variant) }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun eachFamily_hasAtLeastOnePack() {
        for (family in VoiceFamily.values()) {
            assertTrue("$family has no packs", VoiceCatalog.packsFor(family).isNotEmpty())
        }
        assertEquals(8, VoiceCatalog.FAMILIES.size)
    }

    @Test
    fun piperPack_lookupByLangVoiceVariant() {
        assertEquals(null, VoiceCatalog.piperPack("en_GB", "Alba (English)", "HD"))
        assertEquals(
            "piper-en_US-lessac-high",
            VoiceCatalog.piperPack("en_US", "Lessac (English)", "HD")!!.id,
        )
        assertEquals(
            listOf(
                "Amir (Persian)",
                "Ganji (Persian)",
                "Ganji Adabi (Persian)",
                "Gyro (Persian)",
                "Reza Ibrahim (Persian)",
            ),
            VoiceCatalog.piperVoices("fa_IR"),
        )
        val us = VoiceCatalog.piperVoices("en_US")
        assertTrue(us.containsAll(listOf("Lessac (English)", "Ryan (English)", "Amy (English)")))
    }

    @Test
    fun shortName_matchesSpec() {
        fun short(id: String) = VoiceCatalog.shortName(VoiceCatalog.byId(id)!!)
        assertEquals("Supertonic v2", short("supertonic-2"))
        assertEquals("Kokoro (Full)", short("kokoro-en"))
        assertEquals("Kokoro (Compact)", short("kokoro-en-compact"))
        assertEquals("Piper Lessac (HD)", short("piper-en_US-lessac-high"))
        assertEquals("Piper Ryan", short("piper-en_US-ryan-medium"))
        assertEquals("Kitten Mini", short("kitten-mini"))
    }

    /** A bare version number says nothing, so each `v<n>` pack explains itself. */
    @Test
    fun versionedPacks_sayWhatSetsThemApart() {
        val versioned = VoiceCatalog.ALL.filter { Regex("v\\d+").matches(it.variant) }
        assertTrue(versioned.isNotEmpty())
        for ((family, packs) in versioned.groupBy { it.family }) {
            if (packs.size == 1) continue // nothing to tell apart
            assertTrue("$family: missing about", packs.none { it.about.isNullOrBlank() })
            assertEquals("$family: same about", packs.size, packs.map { it.about }.distinct().size)
        }
        val v3 = VoiceCatalog.byId("supertonic-3")!!
        assertTrue(v3.about!!.contains("${v3.languages().size} languages"))
    }

    @Test
    fun everyHandWrittenPack_hasSampleClipInResRaw() {
        // Unit tests run from the module dir (`app/`), but fall back to the repo
        // root so the check also works when run from there.
        val bundled = VoiceCatalog.ALL.filter { it.sampleRes != 0 }
        assertTrue(bundled.isNotEmpty())
        for (pack in bundled) {
            val file = "src/main/res/raw/${pack.sampleName}.ogg"
            val exists = java.io.File(file).isFile || java.io.File("app/$file").isFile
            assertTrue("${pack.id}: missing res/raw/${pack.sampleName}.ogg", exists)
        }
    }

    @Test
    fun piperJsonPacks_streamSamples() {
        val piper = VoiceCatalog.packsFor(VoiceFamily.PIPER)
        assertTrue(piper.size >= 150)
        for (pack in piper) {
            assertEquals("${pack.id}: expected no bundled clip", 0, pack.sampleRes)
            assertTrue(
                "${pack.id}: bad sample URL ${pack.sampleUrl}",
                pack.sampleUrl!!.startsWith("https://rhasspy.github.io/piper-samples/samples/"),
            )
        }
    }

    @Test
    fun piperSampleUrl_usesBaseQuality() {
        assertEquals(
            "https://rhasspy.github.io/piper-samples/samples/en/en_US/ryan/medium/speaker_0.mp3",
            VoiceCatalog.byId("piper-en_US-ryan-medium")!!.sampleUrl,
        )
        // Compacts reuse their voice's non-compact clip.
        assertEquals(
            "https://rhasspy.github.io/piper-samples/samples/en/en_US/lessac/medium/speaker_0.mp3",
            VoiceCatalog.byId("piper-en_US-lessac-medium-compact")!!.sampleUrl,
        )
        assertEquals(
            "https://rhasspy.github.io/piper-samples/samples/fa/fa_IR/amir/medium/speaker_0.mp3",
            VoiceCatalog.byId("piper-fa_IR-amir-medium")!!.sampleUrl,
        )
    }

    @Test
    fun piperLangs_englishAndPersianFirstThenAlphabetical() {
        val langs = VoiceCatalog.piperLangs()
        assertEquals(listOf("en_US", "en_GB", "fa_IR"), langs.take(3))
        val rest = langs.drop(3)
        assertEquals(
            rest.sortedBy { VoiceCatalog.langDisplay(it) },
            rest,
        )
        assertTrue("fa" in rest && "fa_en" in rest)
    }

    @Test
    fun langDisplay_matchesSpec() {
        assertEquals("Persian (Iran)", VoiceCatalog.langDisplay("fa_IR"))
        assertEquals("Persian", VoiceCatalog.langDisplay("fa"))
        assertEquals("Persian + English", VoiceCatalog.langDisplay("fa_en"))
        assertEquals("Spanish", VoiceCatalog.langDisplay("es"))
        assertEquals("English (United States)", VoiceCatalog.langDisplay("en_US"))
        assertEquals("English (United Kingdom)", VoiceCatalog.langDisplay("en_GB"))
    }

    @Test
    fun piperTagline_countsComeFromJson() {
        val entries = TestVoices.loadEntries()
        val standard = entries.count { !it.compact }
        val langs = entries.map { it.lang }.distinct().size
        assertEquals(
            "Light and fast · $standard voices in $langs languages",
            VoiceCatalog.piperTagline(),
        )
    }

    @Test
    fun piperVariants_coverQualityAndCompact() {
        fun variant(id: String) = VoiceCatalog.byId(id)!!.variant
        assertEquals("Standard", variant("piper-en_US-lessac-medium"))
        assertEquals("HD", variant("piper-en_US-lessac-high"))
        assertEquals("Compact", variant("piper-en_US-lessac-medium-compact"))
        assertEquals("Low", variant("piper-ar_JO-kareem-low"))
        // One voice can ship several int8 builds: only medium's is plain "Compact".
        assertEquals("Compact", variant("piper-de_DE-thorsten-medium-compact"))
        assertEquals("Low Compact", variant("piper-de_DE-thorsten-low-compact"))
        assertEquals("HD Compact", variant("piper-de_DE-thorsten-high-compact"))
    }

    @Test
    fun piperRtfNote_byQualityAndCompact() {
        fun note(id: String) = VoiceCatalog.byId(id)!!.rtfNote
        assertEquals("About 11× faster than real time", note("piper-en_US-lessac-medium"))
        assertEquals("About 2.5× faster than real time", note("piper-en_US-lessac-high"))
        assertEquals("About 5× faster than real time", note("piper-en_US-lessac-medium-compact"))
    }

    @Test
    fun oldPiperIds_resolveViaAlias() {
        for ((old, target) in VoiceCatalog.PACK_ALIASES) {
            assertEquals(target, VoiceCatalog.byId(old)!!.id)
            assertEquals(target, VoiceCatalog.resolvePackId(old))
        }
        assertEquals("kokoro-en", VoiceCatalog.resolvePackId("kokoro-en"))
    }

    @Test
    fun ganjiAdabi_voiceNameIsTitleCased() {
        assertEquals(
            "Ganji Adabi (Persian)",
            VoiceCatalog.byId("piper-fa_IR-ganji_adabi-medium")!!.voiceName,
        )
    }

    @Test
    fun languages_englishOnlyPacks_coverEn() {
        for (id in listOf("supertonic-2", "kokoro-en", "kokoro-en-compact", "kitten-mini")) {
            assertEquals(id, setOf("en"), VoiceCatalog.byId(id)!!.languages())
        }
    }

    @Test
    fun languages_supertonic3_matchesSpecList() {
        assertEquals(
            setOf(
                "en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es", "et",
                "fi", "fr", "hi", "hr", "hu", "id", "it", "lt", "lv", "nl", "pl",
                "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi",
            ),
            VoiceCatalog.SUPERTONIC3_LANGS,
        )
        assertEquals(31, VoiceCatalog.SUPERTONIC3_LANGS.size)
        assertEquals(
            VoiceCatalog.SUPERTONIC3_LANGS,
            VoiceCatalog.byId("supertonic-3")!!.languages(),
        )
    }

    @Test
    fun langChipLabel_showsRegionCode() {
        assertEquals("English (US)", VoiceCatalog.langChipLabel("en_US"))
        assertEquals("English (GB)", VoiceCatalog.langChipLabel("en_GB"))
        assertEquals("Persian (IR)", VoiceCatalog.langChipLabel("fa_IR"))
        assertEquals("Persian", VoiceCatalog.langChipLabel("fa"))
        assertEquals("Persian + English", VoiceCatalog.langChipLabel("fa_en"))
    }

    @Test
    fun voiceChipLabel_capsLongNamesAtFirstWord() {
        assertEquals("Lessac", VoiceCatalog.voiceChipLabel("Lessac (English)"))
        // Exactly 14 chars: kept whole.
        assertEquals("Alba (English)", VoiceCatalog.voiceChipLabel("Alba (English)"))
        assertEquals("Ganji", VoiceCatalog.voiceChipLabel("Ganji Adabi (Persian)"))
        // A hyphenated single token splits on "-" too.
        assertEquals(
            "Rezahedayatfar",
            VoiceCatalog.voiceChipLabel("Rezahedayatfar-Ibrahimwalk (Persian + English)"),
        )
    }

    @Test
    fun baseQuality_mapsCompactVariants() {
        assertEquals("Standard", VoiceCatalog.baseQuality("Standard"))
        assertEquals("Standard", VoiceCatalog.baseQuality("Compact"))
        assertEquals("Low", VoiceCatalog.baseQuality("Low Compact"))
        assertEquals("HD", VoiceCatalog.baseQuality("HD Compact"))
        assertEquals("Tiny", VoiceCatalog.baseQuality("Tiny Compact"))
        assertTrue(VoiceCatalog.isCompactVariant("Compact"))
        assertTrue(VoiceCatalog.isCompactVariant("Low Compact"))
        assertFalse(VoiceCatalog.isCompactVariant("Standard"))
        assertFalse(VoiceCatalog.isCompactVariant("Low"))
    }

    @Test
    fun segmentSizeAndDownloadLabels_matchSpec() {
        assertEquals("v2 · 85 MB", VoiceCatalog.segmentLabel("v2", 85))
        assertEquals("Full · 67 MB", VoiceCatalog.sizeLabel(false, 67))
        assertEquals("Compact · 21 MB", VoiceCatalog.sizeLabel(true, 21))
        assertEquals("Download · 21 MB", VoiceCatalog.downloadLabel(21))
    }

    @Test
    fun retiredTinyAvaIsNotOfferedAndSavedChoicesResolveToMana() {
        assertTrue(VoiceCatalog.ALL.none { it.id == "tiny-ava" || it.modelFile == "tiny-ava-parisa.onnx" })
        assertEquals("tiny-ava-v2", VoiceCatalog.resolvePackId("tiny-ava"))
        assertEquals("tiny-ava-v2", VoiceCatalog.byId("tiny-ava")!!.id)
        val ava = VoiceCatalog.packsFor(VoiceFamily.TINY_AVA)
        assertEquals(listOf("Mana"), ava.single { it.downloadable }.speakers)
        val profiles = ava.filter { it.basePackId != null }
        assertEquals(setOf("Parisa", "Dariush · Fast"), profiles.map { it.variant }.toSet())
        assertTrue(ReadingVoices.available("fa", profiles, emptySet()).isEmpty())
        for (profile in profiles) {
            assertEquals("tiny-ava-v2", profile.basePackId)
            assertEquals("Tiny Ava v2 · ${profile.variant}", ReadingVoices.label(profile, 0))
            assertEquals(listOf(profile), ReadingVoices.available("fa", profiles, setOf(profile.id)))
            assertFalse(VoiceCatalog.segmentLabel(profile.variant, profile.sizeMb).contains("0 MB"))
        }
        assertTrue("tiny-ava" in VoiceCatalog.RETIRED_DIRS)
    }

    @Test
    fun neuralDariushIsAPrivateStandalonePersianChoice() {
        val neural = requireNotNull(VoiceCatalog.byId("tiny-ava-v2-dariush-neural"))
        val fast = requireNotNull(VoiceCatalog.byId("tiny-ava-v2-dariush"))
        assertEquals(VoiceFamily.TINY_AVA, neural.family)
        assertEquals(null, neural.basePackId)
        assertEquals("dariush-neural.onnx", neural.modelFile)
        assertEquals(69, neural.sizeMb)
        assertEquals("Dariush · Neural", VoiceCatalog.segmentLabel(neural.variant, neural.sizeMb))
        assertFalse(neural.downloadable)
        assertFalse(neural.hasRecording)
        assertEquals("Tiny Ava v2 · Dariush · Neural", ReadingVoices.label(neural, 0))
        val catalog = listOf(fast, neural)
        val installed = catalog.map { it.id }.toSet()
        assertTrue(ReadingVoices.available("fa", catalog, emptySet()).isEmpty())
        assertTrue(ReadingVoices.available("en", catalog, installed).isEmpty())
        assertEquals(catalog, ReadingVoices.available("fa", catalog, installed))
        assertEquals(neural, ReadingVoices.assigned("fa", neural.id, catalog))
        assertEquals(SmartVoice.rank(fast), SmartVoice.rank(neural))
        assertEquals(SmartVoice.Choice.Use(neural), SmartVoice.pick("fa", catalog, neural, emptyMap(), true))
    }

    @Test
    fun manaAndPrivateDariushUseSeparateOfflineModels() {
        val mana = VoiceCatalog.byId("tiny-ava-v2")!!
        checkDornaModel(mana)
        assertEquals(VoiceFamily.TINY_AVA, mana.family)
        assertEquals("tiny-ava-v2.onnx", mana.modelFile)
        val dariush = VoiceCatalog.byId("pocket-v2-dariush")!!
        assertEquals(VoiceFamily.POCKET, dariush.family)
        assertEquals("dariush.onnx", dariush.modelFile)
        assertFalse(dariush.downloadable)
        assertFalse(dariush.hasRecording)
        assertFalse(mana.hasRecording)
        assertEquals("Tiny Ava v2 · Mana", ReadingVoices.label(mana, 0))
        assertEquals("Pocket v2 · Dariush", ReadingVoices.label(dariush, 0))
        val catalog = listOf(dariush, mana)
        assertEquals(listOf(mana), ReadingVoices.available("fa", catalog, emptySet()))
        val local = setOf(dariush.id, mana.id)
        assertEquals(catalog, ReadingVoices.available("fa", catalog, local))
        assertTrue(ReadingVoices.available("en", catalog, local).isEmpty())
        for (pack in catalog) assertEquals(pack, ReadingVoices.assigned("fa", pack.id, catalog))
    }

    @Test
    fun pocketV2Pack_hasExpectedFields() {
        val pocket = VoiceCatalog.byId("pocket-farsi-v2")!!
        assertEquals(VoiceFamily.POCKET, pocket.family)
        assertEquals("Pocket Farsi", pocket.displayName)
        assertEquals("v2", pocket.variant)
        assertEquals(setOf("fa"), pocket.languages())
        assertEquals(listOf("Voice A"), pocket.speakers)
        checkDornaModel(pocket)
        assertEquals("pocket-farsi-v2.onnx", pocket.modelFile)
        assertEquals(app.readly.R.raw.sample_pocket_farsi_v2, pocket.sampleRes)
    }

    @Test
    fun phononPack_isDownloadableEnglish() {
        val phonon = VoiceCatalog.byId("phonon-31m-en")!!
        assertEquals(VoiceFamily.PHONON, phonon.family)
        assertEquals("Phonon English", phonon.displayName)
        assertEquals("31m", phonon.variant)
        assertTrue(phonon.downloadable)
        assertEquals("phonon-31m-en.tar.bz2", phonon.archive)
        assertEquals(
            "https://huggingface.co/saostad/readly-voices/resolve/main/phonon-31m-en/phonon-31m-en.tar.bz2",
            phonon.url,
        )
        assertEquals(52_850_882L, phonon.sizeBytes)
        assertEquals(
            "a7afb1bb47bf99b233875795bacb43b9911c88f8c9e7e5f3f3692769df46dae0",
            phonon.sha256,
        )
        assertEquals("phonon-31m-en", phonon.topDir)
        assertEquals("model.q8.gguf", phonon.modelFile)
        assertEquals(VoiceCatalog.PHONON_VOICE_FILES.size, phonon.speakers.size)
        assertEquals(setOf("en"), phonon.languages())
        assertEquals(0, SmartVoice.rank(phonon))
        assertEquals("Phonon 31m", VoiceCatalog.shortName(phonon))
        assertEquals(app.readly.R.raw.sample_phonon_31m_en, phonon.sampleRes)
        assertEquals(
            VoiceCatalog.familyInfo(VoiceFamily.PHONON).title,
            "Phonon",
        )
    }

    @Test
    fun languages_piper_usesLangPrefix() {
        fun langs(id: String) = VoiceCatalog.byId(id)!!.languages()
        assertEquals(setOf("en"), langs("piper-en_US-lessac-medium"))
        assertEquals(setOf("en"), langs("piper-en_GB-alba-medium"))
        assertEquals(setOf("fa"), langs("piper-fa_IR-amir-medium"))
        assertEquals(setOf("fa"), langs("piper-fa-haaniye-low"))
        assertEquals(setOf("fa", "en"), langs("piper-fa_en-rezahedayatfar-ibrahimwalk-medium"))
        assertEquals(setOf("es"), langs("piper-es_ES-davefx-medium"))
        assertEquals(setOf("ar"), langs("piper-ar_JO-kareem-low"))
        assertEquals(setOf("ru"), langs("piper-ru_RU-dmitri-medium"))
    }

    private fun testPack(
        archive: String,
        archiveUrl: String? = null,
        fileUrl: String? = null,
    ) = VoicePack(
        id = "test-pack",
        displayName = "Test Pack",
        variant = "test",
        voiceName = null,
        family = VoiceFamily.PIPER,
        archive = archive,
        sizeBytes = 0L,
        sha256 = "unused",
        topDir = "test-pack",
        modelFile = "test.onnx",
        speakers = listOf("Default"),
        rtfNote = "test",
        sampleRes = 0,
        archiveUrl = archiveUrl,
        fileUrl = fileUrl,
    )
}
