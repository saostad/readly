package app.readly.ui

import android.app.Activity
import android.app.Dialog
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import app.readly.R
import app.readly.SettingsActivity
import app.readly.VoicesActivity
import app.readly.model.ReadingVoices
import app.readly.model.VoiceCatalog
import app.readly.model.VoicePack
import app.readly.playback.ReaderService
import app.readly.playback.ReaderState
import kotlin.math.abs

/**
 * Compact quick-audio bottom sheet used from Now Playing: active voice pack +
 * Change pack link, speaker selection chips, speed slider + presets, and a link
 * to [SettingsActivity] for everything else.
 */
class SettingsSheet(
    private val activity: Activity,
    private val onDismiss: () -> Unit = {},
) {

    private val prefs: SharedPreferences =
        activity.getSharedPreferences(ReaderService.PREFS_NAME, Activity.MODE_PRIVATE)

    fun show() {
        val reading = ReaderState.snapshot
        val pack = VoiceCatalog.byId(reading.packId) ?: ReaderService.activePack(activity)
        val language = ReadingVoices.readingLanguage(reading.readingLanguage, pack)
        val dialog = Dialog(activity, R.style.SheetDialog)
        dialog.asBottomSheet() ?: return
        dialog.setContentView(R.layout.dialog_settings_sheet)

        dialog.findViewById<TextView>(R.id.sheetPackName).text = VoiceCatalog.shortName(pack)
        dialog.findViewById<Button>(R.id.sheetChangePack).setOnClickListener {
            dialog.dismiss()
            VoicesActivity.openLanguage(activity, language)
        }
        dialog.findViewById<Button>(R.id.sheetAllSettings).setOnClickListener {
            dialog.dismiss()
            SettingsActivity.open(activity)
        }
        dialog.findViewById<TextView>(R.id.sheetLanguage).text = ReaderService.langName(language)
        fillSpeakers(dialog, pack, language)
        fillSpeed(dialog)

        dialog.setOnDismissListener { onDismiss() }
        dialog.show()
        Sheets.applyFullWidth(dialog)
    }

    private fun fillSpeakers(dialog: Dialog, pack: VoicePack, language: String) {
        val box = dialog.findViewById<FlowLayout>(R.id.sheetSpeakers)
        val single = dialog.findViewById<TextView>(R.id.sheetSingleVoice)
        if (pack.speakers.size == 1) {
            box.visibility = View.GONE
            single.text = ReadingVoices.speakerName(pack, 0)
            single.visibility = View.VISIBLE
            return
        }
        box.visibility = View.VISIBLE
        single.visibility = View.GONE
        val selected = ReaderService.speakerIdFor(activity, pack.id).coerceIn(pack.speakers.indices)
        box.removeAllViews()
        for (index in pack.speakers.indices) {
            val name = ReaderService.speakerShortName(pack, index)
            val chip = Button(
                activity,
                null,
                0,
                if (index == selected) R.style.Chip_Selected else R.style.Chip,
            ).apply {
                text = name
                isSelected = index == selected
                setOnClickListener {
                    dialog.dismiss()
                    VoicesActivity.openLanguage(activity, language, pack.id, index)
                }
            }
            box.addView(chip)
        }
    }

    private fun fillSpeed(dialog: Dialog) {
        val value = dialog.findViewById<TextView>(R.id.sheetSpeedValue)
        val seek = dialog.findViewById<SeekBar>(R.id.sheetSpeedSeek)
        val presetRow = dialog.findViewById<LinearLayout>(R.id.sheetSpeedPresets)
        presetRow.removeAllViews()
        val presetBtns = mutableListOf<Pair<Float, Button>>()
        val gap = SettingsWidgets.dp(activity, 6)

        fun paint(speed: Float) {
            value.text = SettingsSummaries.formatSpeed(speed)
            for ((preset, btn) in presetBtns) {
                val active = abs(preset - speed) < 0.05f
                btn.isSelected = active
                btn.setBackgroundResource(if (active) R.drawable.chip_selected_background else R.drawable.chip_background)
                btn.setTextColor(activity.getColor(if (active) R.color.accent else R.color.text2))
            }
        }

        for ((i, preset) in SettingsSummaries.SPEED_PRESETS.withIndex()) {
            val btn = Button(activity, null, 0, R.style.Segment).apply {
                text = SettingsSummaries.formatSpeed(preset)
                setOnClickListener {
                    prefs.edit().putFloat(ReaderService.KEY_SPEED, preset).apply()
                    seek.progress = SettingsSummaries.speedToProgress(preset)
                    paint(preset)
                }
            }
            presetBtns += preset to btn
            presetRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = gap
                },
            )
        }

        val speed = prefs.getFloat(ReaderService.KEY_SPEED, 1.0f)
        seek.progress = SettingsSummaries.speedToProgress(speed)
        paint(speed)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val newSpeed = SettingsSummaries.progressToSpeed(progress)
                paint(newSpeed)
                if (fromUser) prefs.edit().putFloat(ReaderService.KEY_SPEED, newSpeed).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
    }
}
