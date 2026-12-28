package app.readly

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import app.readly.model.InstallStage
import app.readly.model.VoiceCatalog
import app.readly.model.VoiceFamily
import app.readly.model.VoiceFamilyInfo
import app.readly.model.VoiceGuide
import app.readly.model.VoiceModelStore
import app.readly.model.VoicePack
import app.readly.playback.ReaderService
import app.readly.playback.ReaderState
import app.readly.playback.ReaderStatus
import app.readly.tts.ReadlyTtsService
import app.readly.ui.ListSheet
import app.readly.ui.VoicePicker
import java.io.File
import java.io.IOException

/**
 * One card per [VoiceFamily]: pick a variant segment (and a Piper language and
 * voice), play its sample clip, download it or switch to it. A storage list at
 * the bottom shows what's installed. Downloads reuse the single app-wide
 * [InstallTask], so only one install runs at a time no matter which screen
 * started it.
 */
class VoicesActivity : Activity(), InstallTask.Listener {
    companion object {
        private const val LANGUAGE = "readingLanguage"
        private const val SYSTEM = "androidSpeech"

        private const val TRIAL_SPEAKER = "trialSpeaker"

        fun openLanguage(activity: Activity, lang: String, packId: String? = null, speaker: Int? = null) {
            val request = Intent(activity, VoicesActivity::class.java).putExtra(LANGUAGE, lang)
            if (packId != null && speaker != null) {
                request.putExtra(EXTRA_PRESELECT_PACK, packId).putExtra(TRIAL_SPEAKER, speaker)
            }
            activity.startActivity(request)
            activity.overridePendingTransition(R.anim.screen_slide_in, R.anim.screen_slide_out)
        }

        fun openSystem(activity: Activity) {
            activity.startActivity(Intent(activity, VoicesActivity::class.java).putExtra(SYSTEM, true))
            activity.overridePendingTransition(R.anim.screen_slide_in, R.anim.screen_slide_out)
        }

        /** Preselect extras from the Smart voice Ask notification. */
        const val EXTRA_PRESELECT_FAMILY = "preselectFamily"
        const val EXTRA_PRESELECT_LANG = "preselectLang"
        const val EXTRA_PRESELECT_VOICE = "preselectVoice"
        const val EXTRA_PRESELECT_PACK = "preselectPack"
    }

    private var picker: VoicePicker? = null
    private val systemOnly get() = intent.getBooleanExtra(SYSTEM, false)
    private lateinit var cardsBox: LinearLayout
    private lateinit var prefs: SharedPreferences
    private lateinit var systemSpinner: Spinner
    /** Pack id per system spinner row; null is the automatic entry. */
    private var systemRows: List<String?> = listOf(null)
    private val cards = mutableListOf<Card>()
    private lateinit var storageTotal: TextView
    private lateinit var storageRows: LinearLayout
    private lateinit var storageNote: TextView
    private val samples = SamplePlayer()
    private var playingPackId: String? = null
    private var sampleLoading = false
    private var task: InstallTask? = null

