package app.readly.ui

import android.app.Activity
import android.app.Dialog
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.readly.R
import app.readly.SettingsActivity
import app.readly.VoicesActivity
import app.readly.model.InstallStage
import app.readly.model.ReadingVoices
import app.readly.model.VoiceCatalog
import app.readly.model.VoiceGuide
import app.readly.model.VoiceModelStore
import app.readly.model.VoicePack
import app.readly.playback.ReaderService
import app.readly.playback.ReaderState
import app.readly.playback.ReaderStatus
import java.io.File

/** One language at a time. Browsing and trying speakers never writes a voice preference. */
class VoicePicker(
    private val activity: Activity,
    val language: String,
    private val download: (VoicePack) -> Unit,
    private val cancel: () -> Unit,
    private val recording: (VoicePack) -> Unit,
    private val stopRecording: () -> Unit,
) {
    companion object {
        private fun installed(activity: Activity): List<VoicePack> {
            val ids = VoiceModelStore.installedIds(File(activity.noBackupFilesDir, "voices")).toSet()
            return VoiceCatalog.ALL.filter { it.id in ids }
        }

        private fun label(activity: Activity, pack: VoicePack) =
            ReadingVoices.label(pack, ReaderService.speakerIdFor(activity, pack.id))

        fun addLanguageRows(activity: Activity, card: LinearLayout) {
            val packs = installed(activity)
            for (lang in ReadingVoices.primaryLanguages) {
                val saved = ReaderService.packIdForLang(activity, lang)
                val assigned = ReadingVoices.assigned(lang, saved, packs)
                val automatic = ReaderService.automaticVoice(activity, lang, packs)
                val summary = when {
                    assigned != null -> label(activity, assigned)
                    saved != null -> activity.getString(R.string.missing_assignment, VoiceCatalog.shortName(requireNotNull(VoiceCatalog.byId(saved))))
                    automatic == null || lang !in automatic.languages() -> activity.getString(R.string.missing_voice)
                    ReaderService.isSmartOn(activity) -> activity.getString(R.string.voice_automatic, label(activity, automatic))
                    else -> label(activity, automatic)
                }
                val title = if (lang == "fa") R.string.persian_voice_row else R.string.english_voice_row
                SettingsWidgets.addDividedRow(card, SettingsWidgets.navRow(
                    activity, title = activity.getString(title), subtitle = summary,
                ) { VoicesActivity.openLanguage(activity, lang) }.root)
            }
        }
    }

    private val languageName = ReaderService.langName(language)
    private val search: EditText = activity.findViewById(R.id.voiceSearch)
    private val list: ListView = activity.findViewById(R.id.voiceList)
    private val mode: LinearLayout = activity.findViewById(R.id.voiceMode)
    private val progress: Button = activity.findViewById(R.id.voiceProgress)
    private val error: TextView = activity.findViewById(R.id.voiceError)
    private var installedIds = emptySet<String>()
    private var choice: String? = null
    private var automatic: VoicePack? = null
    private var packs = emptyList<VoicePack>()
    private var visible = emptyList<VoicePack>()
    private var panel: Dialog? = null
    private var sample: Button? = null
    private var testText = activity.getString(if (language == "fa") R.string.try_fa else R.string.try_en)

    private class VoiceRow(activity: Activity) {
        val status = TextView(activity, null, 0, R.style.Small).apply {
            setPaddingRelative(SettingsWidgets.dp(activity, 6), 0, 0, 0)
        }
        val views = SettingsWidgets.navRow(activity, title = "", subtitle = "", titleEnd = status) {}.also {
            it.root.tag = this
            it.root.isFocusable = false
            it.root.isClickable = false
            it.titleView.maxLines = 2
            it.titleView.ellipsize = TextUtils.TruncateAt.END
            it.subtitleView.apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                val minimum = resources.getDimensionPixelSize(R.dimen.autosize_min)
                val normal = resources.getDimensionPixelSize(R.dimen.text_small)
                if (normal > minimum) setAutoSizeTextTypeUniformWithConfiguration(
                    minimum, normal, 1, TypedValue.COMPLEX_UNIT_PX,
                )
            }
        }
    }

    private val rows = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = convertView?.tag as? VoiceRow ?: VoiceRow(activity)
            val row = holder.views
            val pack = getItem(position)
            val installed = pack.id in installedIds
            val active = choice == pack.id && installed
            val auto = choice == null && automatic == pack
            val speaker = ReaderService.speakerIdFor(activity, pack.id)
            val guide = VoiceGuide.forPack(pack, speaker)
            row.titleView.text = ReadingVoices.label(pack, speaker)
            row.titleView.setTextColor(activity.getColor(if (active) R.color.accent else R.color.text))
            row.subtitleView.text = SpannableString(guide.summary).apply {
                val color = activity.getColor(if (active) R.color.accent else R.color.text)
                setSpan(ForegroundColorSpan(color), length - guide.speed.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            holder.status.text = when {
                active -> activity.getString(R.string.status_in_use)
                !installed -> activity.getString(R.string.voice_download_size, pack.sizeMb)
                auto -> activity.getString(R.string.chip_auto)
                else -> activity.getString(R.string.status_downloaded)
            }
            holder.status.setTextColor(activity.getColor(if (active || auto) R.color.accent else R.color.text2))
            val state = when {
                active -> activity.getString(R.string.in_use_for_format, languageName)
                !installed -> activity.getString(R.string.download_variant_format, pack.sizeMb)
                auto -> activity.getString(R.string.system_voice_automatic)
                else -> activity.getString(R.string.status_downloaded)
            }
            row.root.contentDescription = listOf(row.titleView.text, guide.summary, state).joinToString(", ")
            return row.root
        }
    }

    init {
        activity.findViewById<TextView>(R.id.voiceTitle).text =
            if (language == "fa") activity.getString(R.string.persian_voice_row)
            else activity.getString(R.string.voice_language_format, languageName)
        activity.findViewById<Button>(R.id.voiceTuning).apply {
            visibility = if (language == "fa") View.VISIBLE else View.GONE
            setOnClickListener { SettingsActivity.open(activity, SettingsActivity.Section.PERSIAN_TUNING) }
        }
        list.emptyView = activity.findViewById(R.id.noVoiceMatches)
        list.adapter = rows
        list.setOnItemClickListener { _, _, position, _ -> show(rows.getItem(position)) }
        progress.setOnClickListener { cancel() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { filter() }
        })
    }

    private fun filter() {
        val q = search.text.toString()
        visible = if (q.isBlank()) packs else packs.filter { ReadingVoices.matches(q, it) }
        rows.notifyDataSetChanged()
    }

    fun refresh() {
        val local = installed(activity)
        installedIds = local.map { it.id }.toSet()
        choice = ReaderService.packIdForLang(activity, language)
        automatic = ReaderService.automaticVoice(activity, language, local)
        val directory = File(activity.noBackupFilesDir, "voices")
        packs = ReadingVoices.available(language, VoiceCatalog.ALL, installedIds) {
            VoiceModelStore.profileReady(directory, it)
        }
        mode.removeAllViews()
        val smart = ReaderService.isSmartOn(activity)
        val title = if (smart) R.string.system_voice_automatic else R.string.voice_default_mode
        val description = automatic?.takeIf { language in it.languages() }?.let { label(activity, it) }
            ?: activity.getString(if (smart) R.string.missing_voice else R.string.smart_voice_off)
        val auto = SettingsWidgets.cardGroup(activity)
        val manual = choice?.let(VoiceCatalog::byId)
        if (manual != null) {
            val current = if (manual.id in installedIds) label(activity, manual)
                else activity.getString(R.string.missing_assignment, VoiceCatalog.shortName(manual))
            val reset = if (smart) R.string.use_automatic else R.string.voice_switch_default
            auto.addView(SettingsWidgets.actionRow(
                activity, current, if (manual.id in installedIds) activity.getString(R.string.in_use_for_format, languageName)
                    else activity.getString(R.string.status_not_downloaded),
                activity.getString(reset),
            ) {
                ReaderService.setPackIdForLang(activity, language, null)
                refresh()
            }.root)
        } else {
            val selected = automatic?.takeIf { language in it.languages() }
            if (selected != null) {
                val item = SettingsWidgets.navRow(
                    activity, title = description, subtitle = activity.getString(title),
                ) { show(selected) }
                item.titleView.setTextColor(activity.getColor(R.color.accent))
                auto.addView(item.root)
            } else {
                auto.addView(TextView(activity, null, 0, R.style.Body).apply {
                    text = description
                    setPadding(0, SettingsWidgets.dp(activity, 10), 0, SettingsWidgets.dp(activity, 10))
                })
            }
        }
        mode.addView(auto)
        progress.visibility = View.GONE
        filter()
    }

    fun recordingState(packId: String?, loading: Boolean) {
        sample?.setText(when {
            packId == null -> R.string.sample_button
            loading -> R.string.sample_loading
            else -> R.string.stop_sample_button
        })
    }

    fun setProgress(pack: VoicePack, stage: InstallStage, done: Long, total: Long) {
        val percent = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0
        val state = if (stage == InstallStage.DOWNLOADING) "$percent%" else activity.getString(R.string.verifying_label)
        progress.text = activity.getString(R.string.voice_download_progress, VoiceCatalog.shortName(pack), state)
        progress.visibility = View.VISIBLE
    }

    fun setError(message: String?) {
        error.text = message
        error.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun close() { panel?.dismiss() }

    fun show(pack: VoicePack, trialSpeaker: Int? = null) {
        if (language !in pack.languages()) return
        close()
        val dialog = Dialog(activity, R.style.SheetDialog)
        dialog.asBottomSheet() ?: return
        panel = dialog
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            val pad = SettingsWidgets.dp(activity, 16)
            setPadding(pad, pad, pad, pad)
        }
        fun line(text: String, style: Int = R.style.Small) = TextView(activity, null, 0, style).apply {
            this.text = text
            setPadding(0, 0, 0, SettingsWidgets.dp(activity, 8))
            body.addView(this)
        }
        val header = if (pack.speakers.size == 1) ReadingVoices.label(pack, 0) else VoiceCatalog.shortName(pack)
        line(header, R.style.CardTitle)
        var speaker = (trialSpeaker ?: ReaderService.speakerIdFor(activity, pack.id)).coerceIn(pack.speakers.indices)
        val guide = VoiceGuide.forPack(pack, speaker)
        val summary = line(guide.summary)
        if (guide.detail.isNotEmpty()) line(guide.detail)
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun action(label: String, primary: Boolean = false, click: () -> Unit): Button {
            val style = if (primary) R.style.Btn_Primary else R.style.Btn_Ghost
            val button = Button(activity, null, 0, style).apply {
                text = label
                setOnClickListener { click() }
            }
            actions.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (actions.childCount > 0) marginStart = SettingsWidgets.dp(activity, 8)
            })
            return button
        }
        if (pack.id in installedIds) {
            if (pack.speakers.size > 1) {
                val speakers = FlowLayout(activity)
                fun renderSpeakers() {
                    summary.text = VoiceGuide.forPack(pack, speaker).summary
                    speakers.removeAllViews()
                    for (i in pack.speakers.indices) {
                        val style = if (speaker == i) R.style.Chip_Selected else R.style.Chip
                        speakers.addView(Button(activity, null, 0, style).apply {
                            text = ReadingVoices.speakerName(pack, i)
                            isSelected = speaker == i
                            setOnClickListener { speaker = i; renderSpeakers() }
                        })
                    }
                }
                renderSpeakers()
                body.addView(speakers)
            }
            val input = EditText(activity, null, 0, R.style.BoxEdit).apply {
                hint = activity.getString(R.string.try_label)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setText(testText)
                gravity = Gravity.TOP or Gravity.START
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                maxLines = 4
            }
            body.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = SettingsWidgets.dp(activity, 12)
                topMargin = SettingsWidgets.dp(activity, 8)
            })
            var stop: (() -> Unit)? = null
            val trial = action(activity.getString(R.string.try_voice)) {
                if (stop != null) {
                    stop?.invoke()
                    stop = null
                    return@action
                }
                val phrase = input.text.toString().trim()
                val max = TextToSpeech.getMaxSpeechInputLength()
                if (phrase.isEmpty() || phrase.length > max) {
                    input.error = if (phrase.isEmpty()) activity.getString(R.string.test_input_empty)
                        else activity.getString(R.string.test_limit, max)
                    return@action
                }
                if (ReaderState.snapshot.status in setOf(ReaderStatus.READING, ReaderStatus.FETCHING, ReaderStatus.LOADING_VOICE)) {
                    Toast.makeText(activity, R.string.preview_busy, Toast.LENGTH_LONG).show()
                    return@action
                }
                try {
                    setError(null)
                    stop = ReaderService.preview(activity, pack.id, speaker, phrase, language)
                } catch (e: RuntimeException) {
                    Log.e("Readly", "Voice test failed for ${pack.id}", e)
                    setError(activity.getString(R.string.trial_unavailable))
                    dialog.dismiss()
                }
            }
            val use = action(activity.getString(R.string.use_for_language, languageName), primary = true) {
                ReaderService.setPackIdForLang(activity, language, pack.id, speaker)
                dialog.dismiss()
                refresh()
            }
            val listener = ReaderState.Listener { snapshot ->
                val busy = snapshot.status == ReaderStatus.PREVIEWING
                if (!busy) stop = null
                trial.setText(if (busy) R.string.stop_button else R.string.try_voice)
                trial.isEnabled = !busy || stop != null
                use.isEnabled = !busy
            }
            ReaderState.addListener(listener)
            dialog.setOnDismissListener {
                ReaderState.removeListener(listener)
                stop?.invoke()
                testText = input.text.toString()
                panel = null
                if (trialSpeaker != null && !activity.isChangingConfigurations) activity.finish()
            }
        } else {
            if (pack.hasRecording) {
                sample = action(activity.getString(R.string.sample_button)) { recording(pack) }
            }
            action(VoiceCatalog.downloadLabel(pack.sizeMb), primary = true) {
                dialog.dismiss()
                setError(null)
                download(pack)
            }.isEnabled = pack.downloadable && progress.visibility != View.VISIBLE
            dialog.setOnDismissListener { stopRecording(); sample = null; panel = null }
        }
        body.addView(actions)
        dialog.setContentView(ScrollView(activity).apply { addView(body) })
        body.requestFocus()
        dialog.show()
        Sheets.applyFullWidth(dialog)
    }
}