    /** Download/sample errors by pack id; each card shows its selected pack's error. */
    private val cardErrors = mutableMapOf<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lang = intent.getStringExtra(LANGUAGE)
        setContentView(if (lang == null) R.layout.activity_voices else R.layout.activity_language_voices)
        findViewById<ImageButton>(R.id.backButton).setOnClickListener { closeWithTransition() }
        prefs = getSharedPreferences(ReaderService.PREFS_NAME, MODE_PRIVATE)
        if (lang != null) {
            picker = VoicePicker(this, lang, ::startInstall, { task?.cancel() }, ::toggleSample) {
                samples.stop()
                playingPackId = null
                sampleLoading = false
            }
            return
        }
        cardsBox = findViewById(R.id.cardsContainer)
        if (systemOnly) {
            findViewById<TextView>(R.id.voiceTitle).setText(R.string.android_speech)
            findViewById<View>(R.id.voiceHelp).visibility = View.GONE
            addSystemSection()
            return
        }
        for (info in VoiceCatalog.FAMILIES) {
            val card = Card(info)
            cards.add(card)
            cardsBox.addView(card.root)
        }
        cardsBox.addView(
            TextView(this, null, 0, R.style.CardTitle).apply {
                text = getString(R.string.storage_title)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) }
            },
        )
        storageTotal = TextView(this, null, 0, R.style.Small)
        storageRows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        storageNote = TextView(this, null, 0, R.style.Small)
        cardsBox.addView(storageTotal)
        cardsBox.addView(storageRows)
        cardsBox.addView(storageNote)
        applyPreselect()
    }

    /** Honors the Smart voice Ask notification's preselect extras, if present. */
    private fun applyPreselect() {
        val packId = intent.getStringExtra(EXTRA_PRESELECT_PACK)
        val pack = packId?.let { VoiceCatalog.byId(it) }
        if (pack != null) {
            cardForPack(pack.id).selectPack(pack)
            return
        }
        val family = intent.getStringExtra(EXTRA_PRESELECT_FAMILY)?.let {
            try {
                VoiceFamily.valueOf(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: return
        val card = cards.firstOrNull { it.info.family == family } ?: return
        if (family == VoiceFamily.PIPER) {
            intent.getStringExtra(EXTRA_PRESELECT_LANG)?.let { lang ->
                if (lang in VoiceCatalog.piperLangs()) card.piperLang = lang
            }
            intent.getStringExtra(EXTRA_PRESELECT_VOICE)?.let { voice ->
                val lang = card.piperLang ?: return@let
                if (voice in VoiceCatalog.piperVoices(lang)) card.piperVoice = voice
            }
            card.rebuildPickerChips()
            card.selectedPackId = card.chipPacks().firstOrNull()?.id ?: card.selectedPackId
            // Rebuilds re-check the quality and size segments for the new selection.
            card.rebuildSegments()
            card.rebuildSizeGroup()
        }
        card.update()
    }

    override fun onResume() {
        super.onResume()
        if (systemOnly) { refreshSystemSection(); return }
        val running = (application as ReadlyApp).installTask
        if (running != null && !running.isDone) {
            task = running
            running.listener = this
        } else {
            task = null
        }
        refresh()
        task?.let { updateProgress(it.lastStage, it.lastDoneBytes, it.lastTotalBytes) }
        // A chip in Now Playing opens a trial. Only the sheet's Use button commits it.
        if (intent.hasExtra(TRIAL_SPEAKER)) {
            val speaker = intent.getIntExtra(TRIAL_SPEAKER, -1)
            intent.removeExtra(TRIAL_SPEAKER)
            val pack = intent.getStringExtra(EXTRA_PRESELECT_PACK)?.let(VoiceCatalog::byId)
            if (pack != null && speaker in pack.speakers.indices) picker?.show(pack, speaker)
        }
    }

    override fun onPause() {
        task?.let { if (it.listener === this) it.listener = null }
        super.onPause()
    }

    override fun onStop() {
        picker?.close()
        samples.release()
        playingPackId = null
        sampleLoading = false
        super.onStop()
    }

    override fun onDestroy() {
        samples.release()
        task?.let { if (it.listener === this) it.listener = null }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        super.onBackPressed()
        overridePendingTransition(R.anim.screen_close_in, R.anim.screen_close_out)
    }

    private fun closeWithTransition() {
        finish()
        overridePendingTransition(R.anim.screen_close_in, R.anim.screen_close_out)
    }

    private fun voicesDir(): File = File(noBackupFilesDir, "voices")

    private fun isInstalled(pack: VoicePack): Boolean =
        VoiceModelStore(pack, voicesDir(), VoiceModelStore::httpUrlOpener).isInstalled()

    private fun cardForPack(id: String): Card {
        val family = VoiceCatalog.byId(id)?.family ?: return cards.first()
        return cards.first { it.info.family == family }
    }

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------------
    // Family cards
    // ------------------------------------------------------------------

    private inner class Card(val info: VoiceFamilyInfo) {
        /** Piper language; default is the active pack's, else the most recently picked. */
        var piperLang: String? =
            if (info.family == VoiceFamily.PIPER) defaultPiperLang() else null

        /** Default voice: the default pack's voice within [piperLang]. */
        var piperVoice: String? = piperLang?.let { defaultIn(langPacks(it)).voiceName }

        /** Default: see [defaultIn]. */
        var selectedPackId: String =
            defaultIn(chipPacks()).id

        val root: LinearLayout = LinearLayout(this@VoicesActivity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_background)
            val p = dp(16)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        val badge: TextView = TextView(this@VoicesActivity).apply {
            setText(R.string.in_use_badge_caps)
            setTextColor(getColor(R.color.ok))
            setBackgroundResource(R.drawable.badge_background)
            textSize = 10.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            val h = dp(8)
            val v = dp(4)
            setPadding(h, v, h, v)
            visibility = View.GONE
        }
        val chips: RadioGroup = RadioGroup(this@VoicesActivity).apply {
            orientation = RadioGroup.HORIZONTAL
            setBackgroundResource(R.drawable.segmented_track)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(if (info.family == VoiceFamily.PIPER) 4 else 10)
                bottomMargin = dp(8)
            }
        }
        /** Piper-only captions and Size control; never added for other families. */
        val qualityCaption = TextView(this@VoicesActivity, null, 0, R.style.Small).apply {
            setText(R.string.quality_label)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val sizeCaption = TextView(this@VoicesActivity, null, 0, R.style.Small).apply {
            setText(R.string.size_label)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        val sizeGroup: RadioGroup = RadioGroup(this@VoicesActivity).apply {
            orientation = RadioGroup.HORIZONTAL
            setBackgroundResource(R.drawable.segmented_track)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(8)
            }
        }
        var langChip: Button? = null
        var voiceChip: Button? = null
        val statusText = TextView(this@VoicesActivity, null, 0, R.style.Small)
        val sampleButton = Button(this@VoicesActivity, null, 0, R.style.Btn_Ghost).apply {
            setText(R.string.sample_button)
            setOnClickListener {
                VoiceCatalog.byId(selectedPackId)?.let { toggleSample(it) }
            }
        }
        val mainButton = Button(this@VoicesActivity, null, 0, R.style.Btn_Primary).apply {
            setOnClickListener { onMainButton() }
        }
        val noteText = TextView(this@VoicesActivity, null, 0, R.style.Small).apply {
            setText(R.string.another_downloading_note)
            visibility = View.GONE
        }
        val progressBar = ProgressBar(
            this@VoicesActivity, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(4),
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(6)
            }
            progressDrawable = getDrawable(R.drawable.seekbar_progress)
            max = 100
            visibility = View.GONE
        }
        val progressLabel = TextView(this@VoicesActivity, null, 0, R.style.Small).apply {
            visibility = View.GONE
        }
        val errorText = TextView(this@VoicesActivity).apply {
            setTextColor(getColor(R.color.error))
            visibility = View.GONE
        }

        init {
            val titleRow = LinearLayout(this@VoicesActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val title = TextView(this@VoicesActivity, null, 0, R.style.CardTitle).apply {
                text = info.title
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleRow.addView(title)
            titleRow.addView(badge)
            root.addView(titleRow)
            root.addView(
                TextView(this@VoicesActivity, null, 0, R.style.Small).apply { text = info.tagline },
            )
            if (info.family == VoiceFamily.PIPER) {
                root.addView(
                    LinearLayout(this@VoicesActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(8) }
                        langChip = Button(this@VoicesActivity, null, 0, R.style.Chip).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                0,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                1f,
                            )
                            setCompoundDrawablesWithIntrinsicBounds(
                                R.drawable.ic_globe,
                                0,
                                R.drawable.ic_chevron_down,
                                0,
                            )
                            compoundDrawablePadding = dp(6)
                            setOnClickListener { pickLanguage() }
                        }
                        addView(langChip)
                        voiceChip = Button(this@VoicesActivity, null, 0, R.style.Chip).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                0,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                1f,
                            ).apply { leftMargin = dp(8) }
                            setCompoundDrawablesWithIntrinsicBounds(
                                0,
                                0,
                                R.drawable.ic_chevron_down,
                                0,
                            )
                            compoundDrawablePadding = dp(6)
                            setOnClickListener { pickVoice() }
                        }
                        addView(voiceChip)
                    },
                )
                rebuildPickerChips()
                root.addView(qualityCaption)
            }
            root.addView(chips)
            if (info.family == VoiceFamily.PIPER) {
                root.addView(sizeCaption)
                root.addView(sizeGroup)
            }
            root.addView(statusText)
            val actionRow = LinearLayout(this@VoicesActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) }
            }
            val sampleParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            sampleButton.layoutParams = sampleParams
            actionRow.addView(sampleButton)
            val mainParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1.3f,
            ).apply { leftMargin = dp(8) }
            mainButton.layoutParams = mainParams
            actionRow.addView(mainButton)
            root.addView(actionRow)
            root.addView(noteText)
            root.addView(progressBar)
            root.addView(progressLabel)
            root.addView(errorText)
            rebuildSegments()
            rebuildSizeGroup()
        }

        /**
         * Packs behind this card's pickers: the family, or the selected Piper
         * voice (its qualities feed the Quality segments, its builds the Size
         * control).
         */
        fun chipPacks(): List<VoicePack> {
            val packs = VoiceCatalog.packsFor(info.family).filter {
                (it.downloadable && VoiceModelStore.profileReady(voicesDir(), it)) || isInstalled(it)
            }
            return if (info.family == VoiceFamily.PIPER) {
                packs.filter { it.lang == piperLang && it.voiceName == piperVoice }
            } else {
                packs
            }
        }

        /** Repaints the language/voice picker chips from the current selection. */
        fun rebuildPickerChips() {
            val lang = piperLang ?: return
            langChip?.text = VoiceCatalog.langChipLabel(lang)
            voiceChip?.text = piperVoice?.let { VoiceCatalog.voiceChipLabel(it) }
        }

        /** Opens the language list sheet (with search, the list is long). */
        private fun pickLanguage() {
            val langs = VoiceCatalog.piperLangs()
            ListSheet(
                this@VoicesActivity,
                getString(R.string.lang_sheet_title),
                langs.map { VoiceCatalog.langDisplay(it) },
                langs.indexOf(piperLang).coerceAtLeast(0),
                withSearch = true,
            ) { position ->
                val lang = langs[position]
                if (lang == piperLang) return@ListSheet
                piperLang = lang
                prefs.edit().putString(ReaderService.KEY_PIPER_LANG, lang).apply()
                piperVoice = defaultIn(langPacks(lang)).voiceName
                selectedPackId = defaultIn(chipPacks()).id
                rebuildPickerChips()
                rebuildSegments()
                rebuildSizeGroup()
                update()
            }.show()
        }

        /** Opens the voice list sheet; a newly picked voice introduces itself. */
        private fun pickVoice() {
            val lang = piperLang ?: return
            val voices = VoiceCatalog.piperVoices(lang)
            ListSheet(
                this@VoicesActivity,
                getString(R.string.voice_sheet_title),
                voices,
                voices.indexOf(piperVoice).coerceAtLeast(0),
                withSearch = false,
            ) { position ->
                val voice = voices[position]
                if (voice == piperVoice) return@ListSheet
                piperVoice = voice
                if (chipPacks().none { it.id == selectedPackId }) {
                    selectedPackId = defaultIn(chipPacks()).id
                }
                rebuildPickerChips()
                rebuildSegments()
                rebuildSizeGroup()
                update()
                // A newly picked voice introduces itself, unless that would talk
                // over the reader.
                if (ReaderState.snapshot.status == ReaderStatus.READING) {
                    Toast.makeText(
                        this@VoicesActivity,
                        R.string.preview_busy,
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    VoiceCatalog.byId(selectedPackId)?.let { toggleSample(it) }
                }
            }.show()
        }

        /** One segment in a picker group: equal weight, no radio dot. */
        private fun makeSegment(tag: String, text: String): RadioButton =
            RadioButton(this@VoicesActivity, null, 0, R.style.Segment).apply {
                id = View.generateViewId()
                this.tag = tag
                this.text = text
                buttonDrawable = null
                layoutParams = RadioGroup.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }

        /**
         * Rebuilds the segments: one per pack for other families, or the Piper
         * Quality segments (bare quality names, no sizes). The current selection
         * is re-checked.
         */
        fun rebuildSegments() {
            chips.setOnCheckedChangeListener(null)
            chips.removeAllViews()
            if (info.family == VoiceFamily.PIPER) {
                val current = currentQuality()
                for (quality in piperQualities()) {
                    val chip = makeSegment(quality, quality)
                    chips.addView(chip)
                    if (quality == current) chips.check(chip.id)
                }
                chips.setOnCheckedChangeListener { group, checkedId ->
                    val quality = group.findViewById<RadioButton>(checkedId)?.tag as? String
                        ?: return@setOnCheckedChangeListener
                    selectQuality(quality)
                }
                return
            }
            for (pack in chipPacks()) {
                val chip = makeSegment(
                    pack.id,
                    VoiceCatalog.segmentLabel(pack.variant, pack.sizeMb),
                )
                chips.addView(chip)
                if (pack.id == selectedPackId) chips.check(chip.id)
            }
            chips.setOnCheckedChangeListener { group, checkedId ->
                val id = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
                selectedPackId = id
                update()
            }
        }

        /**
         * Rebuilds the Piper Size control for the selected quality. Visible only
         * when a compact build exists for it; the Full build is always there
         * when Compact is (verified over the catalog), anything else falls back
         * to whatever build exists. No-op for other families.
         */
        fun rebuildSizeGroup() {
            if (info.family != VoiceFamily.PIPER) return
            val quality = currentQuality()
            val packs = chipPacks().filter { VoiceCatalog.baseQuality(it.variant) == quality }
            val full = packs.find { !VoiceCatalog.isCompactVariant(it.variant) }
            val compact = packs.find { VoiceCatalog.isCompactVariant(it.variant) }
            val visible = compact != null
            sizeCaption.visibility = if (visible) View.VISIBLE else View.GONE
            sizeGroup.visibility = if (visible) View.VISIBLE else View.GONE
            if (!visible) return
            sizeGroup.setOnCheckedChangeListener(null)
            sizeGroup.removeAllViews()
            for (pack in listOfNotNull(full, compact)) {
                val chip = makeSegment(
                    pack.id,
                    VoiceCatalog.sizeLabel(VoiceCatalog.isCompactVariant(pack.variant), pack.sizeMb),
                )
                sizeGroup.addView(chip)
                if (pack.id == selectedPackId) sizeGroup.check(chip.id)
            }
            sizeGroup.setOnCheckedChangeListener { group, checkedId ->
                val id = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
                selectedPackId = id
                update()
            }
        }

        /** Base qualities the selected Piper voice ships, in canonical order. */
        private fun piperQualities(): List<String> {
            val packs = chipPacks()
            return VoiceCatalog.PIPER_QUALITY_ORDER.filter { quality ->
                packs.any { VoiceCatalog.baseQuality(it.variant) == quality }
            }
        }

        private fun currentQuality(): String =
            VoiceCatalog.baseQuality(VoiceCatalog.byId(selectedPackId)?.variant ?: "")

        /** Picks [quality], keeping the Full/Compact build when it exists. */
        private fun selectQuality(quality: String) {
            val packs = chipPacks().filter { VoiceCatalog.baseQuality(it.variant) == quality }
            if (packs.isEmpty()) return
            val keepCompact = VoiceCatalog.byId(selectedPackId)
                ?.let { VoiceCatalog.isCompactVariant(it.variant) } == true
            selectedPackId = (
                packs.find { VoiceCatalog.isCompactVariant(it.variant) == keepCompact }
                    ?: packs.find { !VoiceCatalog.isCompactVariant(it.variant) }
                    ?: packs.first()
                ).id
            rebuildSizeGroup()
            update()
        }

        /** Switches this card's selection to [pack] (and the Piper language/voice if needed). */
        fun selectPack(pack: VoicePack) {
            if (pack.family != info.family) return
            if (info.family == VoiceFamily.PIPER &&
                (pack.lang != piperLang || pack.voiceName != piperVoice)
            ) {
                piperLang = pack.lang
                piperVoice = pack.voiceName
                rebuildPickerChips()
            }
            selectedPackId = pack.id
            rebuildSegments()
            rebuildSizeGroup()
            update()
        }

        fun setProgress(stage: InstallStage, bytesDone: Long, bytesTotal: Long) {
            progressBar.progress =
                if (bytesTotal > 0) (bytesDone * 100 / bytesTotal).toInt().coerceIn(0, 100) else 0
            // Names the pack: the card may be showing a different version.
            val pack = VoiceCatalog.byId(task?.packId ?: selectedPackId) ?: return
            progressLabel.text = when (stage) {
                InstallStage.DOWNLOADING ->
                    getString(
                        R.string.downloading_pack_format,
                        VoiceCatalog.shortName(pack),
                        bytesDone / 1_000_000,
                        pack.sizeMb,
                    )
                InstallStage.VERIFYING -> getString(R.string.verifying_label)
            }
        }

        /**
         * Puts the check mark on the segments that hold a voice in use, so the
         * highlighted segment (being viewed) and the one in use stay distinct.
         */
        private fun markSegments(usedIds: Set<String>) {
            val packs = chipPacks()
            fun mark(group: RadioGroup, label: (String) -> String, used: (String) -> Boolean) {
                for (i in 0 until group.childCount) {
                    val segment = group.getChildAt(i) as RadioButton
                    val tag = segment.tag as String
                    segment.text = VoiceCatalog.markInUse(label(tag), used(tag))
                }
            }
            fun byTag(id: String) = packs.first { it.id == id }
            if (info.family == VoiceFamily.PIPER) {
                mark(chips, { it }) { quality ->
                    packs.any { it.id in usedIds && VoiceCatalog.baseQuality(it.variant) == quality }
                }
                // Hidden: its segments may still belong to the previous voice.
                if (sizeGroup.visibility != View.VISIBLE) return
                mark(
                    sizeGroup,
                    { id ->
                        val pack = byTag(id)
                        VoiceCatalog.sizeLabel(VoiceCatalog.isCompactVariant(pack.variant), pack.sizeMb)
                    },
                ) { it in usedIds }
            } else {
                mark(
                    chips,
                    { id -> byTag(id).let { VoiceCatalog.segmentLabel(it.variant, it.sizeMb) } },
                ) { it in usedIds }
            }
        }

        /** Repaints this card from installed/active/installing state. Selection is kept. */
        fun update() {
            val activeId = ReaderService.activePackId(this@VoicesActivity)
            val active = VoiceCatalog.byId(activeId)
            val running = (application as ReadlyApp).installTask
            val runningId = if (running != null && !running.isDone) running.packId else null
            val pack = VoiceCatalog.byId(selectedPackId) ?: return
            val installed = isInstalled(pack)
            val inUse = installed && pack.id == activeId
            val langUse = if (installed && !inUse) {
                langAssignment(pack)?.let { ReaderService.langName(it) }
            } else {
                null
            }
            val mainHere = active != null && active.family == info.family && isInstalled(active)
            val langsHere = assignedLanguages().mapNotNull { bucket ->
                ReaderService.packIdForLang(this@VoicesActivity, bucket)
                    ?.let { VoiceCatalog.byId(it) }
                    ?.takeIf { it.family == info.family && isInstalled(it) }
                    ?.let { bucket to it }
            }
            val langHereName =
                if (mainHere) null else langsHere.firstOrNull()?.let { ReaderService.langName(it.first) }
            val usedHere = (listOfNotNull(active.takeIf { mainHere }) + langsHere.map { it.second })
                .distinctBy { it.id }
            markSegments(usedHere.map { it.id }.toSet())
            root.setBackgroundResource(
                if (mainHere) R.drawable.card_active_background else R.drawable.card_background,
            )
            when {
                mainHere -> {
                    badge.setText(R.string.in_use_badge_caps)
                    badge.visibility = View.VISIBLE
                }
                langHereName != null -> {
                    badge.text = getString(R.string.in_use_for_format, langHereName)
                    badge.visibility = View.VISIBLE
                }
                else -> badge.visibility = View.GONE
            }
            val state = when {
                inUse -> getString(R.string.status_in_use)
                langUse != null -> getString(R.string.in_use_for_format, langUse)
                installed -> getString(R.string.status_downloaded)
                else -> getString(R.string.status_not_downloaded)
            }
            statusText.text = listOfNotNull(
                "${VoiceCatalog.shortName(pack)} · $state",
                if ("fa" in pack.languages()) {
                    VoiceGuide.forPack(pack, ReaderService.speakerIdFor(this@VoicesActivity, pack.id)).summary
                } else {
                    listOfNotNull(pack.about, pack.rtfNote).joinToString(" · ")
                },
                // The card's badge is about this voice, not the one being viewed.
                usedHere.takeIf { used -> used.isNotEmpty() && used.none { it.id == pack.id } }
                    ?.joinToString { VoiceCatalog.shortName(it) }
                    ?.let { getString(R.string.family_in_use_format, it) },
            ).joinToString("\n")
            sampleButton.visibility = if (pack.hasRecording) View.VISIBLE else View.GONE
            sampleButton.setText(
                when {
                    playingPackId != pack.id -> R.string.sample_button
                    sampleLoading -> R.string.sample_loading
                    else -> R.string.stop_sample_button
                },
            )
            when {
                runningId == pack.id -> {
                    mainButton.setText(R.string.cancel_button)
                    mainButton.isEnabled = true
                }
                inUse -> {
                    mainButton.setText(R.string.in_use_badge)
                    mainButton.isEnabled = false
                }
                langUse != null -> {
                    mainButton.text = getString(R.string.in_use_for_format, langUse)
                    mainButton.isEnabled = false
                }
                installed -> {
                    mainButton.setText(R.string.use_button)
                    mainButton.isEnabled = true
                }
                !pack.downloadable -> {
                    mainButton.setText(R.string.not_downloadable_button)
                    mainButton.isEnabled = false
                }
                else -> {
                    mainButton.text = VoiceCatalog.downloadLabel(pack.sizeMb)
                    mainButton.isEnabled = runningId == null
                }
            }
            if (!installed && !pack.downloadable) {
                noteText.setText(R.string.not_downloadable_note)
                noteText.visibility = View.VISIBLE
            } else {
                noteText.setText(R.string.another_downloading_note)
                noteText.visibility =
                    if (!installed && runningId != null && runningId != pack.id) View.VISIBLE else View.GONE
            }
            val runningHere =
                runningId != null && VoiceCatalog.byId(runningId)?.family == info.family
            progressBar.visibility = if (runningHere) View.VISIBLE else View.GONE
            progressLabel.visibility = if (runningHere) View.VISIBLE else View.GONE
            val error = cardErrors[pack.id]
            if (error != null) {
                errorText.text = error
                errorText.visibility = View.VISIBLE
            } else {
                errorText.visibility = View.GONE
            }
        }

        private fun onMainButton() {
            val pack = VoiceCatalog.byId(selectedPackId) ?: return
            val running = (application as ReadlyApp).installTask
            val runningId = if (running != null && !running.isDone) running.packId else null
            val activeId = ReaderService.activePackId(this@VoicesActivity)
            when {
                runningId == pack.id -> task?.cancel()
                isInstalled(pack) && pack.id != activeId -> usePack(pack)
                !isInstalled(pack) -> startInstall(pack)
            }
        }
    }

    /** Default Piper language: the active pack's, else the most recently picked. */
    private fun defaultPiperLang(): String {
        val active = VoiceCatalog.byId(ReaderService.activePackId(this))
        if (active?.family == VoiceFamily.PIPER && active.lang != null) return active.lang
        val recent = prefs.getString(ReaderService.KEY_PIPER_LANG, null)
        if (recent != null && recent in VoiceCatalog.piperLangs()) return recent
        return VoiceCatalog.piperLangs().first()
    }

    private fun langPacks(lang: String): List<VoicePack> =
        VoiceCatalog.packsFor(VoiceFamily.PIPER).filter { it.lang == lang }

    /**
     * Default selection within [packs]: the active pack if present, else one in use
     * for a language, else the first downloaded pack, else the first pack.
     */
    private fun defaultIn(packs: List<VoicePack>): VoicePack {
        val activeId = ReaderService.activePackId(this)
        packs.find { it.id == activeId }?.let { return it }
        packs.find { langAssignment(it) != null && isInstalled(it) }?.let { return it }
        packs.firstOrNull { isInstalled(it) }?.let { return it }
        return packs.first()
    }

    /** Re-reads installed/active/installing state from disk and repaints every card. */
    private fun refresh() {
        picker?.let {
            it.refresh()
            it.recordingState(playingPackId, sampleLoading)
            task?.let { running -> updateProgress(running.lastStage, running.lastDoneBytes, running.lastTotalBytes) }
            return
        }
        for (card in cards) card.update()
        refreshStorage()
    }

    // ------------------------------------------------------------------
    // System voice (the phone's text-to-speech engine)
    // ------------------------------------------------------------------

    private fun addSystemSection() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_background)
            val p = dp(16)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(
            TextView(this, null, 0, R.style.CardTitle).apply {
                text = getString(R.string.system_voice_title)
            },
        )
        card.addView(
            TextView(this, null, 0, R.style.Small).apply {
                text = getString(R.string.system_voice_help)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(8)
                }
            },
        )
        card.addView(TextView(this, null, 0, R.style.Small).apply {
            text = PhoneVoiceSettings.status(this@VoicesActivity).text
        })
        systemSpinner = Spinner(this)
        systemSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>,
                view: View?,
                position: Int,
                id: Long,
            ) {
                // Programmatic rebuilds below re-fire with the stored value; only a
                // real change writes.
                val picked = systemRows.getOrNull(position)
                if (picked != ReadlyTtsService.systemPackId(this@VoicesActivity)) {
                    val edit = prefs.edit()
                    if (picked == null) {
                        edit.remove(ReadlyTtsService.KEY_SYSTEM_PACK)
                    } else {
                        edit.putString(ReadlyTtsService.KEY_SYSTEM_PACK, picked)
                    }
                    edit.apply()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        card.addView(systemSpinner)
        card.addView(
            TextView(this, null, 0, R.style.Small).apply {
                text = getString(R.string.system_voice_automatic_help)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) }
            },
        )
        card.addView(
            Button(this, null, 0, R.style.Btn_Ghost).apply {
                text = getString(R.string.system_voice_settings_button)
                setOnClickListener { openTtsSettings() }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            },
        )
        cardsBox.addView(card)
        refreshSystemSection()
    }

    /** Rebuilds the system spinner from the installed packs, keeping the setting. */
    private fun refreshSystemSection() {
        val installed = VoiceCatalog.ALL.filter { isInstalled(it) }
        systemRows = listOf(null) + installed.map { it.id }
        val items = listOf(getString(R.string.system_voice_automatic)) +
            installed.map { VoiceCatalog.shortName(it) }
        systemSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            items,
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        systemSpinner.setSelection(
            systemRows.indexOf(ReadlyTtsService.systemPackId(this)).coerceAtLeast(0),
        )
    }

    private fun openTtsSettings() {
        val status = PhoneVoiceSettings.status(this)
        PhoneVoiceSettings.open(this, if (status.isOurs) null else getString(R.string.phone_voice_toast),
            getString(R.string.phone_voice_fallback_toast))
    }

    private fun refreshStorage() {
        val activeId = ReaderService.activePackId(this)
        val installed = VoiceCatalog.ALL.filter { isInstalled(it) }
        storageTotal.text =
            getString(R.string.storage_total_format, installed.sumOf { it.sizeMb })
        storageRows.removeAllViews()
        for (pack in installed) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            row.addView(
                TextView(this, null, 0, R.style.Small).apply {
                    text = "${VoiceCatalog.shortName(pack)} · ${pack.sizeMb} MB"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            val langUse = langAssignment(pack)
            if (pack.id == activeId || installed.any { it.profileId == pack.id }) {
                row.addView(
                    TextView(this, null, 0, R.style.Small).apply {
                        setText(R.string.storage_in_use)
                    },
                )
            } else if (langUse != null) {
                row.addView(
                    TextView(this, null, 0, R.style.Small).apply {
                        text = getString(
                            R.string.storage_in_use_for_format,
                            ReaderService.langName(langUse),
                        )
                    },
                )
            } else {
                row.addView(
                    Button(this, null, 0, R.style.Btn_TextError).apply {
                        setText(R.string.delete_button)
                        setOnClickListener { confirmDelete(pack) }
                    },
                )
            }
            storageRows.addView(row)
        }
        when {
            installed.isEmpty() -> {
                storageNote.setText(R.string.storage_empty)
                storageNote.visibility = View.VISIBLE
            }
            installed.none { it.id != activeId && langAssignment(it) == null } -> {
                storageNote.setText(R.string.storage_only_active)
                storageNote.visibility = View.VISIBLE
            }
            else -> storageNote.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------
    // Sample clips
    // ------------------------------------------------------------------

    private fun toggleSample(pack: VoicePack) {
        if (playingPackId == pack.id) {
            samples.stop()
            playingPackId = null
            sampleLoading = false
            refresh()
            return
        }
        cardErrors.remove(pack.id)
        val url = pack.sampleUrl
        val reason = if (url != null) {
            samples.playUrl(
                url,
                onPrepared = {
                    sampleLoading = false
                    refresh()
                },
                onDone = {
                    playingPackId = null
                    sampleLoading = false
                    refresh()
                },
                onAsyncError = { asyncReason ->
                    playingPackId = null
                    sampleLoading = false
                    sampleError(pack, asyncReason)
                },
            )
        } else {
            samples.play(
                this,
                pack.sampleRes,
                onDone = {
                    playingPackId = null
                    refresh()
                },
                onAsyncError = { asyncReason ->
                    playingPackId = null
                    sampleError(pack, asyncReason)
                },
            )
        }
        if (reason != null) {
            sampleError(pack, reason)
        } else {
            // play()/playUrl() stop any previous clip first, so this one is now the only one.
            playingPackId = pack.id
            sampleLoading = url != null
        }
        refresh()
    }

    private fun sampleError(pack: VoicePack, reason: String) {
        val message = getString(R.string.sample_error_format, reason)
        Log.e("Readly", "$message (${pack.id})")
        picker?.let { it.close(); it.setError(message); return }
        cardErrors[pack.id] = message
        cardForPack(pack.id).selectPack(pack)
        refresh()
    }

    // ------------------------------------------------------------------
    // Install (shares the single app-wide InstallTask with the setup screen)
    // ------------------------------------------------------------------

    private fun startInstall(pack: VoicePack) {
        val app = application as ReadlyApp
        if (app.installTask?.isDone == false) return
        cardErrors.remove(pack.id)
        val store = VoiceModelStore(pack, voicesDir(), VoiceModelStore::httpUrlOpener)
        val newTask = InstallTask(store) { finished ->
            if (app.installTask === finished) app.installTask = null
        }
        task = newTask
        newTask.listener = this
        app.installTask = newTask
        refresh()
        updateProgress(InstallStage.DOWNLOADING, 0, pack.sizeBytes)
        app.ioExecutor.execute { newTask.run() }
    }

    override fun onProgress(stage: InstallStage, bytesDone: Long, bytesTotal: Long) {
        updateProgress(stage, bytesDone, bytesTotal)
    }

    private fun updateProgress(stage: InstallStage, bytesDone: Long, bytesTotal: Long) {
        val id = task?.packId ?: return
        picker?.let { it.setProgress(requireNotNull(VoiceCatalog.byId(id)), stage, bytesDone, bytesTotal); return }
        cardForPack(id).setProgress(stage, bytesDone, bytesTotal)
    }

    override fun onDone() {
        val id = task?.packId
        task = null
        picker?.let { screen ->
            screen.refresh()
            if (!isFinishing && !isDestroyed) id?.let(VoiceCatalog::byId)?.let { screen.show(it) }
            return
        }
        if (id != null) {
            Log.i("Readly", "Voice install complete ($id)")
            cardErrors.remove(id)
            VoiceCatalog.byId(id)?.let { cardForPack(it.id).selectPack(it) }
        }
        refresh()
        if (id != null && !isFinishing && !isDestroyed) {
            val pack = VoiceCatalog.byId(id) ?: return
            AlertDialog.Builder(this)
                .setMessage(getString(R.string.use_now_format, pack.displayName))
                .setPositiveButton(android.R.string.yes) { _, _ -> usePack(pack) }
                .setNegativeButton(android.R.string.no, null)
                .show()
        }
    }

    override fun onCancelled() {
        Log.i("Readly", "Voice install cancelled by user")
        task = null
        refresh()
    }

    override fun onError(e: Exception) {
        val id = task?.packId
        task = null
        val message = getString(
            R.string.error_format,
            e.javaClass.name,
            e.message ?: "(no details)",
        )
        Log.e("Readly", "Voice download failed for $id", e)
        picker?.let {
            it.setError(getString(R.string.voice_download_failed))
            it.refresh()
            return
        }
        if (id != null) {
            cardErrors[id] = message
            VoiceCatalog.byId(id)?.let { cardForPack(it.id).selectPack(it) }
        }
        refresh()
    }

    // ------------------------------------------------------------------
    // Switch + delete
    // ------------------------------------------------------------------

    private fun assignedLanguages() = prefs.all.keys
        .filter { it.startsWith(ReaderService.langPackKey("")) }
        .map { it.removePrefix(ReaderService.langPackKey("")) }

    /** Protect every per-language choice in storage, including bilingual packs. */
    private fun langAssignment(pack: VoicePack): String? {
        if (pack.id == ReaderService.activePackId(this)) return null
        return pack.languages().firstOrNull { ReaderService.packIdForLang(this, it) == pack.id }
    }

    private fun usePack(pack: VoicePack) {
        val bucket = ReaderService.bucketForPack(pack)
        if (bucket != null) {
            ReaderService.setPackIdForLang(this, bucket, pack.id)
            Toast.makeText(
                this,
                getString(
                    R.string.use_lang_voice_toast_format,
                    ReaderService.langName(bucket),
                    pack.displayName,
                ),
                Toast.LENGTH_LONG,
            ).show()
        } else {
            val edit = prefs.edit().putString(ReaderService.KEY_ACTIVE_PACK, pack.id)
            if ("en" in pack.languages()) edit.remove(ReaderService.langPackKey("en"))
            edit.apply()
            ReaderService.preload(this)
            Toast.makeText(
                this,
                getString(R.string.use_voice_toast_format, pack.displayName),
                Toast.LENGTH_LONG,
            ).show()
        }
        refresh()
    }

    private fun confirmDelete(pack: VoicePack) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.delete_pack_confirm_format, pack.displayName, pack.sizeMb))
            .setPositiveButton(R.string.delete_button) { _, _ -> deletePack(pack) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deletePack(pack: VoicePack) {
        cardErrors.remove(pack.id)
        // Safe on Linux: files a still-loaded engine has open or mmap'd stay valid
        // until it closes them. The preload on switch closes the old engine anyway,
        // and the in-use pack has no Delete button at all.
        try {
            VoiceModelStore(pack, voicesDir(), VoiceModelStore::httpUrlOpener).delete()
            if (File(voicesDir(), pack.topDir).exists()) {
                throw IOException("files could not be removed")
            }
        } catch (e: Exception) {
            val message = getString(
                R.string.delete_error_format,
                pack.displayName,
                e.javaClass.name,
                e.message ?: "(no details)",
            )
            Log.e("Readly", message, e)
            cardErrors[pack.id] = message
            cardForPack(pack.id).selectPack(pack)
        }
        refresh()
    }
}
