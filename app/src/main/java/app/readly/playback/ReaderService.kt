package app.readly.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.util.Log
import android.widget.Toast
import app.readly.input.pdf.BookText
import app.readly.input.pdf.PdfFiles
import app.readly.input.pdf.PdfImportException
import app.readly.input.pdf.PdfImportStore
import app.readly.input.pdf.PdfPageQueue
import app.readly.input.pdf.PdfPageSource
import app.readly.input.pdf.StoredPdfPages
import app.readly.InstallTask
import app.readly.MainActivity
import app.readly.R
import app.readly.ReadlyApp
import app.readly.VoicesActivity
import app.readly.article.HeadlessArticleReader
import app.readly.article.RenderedArticle
import app.readly.feeds.CarEntry
import app.readly.feeds.CarQueue
import app.readly.feeds.Headline
import app.readly.feeds.FeedSites
import app.readly.feeds.VoiceSearch
import app.readly.input.ArticleFetcher
import app.readly.input.sites.SiteBrowserPolicy
import app.readly.input.sites.SiteFetchPolicy
import app.readly.input.sites.SiteUpdateCoordinator
import app.readly.input.sites.SiteUsage
import app.readly.model.ReadingVoices
import app.readly.model.SmartVoice
import app.readly.model.VoiceCatalog
import app.readly.model.VoiceFamily
import app.readly.model.VoiceModelStore
import app.readly.model.VoicePack
import app.readly.text.Chunk
import app.readly.text.DateOrder
import app.readly.text.LanguageDetector
import app.readly.text.MixedReading
import app.readly.tts.pocket.PocketAudio
import app.readly.text.NormalizeOptions
import app.readly.text.SentenceChunker
import app.readly.text.SourceFormat
import app.readly.text.SpokenNotice
import app.readly.text.SpokenText
import app.readly.text.TextSanitizer
import app.readly.tts.EngineManager
import app.readly.tts.pocket.PersianVoiceError
import app.readly.tts.pocket.PocketTuning
import app.readly.tts.pocket.PocketTuningPrefs
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.random.Random
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background playback service: synthesizes through the app-level [EngineManager], runs
 * the [ChunkPipeline] and publishes state to [ReaderState].
 *
 * Threading: engines live on the single `readly-tts` thread inside [EngineManager];
 * pipeline `synth` calls block on it. PRELOAD loads the engine from the dedicated
 * `readly-preload` thread, so it never blocks document handling. Document handling
 * (READ / READ_URL / NEXT / PREVIOUS / STOP) runs on the single `readly-read`
 * executor so stop-and-join never blocks the main thread. Speaker previews run on
 * their own single `readly-preview` executor: a preview must never block `readly-read`
 * (round 20: a wedged preview froze every later READ behind it), and a new READ
 * cancels an in-flight preview instead. PAUSE / PLAY / TOGGLE are instant and run on
 * the main thread.
 */
class ReaderService : MediaBrowserService() {

    companion object {
        const val ACTION_READ_SAVED = "app.readly.READ_SAVED"
        private const val EXTRA_READING_ID = "readingId"
        const val ACTION_READ = "app.readly.READ"
        const val ACTION_PRELOAD = "app.readly.PRELOAD"
        const val ACTION_TOGGLE = "app.readly.TOGGLE"
        const val ACTION_PAUSE = "app.readly.PAUSE"
        const val ACTION_PLAY = "app.readly.PLAY"
        const val ACTION_NEXT = "app.readly.NEXT"

        /** Jump to sentence [EXTRA_INDEX] of the current reading (the Now playing bar). */
        const val ACTION_SEEK = "app.readly.SEEK"
        const val EXTRA_INDEX = "index"
        const val ACTION_SEEK_PAGE = "app.readly.action.SEEK_PAGE"
        const val ACTION_PREVIOUS = "app.readly.PREVIOUS"
        const val ACTION_STOP = "app.readly.STOP"
        const val ACTION_READ_URL = "app.readly.READ_URL"
        const val ACTION_READ_ANYWAY = "app.readly.READ_ANYWAY"

        /** The Ask prompt's "Download": downloads the recommended voice, then reads the held text. */
        const val ACTION_DOWNLOAD_VOICE = "app.readly.DOWNLOAD_VOICE"
        const val ACTION_PREVIEW = "app.readly.PREVIEW"

        private const val EXTRA_PDF_ID = "pdfId"
        private const val EXTRA_DOCUMENT_ID = "documentId"
        private const val EXTRA_FROM_BOOKMARK = "fromBookmark"
        private const val EXTRA_START_PAGE = "startPage"
        private const val EXTRA_PAGE = "page"
        const val EXTRA_TEXT = "text"
        const val EXTRA_TITLE = "title"
        const val EXTRA_FORMAT = "format"
        const val EXTRA_NOTICE = "notice"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE_HINT = "titleHint"
        const val EXTRA_PREVIEW_PACK = "previewPack"
        const val EXTRA_PREVIEW_SPEAKER = "previewSpeaker"
        private const val EXTRA_TRIAL = "voiceTrial"
        private val liveTrial = AtomicInteger()
        private const val EXTRA_PREVIEW_LANGUAGE = "previewLanguage"
        const val EXTRA_PREVIEW_TEXT = "previewText"

        /**
         * The service is exported so Android Auto can browse it. Commands that carry
         * text or a link must come from Readly itself: they carry this per-process
         * token, and [onStartCommand] ignores them without it.
         */
        private const val EXTRA_CALLER = "caller"
        private val CALLER_TOKEN: String = UUID.randomUUID().toString()
        private val CALLER_ONLY_ACTIONS = setOf(ACTION_READ, ACTION_READ_URL, ACTION_PREVIEW, ACTION_READ_SAVED)

        /** Android Auto custom actions: one sentence back / forward (⏮ / ⏭ change article there). */
        private const val CUSTOM_SENTENCE_BACK = "app.readly.SENTENCE_BACK"
        private const val CUSTOM_SENTENCE_FORWARD = "app.readly.SENTENCE_FORWARD"
        private const val CUSTOM_PLAY_NEXT = "app.readly.PLAY_NEXT"
        private const val CUSTOM_SPEED = "app.readly.SPEED"

        /** The car's speed button steps through these (the phone's slider sets any speed). */
        private val CAR_SPEEDS = listOf(1.0f, 1.2f, 1.5f, 1.8f)

        private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"

        /** The voice's measured pace per pack, for the intro's "about N minutes". */
        private fun paceKey(packId: String) = "msPerChar.$packId"

        private fun speedLabel(speed: Float): String = String.format(Locale.US, "%.1f×", speed)

        /**
         * The car shows only a custom button's icon, never its label, so each car speed
         * has an icon showing the number; a speed set on the phone between them gets
         * the plain gauge (the confirmation line still names it).
         */
        private fun speedIcon(speed: Float): Int = when {
            kotlin.math.abs(speed - 1.0f) < 0.01f -> R.drawable.ic_speed_1_0
            kotlin.math.abs(speed - 1.2f) < 0.01f -> R.drawable.ic_speed_1_2
            kotlin.math.abs(speed - 1.5f) < 0.01f -> R.drawable.ic_speed_1_5
            kotlin.math.abs(speed - 1.8f) < 0.01f -> R.drawable.ic_speed_1_8
            else -> R.drawable.ic_speed
        }

        /** How long the car's small line says "Speed: 1.5×" after the button is tapped. */
        private const val SPEED_CONFIRM_MS = 4_000L

        /**
         * Pause during navigation prompts and other short announcements instead of
         * reading quietly under them (default ON).
         */
        const val KEY_PAUSE_FOR_PROMPTS = "pauseForPrompts"

        /** Shown when the car's article engine failed and the quick reader read the link instead. */
        fun carFallbackNotice(engineFailure: String): String =
            CarErrorFormatter.fallbackNotice(engineFailure)

        /** Shown when the system refuses audio focus (in the car that usually means silence). */
        const val FOCUS_DENIED_NOTICE =
            "Another app has the speakers, so you may not hear Readly. Pause and play again to retry."

        /**
         * Android Auto's big line shows the sentence being read, with the article title
         * under it (default ON); off shows the title there instead.
         */
        const val KEY_CAR_SENTENCE = "autoShowSentence"

        const val PREFS_NAME = "settings"
        const val KEY_ACTIVE_PACK = "activePackId"

        /** Most recently selected Piper language (the card's default). */
        const val KEY_PIPER_LANG = "piperLang"

        /** Legacy single speaker key; migrated to [speakerKey] once (see [speakerIdFor]). */
        const val KEY_SPEAKER_ID = "speakerId"
        const val KEY_SPEED = "speed"

        /** Smart voice master toggle (default ON). */
        const val KEY_SMART_VOICE = "smartVoice"

        /** Auto-download small voices on Wi-Fi (default ON). */
        const val KEY_AUTO_DOWNLOAD = "autoDownloadVoices"

        /** Daily automatic NYT reading-fix checks while Readly is in use (default ON). */
        const val KEY_NYT_AUTO_UPDATE = "nytAutoUpdate"

        /** Read numbers, dates, money, codes, units and symbols as words (English, default ON). */
        const val KEY_NORMALIZE_TEXT = "normalizeText"

        /** Pocket (Persian voice) tuning, one key per [app.readly.tts.pocket.PocketTuning] field. */
        const val KEY_POCKET_NOISE_DB = "pocketNoiseDb"
        const val KEY_POCKET_NOISE_FLOOR_DB = "pocketNoiseFloorDb"
        const val KEY_POCKET_PRESENCE_DB = "pocketPresenceDb"
        const val KEY_POCKET_MAX_TOKENS = "pocketMaxTokens"
        const val KEY_POCKET_MIN_TOKENS = "pocketMinTokens"
        const val KEY_POCKET_G2P_WINDOW_CHARS = "pocketG2pWindowChars"
        const val KEY_POCKET_TEMPERATURE = "pocketTemperature"
        const val KEY_POCKET_EOS_THRESHOLD = "pocketEosThreshold"
        const val KEY_POCKET_FRAMES_AFTER_EOS = "pocketFramesAfterEos"
        const val KEY_POCKET_SENTENCE_FALL_SEMITONES = "pocketSentenceFallSemitones"
        const val KEY_POCKET_SENTENCE_FALL_MS = "pocketSentenceFallMs"
        const val KEY_POCKET_PITCH_FLOOR_HZ = "pocketPitchFloorHz"
        const val KEY_POCKET_PITCH_CEILING_HZ = "pocketPitchCeilingHz"
        const val KEY_POCKET_VOICING_THRESHOLD = "pocketVoicingThreshold"
        const val KEY_RAVI_ADVICE_PAUSE_MS = "raviAdvicePauseMs"
        const val KEY_RAVI_EZAFE_CONFIDENCE = "raviEzafeConfidence"
        const val KEY_RAVI_PITCH_HZ = "raviPitchHz"
        const val KEY_RAVI_PITCH_MS = "raviPitchMs"
        const val KEY_RAVI_PERIODICITY = "raviPeriodicity"
        const val KEY_RAVI_VOICED = "raviVoiced"
        const val KEY_POKKA_WORKERS = "pokkaWorkers"
        const val KEY_RAVI_BUFFER_MS = "raviBufferMs"
        const val KEY_RAVI_PHRASE_CHARS = "raviPhraseChars"
        const val KEY_RAVI_EXTRA_SECONDS = "raviExtraSeconds"
        const val KEY_RAVI_ATTEMPTS = "raviAttempts"
        const val KEY_RAVI_MINI_TEMPERATURE = "raviMiniTemperature"
        const val KEY_RAVI_MINI_SEED = "raviMiniSeed"
        const val KEY_RAVI_MINI_STRIDE = "raviMiniStride"
        const val KEY_RAVI_MS_PER_CHAR = "raviMsPerChar"
        const val KEY_POCKET_DECODE_STEPS = "pocketDecodeSteps"

        /** True once the invalid-Pocket-tuning reader notice was shown. */
        @Volatile
        private var pocketTuningNoticeShown = false

        /**
         * The Pocket tuning to build the engine with, read fresh so a
         * settings change applies to the next reading. A stored set that
         * fails validation is never used: it is logged and the defaults
         * are taken, with the reader notice shown once.
         */
        fun pocketTuning(context: Context): PocketTuning {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val load = PocketTuningPrefs.load(prefs.all)
            val reason = load.invalidReason
            if (reason != null) {
                Log.w(
                    "Readly",
                    "fallback: true, attempted=pocket_tuning, " +
                        "reason=$reason, taken=default_pocket_tuning",
                )
                if (!pocketTuningNoticeShown) {
                    pocketTuningNoticeShown = true
                    val notice = context.getString(R.string.pocket_tuning_invalid_notice)
                    ReaderState.update {
                        it.copy(notice = listOfNotNull(it.notice, notice).joinToString(" "))
                    }
                }
            }
            return load.tuning
        }

        /** Respell hard names and foreign words from the built-in lexicon (English, default OFF). */
        const val KEY_RESPELL_NAMES = "respellNames"

        /**
         * Read image descriptions (alt text) and screen-reader-only text (default OFF:
         * only the text a reader sees on the page).
         */
        const val KEY_READ_HIDDEN_TEXT = "readHiddenText"

        fun isPauseForPromptsOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_PAUSE_FOR_PROMPTS, true)

        fun isCarSentenceOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_CAR_SENTENCE, true)

        /** Asks the service to jump to sentence [index] of the current reading. */
        fun seek(context: Context, index: Int) {
            context.startService(
                Intent(context, ReaderService::class.java).setAction(ACTION_SEEK).putExtra(EXTRA_INDEX, index),
            )
        }

        /** Jumps to 1-based [page] of the current PDF reading. */
        fun seekToPage(context: Context, page: Int) {
            require(page >= 1)
            context.startService(
                Intent(context, ReaderService::class.java)
                    .setAction(ACTION_SEEK_PAGE)
                    .putExtra(EXTRA_PAGE, page),
            )
        }

        fun isHiddenTextOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_READ_HIDDEN_TEXT, false)

        /** How an ambiguous date like 09/10 is read: [DateOrder.key] (default month first). */
        const val KEY_DATE_ORDER = "dateOrder"

        /** The English pronunciation settings, read fresh so changes apply from the next sentence. */
        fun normalizeOptions(context: Context): NormalizeOptions {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return NormalizeOptions(
                normalizeText = prefs.getBoolean(KEY_NORMALIZE_TEXT, true),
                respellNames = prefs.getBoolean(KEY_RESPELL_NAMES, false),
                dateOrder = DateOrder.fromKey(prefs.getString(KEY_DATE_ORDER, null)),
            )
        }

        /** Per-pack RTF EMA key (`rtf.<packId>`, float). */
        fun rtfKey(packId: String): String = EngineManager.rtfKey(packId)

        fun isSmartOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SMART_VOICE, true)

        fun isAutoDownloadOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_DOWNLOAD, true)

        fun isNytAutoUpdateOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_NYT_AUTO_UPDATE, true)

        /** Display name for a 2-letter language code (e.g. `es` → `Spanish`). */
        fun languageName(lang: String): String =
            Locale(lang).getDisplayLanguage(Locale.US)
                .replaceFirstChar { it.titlecase(Locale.US) }.ifEmpty { lang }

        /** Per-pack speaker key. */
        fun speakerKey(packId: String): String = "speakerId.$packId"

        /** Per-language voice key, independent of the default pack and Android TTS. */
        fun langPackKey(lang: String): String = "$KEY_ACTIVE_PACK.$lang"

        /**
         * Pack id assigned to [lang], or null when unset or
         * unknown. Old Piper ids migrate to the generated catalog ids.
         */
        fun packIdForLang(context: Context, lang: String): String? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val id = prefs.getString(langPackKey(lang), null) ?: return null
            val canonical = VoiceCatalog.resolvePackId(id)
            return if (VoiceCatalog.byId(canonical) != null) canonical else null
        }

        fun setPackIdForLang(context: Context, lang: String, packId: String?, speaker: Int? = null) {
            val pack = packId?.let { requireNotNull(VoiceCatalog.byId(it)) }
            require(lang.isNotBlank() && (pack == null || lang in pack.languages()))
            val edit = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (speaker != null) {
                require(pack != null && speaker in pack.speakers.indices)
                edit.putInt(speakerKey(pack.id), speaker)
            }
            edit.putString(langPackKey(lang), pack?.id).apply()
        }

        /** Same installed-only choice used when switching the voice of a running reading. */
        fun automaticVoice(context: Context, lang: String, installed: List<VoicePack>): VoicePack? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return SmartVoice.voiceAfterChange(
                lang, installed, null, measuredSpeeds(prefs, installed), isSmartOn(context), activePack(context),
            )
        }

        private fun measuredSpeeds(prefs: android.content.SharedPreferences, installed: List<VoicePack>) =
            installed.mapNotNull { pack ->
                val rtf = prefs.getFloat(rtfKey(pack.id), -1f)
                if (rtf >= 0) pack.id to rtf.toDouble() else null
            }.toMap()

        /**
         * `"fa"` → `"Persian"`, `"ar"` → `"Arabic"`; any other code resolves
         * through its English display name (`"en"` → `"English"`), falling
         * back to the code when unknown.
         */
        fun langName(lang: String): String = when (lang) {
            "fa" -> "Persian"
            "ar" -> "Arabic"
            else -> {
                val display = Locale.forLanguageTag(lang).getDisplayLanguage(Locale.ENGLISH)
                if (display.isBlank() || display == lang) lang else display
            }
        }

        /**
         * Language bucket for [pack]: `"fa"` for Persian packs (Piper lang `fa`,
         * `fa_IR`, `fa_en`, or Pocket Farsi), `"ar"` for Arabic Piper ones, null
         * for everything else (those are main-voice packs).
         */
        fun bucketForPack(pack: VoicePack): String? = when {
            pack.family == VoiceFamily.POKKA || pack.family == VoiceFamily.TINY_AVA -> if (pack.lang == "fa") "fa" else null
            pack.family == VoiceFamily.POCKET -> if (pack.lang == "fa") "fa" else null
            pack.family != VoiceFamily.PIPER || pack.lang == null -> null
            pack.lang.startsWith("fa") -> "fa"
            pack.lang.startsWith("ar") -> "ar"
            else -> null
        }

        /**
         * The active voice pack id. When unset: an existing Kokoro install keeps
         * working (no re-download); otherwise the catalog default. Persisted on
         * first use.
         */
        fun activePackId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_ACTIVE_PACK, null)?.let { stored ->
                // Old Piper ids migrate to the generated catalog ids (same install dir).
                val canonical = VoiceCatalog.resolvePackId(stored)
                if (VoiceCatalog.byId(canonical) != null) {
                    if (canonical != stored) {
                        prefs.edit().putString(KEY_ACTIVE_PACK, canonical).apply()
                    }
                    return canonical
                }
            }
            val base = File(context.noBackupFilesDir, "voices")
            val kokoro = VoiceCatalog.byId(VoiceCatalog.KOKORO_ID)!!
            val id =
                if (VoiceModelStore.isPackInstalled(base, kokoro)) kokoro.id
                else VoiceCatalog.DEFAULT_ID
            prefs.edit().putString(KEY_ACTIVE_PACK, id).apply()
            return id
        }

        /** The active [VoicePack]. */
        fun activePack(context: Context): VoicePack =
            VoiceCatalog.byId(activePackId(context))!!

        /**
         * Speaker id for [packId], migrating the legacy `speakerId` setting to
         * `speakerId.kokoro-en` the first time it is read.
         */
        fun speakerIdFor(context: Context, packId: String): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_SPEAKER_ID)) {
                val old = prefs.getInt(KEY_SPEAKER_ID, 0)
                val kokoroKey = speakerKey(VoiceCatalog.KOKORO_ID)
                if (!prefs.contains(kokoroKey)) {
                    prefs.edit().putInt(kokoroKey, old).apply()
                }
                prefs.edit().remove(KEY_SPEAKER_ID).apply()
            }
            val canonical = VoiceCatalog.resolvePackId(packId)
            if (prefs.contains(speakerKey(canonical))) {
                return prefs.getInt(speakerKey(canonical), 0)
            }
            // A speaker setting stored under an old pack id moves with the pack.
            for ((old, target) in VoiceCatalog.PACK_ALIASES) {
                if (target == canonical && prefs.contains(speakerKey(old))) {
                    return prefs.getInt(speakerKey(old), 0)
                }
            }
            return 0
        }

        /**
         * Longest [read] notice kept; notices are short sentences (fallback,
         * cleanup, startup errors), and anything longer is truncated rather
         * than dropped so the handoff still carries the warning.
         */
        const val MAX_READ_NOTICE_CHARS = 2000

        /**
         * Reads [text] aloud. [format] is the [SourceFormat] name (default
         * PLAIN). [notice] is an optional short notice shown with the
         * reading (the browser fallback's extraction/cleanup notices);
         * longer values are truncated to [MAX_READ_NOTICE_CHARS].
         */
        fun readSaved(context: Context, readingId: String, sentence: Int, fromBookmark: Boolean = false) {
            require(readingId.isNotBlank() && sentence >= 0)
            context.startForegroundService(Intent(context, ReaderService::class.java).setAction(ACTION_READ_SAVED)
                .putExtra(EXTRA_CALLER, CALLER_TOKEN)
                .putExtra(EXTRA_READING_ID, readingId)
                .putExtra(EXTRA_INDEX, sentence)
                .putExtra(EXTRA_FROM_BOOKMARK, fromBookmark))
        }

        fun read(
            context: Context,
            text: String,
            title: String,
            format: SourceFormat,
            notice: String? = null,
            sourceUrl: String = "",
        ) {
            context.startForegroundService(
                Intent(context, ReaderService::class.java)
                    .setAction(ACTION_READ)
                    .putExtra(EXTRA_CALLER, CALLER_TOKEN)
                    .putExtra(EXTRA_URL, sourceUrl)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_FORMAT, format.name)
                    .putExtra(EXTRA_NOTICE, notice?.take(MAX_READ_NOTICE_CHARS)),
            )
        }

        /** Starts a PDF through the same read pipeline, with a private file id instead of a large text extra. */
        fun readPdf(
            context: Context,
            id: String?,
            title: String,
            notice: String,
            documentId: String = "",
            startPage: Int = 0,
        ) {
            context.startForegroundService(
                Intent(context, ReaderService::class.java)
                    .setAction(ACTION_READ)
                    .putExtra(EXTRA_CALLER, CALLER_TOKEN)
                    .putExtra(EXTRA_PDF_ID, id)
                    .putExtra(EXTRA_DOCUMENT_ID, documentId)
                    .putExtra(EXTRA_START_PAGE, startPage)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_FORMAT, SourceFormat.PLAIN.name)
                    .putExtra(EXTRA_NOTICE, notice),
            )
        }

        /**
         * Fetches [url] in the service, then reads the extracted article aloud.
         * Internal/native compatibility only: no UI link entrypoint uses this
         * — shares, pasted links and retries all open the automatic article
         * engine ([app.readly.ArticleActivity]) instead, which never runs a
         * parallel native fetch (that would read previews and skip the
         * add-on). Kept for tests and shared-text edge cases.
         */
        fun readUrl(context: Context, url: String, titleHint: String?) {
            context.startForegroundService(
                Intent(context, ReaderService::class.java)
                    .setAction(ACTION_READ_URL)
                    .putExtra(EXTRA_CALLER, CALLER_TOKEN)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_TITLE_HINT, titleHint),
            )
        }

        /**
         * Plays a short on-device preview of [speakerId] in [packId] saying [text].
         * Never interrupts reading: when the reader is READING the service Toasts
         * instead.
         */
        fun preview(context: Context, packId: String, speakerId: Int, text: String, language: String): () -> Unit {
            val token = liveTrial.incrementAndGet()
            context.startForegroundService(
                Intent(context, ReaderService::class.java)
                    .setAction(ACTION_PREVIEW)
                    .putExtra(EXTRA_CALLER, CALLER_TOKEN)
                    .putExtra(EXTRA_PREVIEW_PACK, packId)
                    .putExtra(EXTRA_PREVIEW_SPEAKER, speakerId)
                    .putExtra(EXTRA_TRIAL, token)
                    .putExtra(EXTRA_PREVIEW_LANGUAGE, language)
                    .putExtra(EXTRA_PREVIEW_TEXT, text),
            )
            // Stop just this audition, never the paused reading or a later audition.
            return { liveTrial.compareAndSet(token, token + 1) }
        }

        /** Short speaker name for previews (`Bella (American, female)` → `Bella`). */
        fun speakerShortName(pack: VoicePack, speakerId: Int): String =
            pack.speakers[speakerId.coerceIn(pack.speakers.indices)].substringBefore(" (")

        /**
         * Waits up to [timeoutMs] for a cancelled preview task's `finally` (which
         * flushes the shared track), so it can't run after the new pipeline's first
         * writes and clip them. Returns false (after [onTimeout]) on timeout; a
         * missing, cancelled or already-failed task returns true at once. Done tasks
         * return immediately, so the common no-preview path costs nothing.
         */
        internal fun awaitPreviewDone(
            task: Future<*>?,
            timeoutMs: Long,
            onTimeout: () -> Unit,
        ): Boolean {
            val pending = task ?: return true
            return try {
                pending.get(timeoutMs, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                onTimeout()
                false
            } catch (_: CancellationException) {
                true // Never ran (shutdown); nothing to wait for.
            } catch (_: ExecutionException) {
                true // The preview reports its own errors.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /**
         * Loads the voice in the background so the next READ starts instantly. Skips
         * when the pack is already loaded, so reopening the app doesn't restart the
         * service (and flash a notification) for nothing.
         */
        fun preload(context: Context) {
            val engines = (context.applicationContext as? ReadlyApp)?.engines
            if (engines != null && engines.isLoaded(activePackId(context))) return
            context.startForegroundService(
                Intent(context, ReaderService::class.java).setAction(ACTION_PRELOAD),
            )
        }

        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "playback"

        /** Idle grace after FINISHED / STOP before the service shuts down. */
        private const val IDLE_TIMEOUT_MS = 10L * 60 * 1000

        /** Hang watchdog: check interval and the busy time that logs a warning. */
        private const val WATCHDOG_INTERVAL_MS = 30_000L
        private const val WATCHDOG_BUSY_MS = 30_000L

        /** How long a new READ waits for a cancelled preview's `finally`. */
        private const val PREVIEW_CANCEL_TIMEOUT_MS = 300L
    }

    private lateinit var mainHandler: Handler
    private lateinit var readerExecutor: ExecutorService
    private val pdfExecutor = Executors.newSingleThreadExecutor { Thread(it, "readly-pdf") }
    @Volatile private var pdf: PdfReading? = null
    private lateinit var preloadExecutor: ExecutorService
    private lateinit var previewExecutor: ExecutorService
    private val engines: EngineManager by lazy { (application as ReadlyApp).engines }
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager
    private lateinit var mediaSession: MediaSession
    private lateinit var carBrowser: CarBrowser
    private val siteArtwork = SiteArtwork()

    /**
     * The website list the current reading came from in Android Auto, so the media
     * session's ⏮ / ⏭ move between its articles; null for phone readings, where they
     * move between sentences. Replaced, never mutated.
     */
    @Volatile
    private var carQueue: CarQueue? = null

    private val pipelineLock = Object()

    /**
     * READ/READ_URL requests accepted but not yet started, failed or emptied.
     * Incremented in [onStartCommand], decremented exactly once per request before its
     * terminal state change. Guards [preloadEngine]'s idle path and [goIdle] so a
     * concurrent preload or an older completion can't detach while a request is live.
     */
    private val pendingRequests = AtomicInteger(0)

    /** The screenless article engine for Android Auto readings, and whether a page is opening. Main thread only. */
    private var carReader: HeadlessArticleReader? = null
    private var carReadPending = false
    private val carReadSeq = AtomicInteger(0)

    /** The next car article, opened ahead ([maybePrefetch]); main thread only. */
    private var prefetched: RenderedArticle.Outcome.Ready? = null
    private var prefetchedUrl: String? = null
    private var prefetchInFlight: String? = null
    private var prefetchWaiter: ((RenderedArticle.Outcome) -> Unit)? = null

    /** Until when (elapsedRealtime) the car's small line confirms the new speed; main thread only. */
    private var speedConfirmUntil = 0L
    private val clearSpeedConfirm = Runnable { syncSession() }

    /** Auto-play runs once per Android Auto connection; main thread only. */
    private var autoPlayedThisConnection = false

    /** How a car reading starts: handed from [startCarRead] to the next [startReading]. */
    private data class CarStart(
        val url: String,
        val title: String,
        val siteLabel: String,
        val resumeOffsetChars: Int,
        val intro: Boolean,
        val introChunks: Int = 0,
    )

    private val pendingCarStart = java.util.concurrent.atomic.AtomicReference<CarStart?>(null)

    /** The car reading now playing (for history and heard marks), null for phone readings. */
    @Volatile
    private var currentCarStart: CarStart? = null

    @Volatile
    private var pipeline: ChunkPipeline? = null

    private var currentChunks: List<Chunk> = emptyList()
    private var currentTitle: String = ""
    private var currentPackId: String = ""
    /** Speaker the running pipeline started with (see [checkVoiceChange]). */
    private var currentSpeakerId: Int = -1
    private var currentLang: String = "en"

    /** A voice setting changed while paused; the new voice takes over on resume. */
    @Volatile
    private var voiceChangePending = false
    private var currentHost: String = ""
    private var currentSourceUrl = ""
    private var currentReadingId = ""
    @Volatile
    private var currentDocumentId: String = ""
    @Volatile
    private var currentDocumentLocations: List<app.readly.input.pdf.PdfChunkLocation> = emptyList()
    @Volatile
    private var currentDocumentTotalPages: Int = 0
    /** Audio ms and chars synthesized so far in this document (producer writes). */
    @Volatile
    private var docAudioMs = 0.0
    @Volatile
    private var docChars = 0
    /** True once this document showed the "read as written" pronunciation notice. */
    @Volatile
    private var docSpokenNoticeShown = false

    /** True once this document showed the approximate-Persian-pronunciation notice. */
    @Volatile
    private var docPersianApproxNoticeShown = false

    /** True once this document showed the skipped-text Persian notice. */
    @Volatile
    private var docPersianSkippedNoticeShown = false

    /** Text held while Smart voice waits for the user's Ask choice. Read-anyway consumes it. */
    private data class PendingAsk(
        val title: String,
        val text: String,
        val format: SourceFormat,
        val notice: String?,
        val recommendedId: String?,
        val documentId: String = "",
        val startPage: Int = 0,
    )

    @Volatile
    private var pendingAsk: PendingAsk? = null

    /**
     * Preview generations. Each posted preview takes the next [previewSeq]; a preview is
     * cancelled once its number is at most [previewCancelSeq]. The number is taken at
     * post time (not when the task starts), so cancelling also covers previews still
     * queued on `readly-preview`, while a preview posted later runs normally.
     */
    private val previewSeq = AtomicInteger(0)
    private val previewCancelSeq = AtomicInteger(0)

    /**
     * Latest preview task on `readly-preview`, posted from the main thread and
     * awaited from `readly-read` in [cancelPreview]. Waiting on the latest task
     * covers earlier ones too: the executor is FIFO, so they finish first.
     */
    @Volatile
    private var previewTask: Future<*>? = null

    /** Name + start of the task currently on `readly-read` ("" when idle), for the watchdog. */
    private val readTaskLock = Object()
    private var readTaskName = ""
    private var readTaskStartMs = 0L

    /** Main thread only: start mark of the stuck task already warned about. */
    private var warnedTaskStart = 0L

    private val trackLock = Object()
    private var audioTrack: AudioTrack? = null
    private var trackSampleRate = 0
    private var framesWritten = 0L
    // Guarded by trackLock. A new reading starts the device only once PCM is ready.
    private var waitingForAudio = false
    private var trackPaused = false

    /** Main thread only: whether startForeground is currently in effect. */
    private var inForeground = false

    @Volatile
    private var destroyed = false

    private val focusLock = Object()
    private var focusRequest: AudioFocusRequest? = null

    /**
     * Whether we hold audio focus now. Android Auto only sends the phone's audio to the
     * car while an app holds media focus, so playing without it is silent there.
     */
    private var focusHeld = false

    /**
     * Main thread only: an audio-focus transient loss paused us, so the next gain
     * resumes. Cleared by any manual pause/resume (the user took over).
     */
    private var pausedForFocusLoss = false

    private val noisyLock = Object()
    private var noisyRegistered = false
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pauseReading()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Permanent loss: drop the request so the next play asks again.
                abandonFocus()
                pauseReading()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Not ours until GAIN: a manual play in the meantime asks again.
                synchronized(focusLock) { focusHeld = false }
                if (ReaderState.snapshot.status == ReaderStatus.READING) {
                    pausedForFocusLoss = true
                    pauseReading(clearFocusResume = false)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Only delivered when we asked to pause for prompts (setWillPauseWhenDucked);
                // otherwise the system lowers our volume under the prompt by itself.
                synchronized(focusLock) { focusHeld = false }
                if (isPauseForPromptsOn(this) && ReaderState.snapshot.status == ReaderStatus.READING) {
                    pausedForFocusLoss = true
                    pauseReading(clearFocusResume = false)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                synchronized(focusLock) { focusHeld = true }
                if (pausedForFocusLoss) {
                    pausedForFocusLoss = false
                    resumeReading()
                }
            }
        }
    }

    private val idleShutdown = Runnable {
        Log.i("Readly", "Reader idle for 10 minutes, shutting down")
        stopSelf()
    }

    /**
     * Hang watchdog: if `readly-read` has been busy on one task for over 30 s, logs it
     * with the task name (round 20: a wedged preview froze that thread with no log
     * line at all). Fires once per stuck task; a long but healthy task (a page fetch,
     * a voice download) logs once too.
     */
    private val watchdogCheck = object : Runnable {
        override fun run() {
            if (destroyed) return
            val (name, start) = synchronized(readTaskLock) { readTaskName to readTaskStartMs }
            if (name.isNotEmpty() && start != 0L) {
                val busyMs = SystemClock.elapsedRealtime() - start
                if (busyMs > WATCHDOG_BUSY_MS && start != warnedTaskStart) {
                    warnedTaskStart = start
                    Log.w("Readly", "readly-read busy on $name for ${busyMs / 1000} s")
                }
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        mainHandler = Handler(Looper.getMainLooper())
        readerExecutor = Executors.newSingleThreadExecutor { Thread(it, "readly-read") }
        preloadExecutor = Executors.newSingleThreadExecutor { Thread(it, "readly-preload") }
        previewExecutor = Executors.newSingleThreadExecutor { Thread(it, "readly-preview") }
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Reading aloud", NotificationManager.IMPORTANCE_LOW),
        )
        audioManager = getSystemService(AudioManager::class.java)
        mainHandler.postDelayed(watchdogCheck, WATCHDOG_INTERVAL_MS)
        mediaSession = MediaSession(this, "Readly").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = resumeReading()
                    override fun onPause() = pauseReading()
                    override fun onSkipToNext() = skipBy(1)
                    override fun onSkipToQueueItem(id: Long) = skipToQueueItem(id)
                    override fun onSeekTo(pos: Long) = seekToPosition(pos)
                    override fun onSkipToPrevious() = skipBy(-1)
                    override fun onStop() = handleStop()
                    override fun onCustomAction(action: String, extras: Bundle?) {
                        when (action) {
                            CUSTOM_SENTENCE_BACK -> moveBy(-1)
                            CUSTOM_SENTENCE_FORWARD -> moveBy(1)
                            CUSTOM_PLAY_NEXT -> togglePlayNext()
                            CUSTOM_SPEED -> cycleSpeed()
                            else -> Log.w("Readly", "Ignoring unknown media custom action $action")
                        }
                    }
                    override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) =
                        playFromCar(mediaId)
                    override fun onPlayFromSearch(query: String?, extras: Bundle?) =
                        playFromSearch(query)
                },
                mainHandler,
            )
            isActive = true
        }
        sessionToken = mediaSession.sessionToken
        carBrowser = CarBrowser((application as ReadlyApp).feeds, mainHandler,
            { app.readly.ui.WebsiteLayout.compact(this) }) { notifyChildrenChanged(it) }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(appearanceListener)
    }

    private val appearanceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val snap = ReaderState.snapshot
        val active = pdf
        if (active != null && snap.bookMode != null && snap.documentId == active.item.id &&
            (key == PdfFiles.bookModeKey(snap.documentId) || key == PdfFiles.KEY_AUTO_BOOK) &&
            snap.status in setOf(ReaderStatus.READING, ReaderStatus.PAUSED) &&
            active.enabled() != snap.bookMode) {
            executeRead("BOOK_MODE") {
                if (pdf !== active || active.waitingFor != 0 || pipeline == null) return@executeRead
                try {
                    val current = ReaderState.snapshot
                    openPdf(active.item.id, current.currentPage, current.pdfSourceIndex,
                        paused = current.status == ReaderStatus.PAUSED)
                } catch (error: Exception) {
                    Log.e("Readly", "Could not change Book mode", error)
                    postError(IOException(getString(R.string.pdf_read_failed)))
                }
            }
        }
        if (key == app.readly.ui.WebsiteLayout.KEY_COMPACT) {
            notifyChildrenChanged(CarBrowser.ROOT)
            notifyChildrenChanged(CarBrowser.WEBSITES)
        }
        if (key != null && (key == KEY_SMART_VOICE || key.startsWith(KEY_ACTIVE_PACK) || key.startsWith("speakerId."))) {
            // Several keys often change together (pack, then speaker): check once.
            mainHandler.removeCallbacks(voiceChangeCheck)
            mainHandler.post(voiceChangeCheck)
        }
    }

    private val voiceChangeCheck = Runnable { checkVoiceChange() }

    /**
     * Applies a changed voice setting to the reading in progress: it restarts at
     * the current sentence with the newly chosen voice and speaker. While paused,
     * the switch waits for resume so it doesn't start playing on its own.
     */
    private fun checkVoiceChange() {
        val status = ReaderState.snapshot.status
        if (status != ReaderStatus.READING && status != ReaderStatus.PAUSED) return
        if (synchronized(pipelineLock) { pipeline } == null) return
        if (status == ReaderStatus.PAUSED) {
            voiceChangePending = true
            return
        }
        applyVoiceChange()
    }

    private fun applyVoiceChange() {
        voiceChangePending = false
        executeRead("VOICE_CHANGE") {
            try {
                val chunks: List<Chunk>
                val title: String
                val packId: String
                val speaker: Int
                val lang: String
                synchronized(pipelineLock) {
                    if (pipeline == null) return@executeRead
                    chunks = currentChunks
                    title = currentTitle
                    packId = currentPackId
                    speaker = currentSpeakerId
                    lang = currentLang
                }
                if (chunks.isEmpty()) return@executeRead
                val target = SmartVoice.voiceAfterChange(
                    lang, installedPacks(), installedLangPack(lang), rtfByPack(), isSmartOn(this), activePack(this),
                )
                if (target == null) {
                    val wanted = VoiceCatalog.shortName(activePack(this))
                    val current = VoiceCatalog.byId(packId)?.let { VoiceCatalog.shortName(it) } ?: packId
                    Log.w(
                        "Readly",
                        "fallback=true attempted=voice-change lang=$lang main=${activePack(this).id} " +
                            "reason=\"chosen voice isn't downloaded or can't read this language\" taken=keep $packId",
                    )
                    val msg = getString(R.string.voice_change_kept_format, wanted, current)
                    ReaderState.update { it.copy(notice = msg) }
                    mainHandler.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                    return@executeRead
                }
                val newSpeaker = speakerIdFor(this, target.id).coerceIn(target.speakers.indices)
                if (target.id == packId && newSpeaker == speaker) return@executeRead
                Log.i("Readly", "Voice change mid-reading: $packId/$speaker → ${target.id}/$newSpeaker lang=$lang")
                val index = ReaderState.snapshot.index.coerceIn(0, chunks.size - 1)
                stopPipeline()
                startPipeline(chunks, title, index, target, lang)
                if (target.id != packId) setSmartLine(lang, target)
                val msg = getString(
                    R.string.voice_change_applied_format,
                    speakerShortName(target, newSpeaker),
                    VoiceCatalog.shortName(target),
                )
                mainHandler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                Log.e("Readly", "Couldn't switch the voice mid-reading", e)
                postError(e)
            }
        }
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        maybeAutoPlay(clientPackageName, clientUid)
        return carBrowser.root(clientPackageName, clientUid, rootHints)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) =
        carBrowser.loadChildren(parentId, result)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>, options: Bundle) {
        if (options.containsKey(BrowseRefreshRequests.EXTRA_REQUEST_AT)) {
            carBrowser.loadChildren(parentId, result, options.getLong(BrowseRefreshRequests.EXTRA_REQUEST_AT))
        } else {
            // Preserve framework pagination for ordinary phone/car subscriptions.
            super.onLoadChildren(parentId, result, options)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // The car disconnected: the next connection may auto-play again.
        autoPlayedThisConnection = false
        return super.onUnbind(intent)
    }

    /**
     * Auto-play (off by default): the first time Android Auto connects, with nothing
     * reading, start the next unheard article from the first website that has one.
     */
    private fun maybeAutoPlay(clientPackage: String, clientUid: Int) {
        val feeds = (application as ReadlyApp).feeds
        if (autoPlayedThisConnection || !feeds.isAutoPlayOn()) return
        if (clientPackage != ANDROID_AUTO_PACKAGE || !carBrowser.isTrusted(clientPackage, clientUid)) return
        val status = ReaderState.snapshot.status
        if (status != ReaderStatus.IDLE && status != ReaderStatus.FINISHED) return
        autoPlayedThisConnection = true
        carBrowser.nextUnheard { entry ->
            val now = ReaderState.snapshot.status
            if (now != ReaderStatus.IDLE && now != ReaderStatus.FINISHED) return@nextUnheard
            if (entry == null) {
                Log.i("Readly", "Auto-play: every article in your websites is heard (or none loaded)")
                return@nextUnheard
            }
            Log.i("Readly", "Auto-play: starting ${FeedSites.hostOf(entry.headline.url)}")
            carQueue = carBrowser.entriesFor(entry.listId)
                ?.let { CarQueue.at(carBrowser.listTitle(entry.listId), it, entry.headline.url) }
            startCarRead(entry)
        }
    }

    /** Android Auto picked an article or a Shuffle row: read it with [startCarRead]. */
    private fun playFromCar(mediaId: String?) {
        CarBrowser.parseShuffle(mediaId)?.let { listId ->
            val entries = carBrowser.entriesFor(listId)
            val queue = entries?.let { CarQueue.shuffled(carBrowser.listTitle(listId), it, Random.Default) }
            if (queue == null) {
                Log.e("Readly", "Android Auto Shuffle found no articles for list $listId")
                showCarError("Couldn't shuffle: open the list again so its articles load.")
                return
            }
            carQueue = queue
            startCarRead(queue.current)
            return
        }
        val parsed = CarBrowser.parseArticle(mediaId)
        if (parsed == null) {
            Log.e("Readly", "Android Auto asked to play unknown media id $mediaId")
            showCarError("Couldn't read aloud: that item isn't an article.")
            return
        }
        val (listId, url) = parsed
        val entries = carBrowser.entriesFor(listId)
        carQueue = entries?.let { CarQueue.at(carBrowser.listTitle(listId), it, url) }
        val entry = carQueue?.current ?: run {
            Log.w("Readly", "Android Auto article $url has no loaded list; ⏮ / ⏭ will move by sentence")
            val feeds = (application as ReadlyApp).feeds
            CarEntry(listId, Headline(feeds.titleFor(url) ?: FeedSites.hostOf(url), url), carBrowser.listTitle(listId))
        }
        startCarRead(entry)
    }

    /** The car's "Play next" button: flips the same setting as the phone's checkbox. */
    private fun togglePlayNext() {
        val feeds = (application as ReadlyApp).feeds
        val on = !feeds.isPlayNextOn()
        feeds.setPlayNext(on)
        Toast.makeText(this, if (on) "Play next is on" else "Play next is off", Toast.LENGTH_SHORT).show()
        if (on) mainHandler.post { maybePrefetch() }
        syncSession()
    }

    /** The car's speed button: the next of [CAR_SPEEDS], from the next sentence. */
    private fun cycleSpeed() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getFloat(KEY_SPEED, 1.0f)
        val next = CAR_SPEEDS.firstOrNull { it > current + 0.01f } ?: CAR_SPEEDS.first()
        prefs.edit().putFloat(KEY_SPEED, next).apply()
        // Shown on the car screen (a toast only appears on the phone), then cleared.
        speedConfirmUntil = SystemClock.elapsedRealtime() + SPEED_CONFIRM_MS
        mainHandler.removeCallbacks(clearSpeedConfirm)
        mainHandler.postDelayed(clearSpeedConfirm, SPEED_CONFIRM_MS)
        syncSession()
    }

    /**
     * The session's ⏮ / ⏭: the previous or next article for an Android Auto reading,
     * otherwise the previous or next sentence.
     */
    private fun skipBy(delta: Int) {
        val queue = carQueue ?: return moveBy(delta)
        val next = queue.moveBy(delta)
        if (next == null) {
            val message = if (delta > 0) "That was the last article in ${queue.title}."
            else "That was the first article in ${queue.title}."
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            return
        }
        carQueue = next
        startCarRead(next.current)
    }

    /** A tap in the car's Up next list. */
    private fun skipToQueueItem(id: Long) {
        val next = carQueue?.jumpTo(id.toInt()) ?: return
        carQueue = next
        startCarRead(next.current)
    }

    /**
     * Voice request from Android Auto or the Assistant. "Play Readly" with a paused
     * reading resumes it; otherwise [CarBrowser.search] picks the article.
     */
    private fun playFromSearch(query: String?) {
        if (query.isNullOrBlank() && ReaderState.snapshot.status == ReaderStatus.PAUSED) {
            resumeReading()
            return
        }
        carBrowser.search(query) { pick ->
            when (pick) {
                is VoiceSearch.Pick.Article -> {
                    val siteId = pick.site.id
                    carQueue = carBrowser.entriesFor(siteId)
                        ?.let { CarQueue.at(pick.site.label(), it, pick.headline.url) }
                    startCarRead(carQueue?.current ?: CarEntry(siteId, pick.headline, pick.site.label()))
                }
                is VoiceSearch.Pick.Failure -> {
                    Log.e("Readly", "Android Auto voice request found nothing: ${pick.message}")
                    val status = ReaderState.snapshot.status
                    if (status == ReaderStatus.READING || status == ReaderStatus.PAUSED) {
                        // Keep the current reading; say why nothing new started.
                        Toast.makeText(this, pick.message, Toast.LENGTH_LONG).show()
                    } else {
                        showCarError(pick.message)
                    }
                }
            }
        }
    }

    private fun showCarError(message: String) {
        ReaderState.update { it.copy(status = ReaderStatus.ERROR, currentText = "", errorMessage = message) }
        updateNotification()
    }

    /**
     * Reads an Android Auto article with the same GeckoView engine and paywall add-on
     * as the phone, without a screen ([HeadlessArticleReader]). If the engine can't
     * open the page, the in-service quick reader tries it, and the reading says so.
     * A half-heard article resumes where it stopped; a new one starts with a short
     * intro (site, title, length) when that's on. A preloaded copy is used at once.
     * Main thread only.
     */
    private fun startCarRead(entry: CarEntry) {
        val url = entry.headline.url
        val title = entry.headline.title
        val feeds = (application as ReadlyApp).feeds
        ensureForeground()
        mainHandler.removeCallbacks(idleShutdown)
        val ready = prefetched?.takeIf { prefetchedUrl == url }
        val joining = ready == null && prefetchInFlight == url
        if (!joining) cancelCarRead()
        val seq = carReadSeq.incrementAndGet()
        prefetched = null
        prefetchedUrl = null
        val resume = feeds.historyFor(url)?.takeIf { it.resumable }
        pendingCarStart.set(
            CarStart(
                url = url,
                title = title,
                siteLabel = entry.siteLabel,
                resumeOffsetChars = resume?.offsetChars ?: 0,
                intro = resume == null && feeds.isIntroOn(),
            ),
        )
        pendingRequests.incrementAndGet()
        carReadPending = true
        val host = FeedSites.hostOf(url)
        // Silence the current article now; the page can take a while to open.
        synchronized(trackLock) { audioTrack?.pause() }
        executeRead("CAR_OPEN") {
            closePdf()
            stopPipeline()
            currentDocumentId = ""
            currentDocumentLocations = emptyList()
            currentDocumentTotalPages = 0
            currentHost = host
            ReaderState.update {
                it.copy(
                    status = ReaderStatus.FETCHING,
                    title = title,
                    currentText = "Opening $host…",
                    index = 0,
                    total = 0,
                    errorMessage = null,
                    notice = null,
                    prevText = "",
                    nextText = "",
                    host = host,
                    packId = "",
                    playedChunks = 0,
                    msPerChar = 0.0,
                    remainingChars = 0,
                    totalChars = 0,
                    retryUrl = null,
                    documentId = "",
                    currentPage = 0,
                    totalPages = 0,
                )
            }
            updateNotification()
        }
        when {
            ready != null -> {
                Log.i("Readly", "Car article $host was preloaded; starting at once")
                deliverCarRead(entry, ready, seq)
            }
            joining -> {
                Log.i("Readly", "Car article $host is preloading; waiting for it")
                prefetchWaiter = { outcome -> deliverCarRead(entry, outcome, seq) }
            }
            else -> {
                val reader = carReader ?: HeadlessArticleReader(this).also { carReader = it }
                reader.read(url) { outcome -> deliverCarRead(entry, outcome, seq) }
            }
        }
    }

    /** Hands an opened car article to the reader. Main thread only. */
    private fun deliverCarRead(entry: CarEntry, outcome: RenderedArticle.Outcome, carSeq: Int) {
        if (!carReadPending) return
        // The pending request passes to the read below, which releases it.
        carReadPending = false
        val url = entry.headline.url
        when (outcome) {
            is RenderedArticle.Outcome.Ready -> {
                if (entry.listId == CarBrowser.SAVED) (application as ReadlyApp).feeds.retitleSaved(url, outcome.title)
                handleRead(outcome.text, outcome.title, SourceFormat.PLAIN.name, outcome.notice)
            }
            is RenderedArticle.Outcome.Failed -> {
                Log.w(
                    "Readly",
                    "fallback=true attempted=article-engine reason=\"${outcome.message}\" " +
                        "taken=quick-reader host=${FeedSites.hostOf(url)}",
                )
                handleReadUrl(
                    url,
                    entry.headline.title,
                    carFallbackNotice(outcome.message),
                    engineFailure = outcome.message,
                    carSeq = carSeq,
                )
            }
        }
        mainHandler.post { maybePrefetch() }
    }

    /**
     * Opens the next article in the car's list in the background (when that's on), so
     * ⏭ or Play next starts it at once and it still plays without signal. Main thread only.
     */
    private fun maybePrefetch() {
        val feeds = (application as ReadlyApp).feeds
        if (!feeds.isPrefetchOn() || carReadPending) return
        val next = carQueue?.moveBy(1)?.current ?: return
        val url = next.headline.url
        if (prefetchedUrl == url || prefetchInFlight == url) return
        val reader = carReader ?: HeadlessArticleReader(this).also { carReader = it }
        prefetched = null
        prefetchedUrl = null
        prefetchInFlight = url
        reader.read(url) { outcome ->
            prefetchInFlight = null
            val waiter = prefetchWaiter
            prefetchWaiter = null
            if (waiter != null) {
                waiter(outcome)
                return@read
            }
            when (outcome) {
                is RenderedArticle.Outcome.Ready -> {
                    prefetched = outcome
                    prefetchedUrl = url
                    Log.i("Readly", "Preloaded the next car article (${FeedSites.hostOf(url)})")
                }
                // It is opened again (and the failure shown) if you get to it.
                is RenderedArticle.Outcome.Failed ->
                    Log.w("Readly", "Preloading the next car article failed: ${outcome.message}")
            }
        }
    }

    /** Abandons an Android Auto page that is opening or preloading. Main thread only. */
    private fun cancelCarRead() {
        carReadSeq.incrementAndGet()
        pendingCarStart.set(null)
        carReader?.cancel()
        prefetchInFlight = null
        prefetchWaiter = null
        if (carReadPending) {
            carReadPending = false
            pendingRequests.decrementAndGet()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The single foreground entry point: every command starts foreground here, on
        // the main thread, so worker paths only ever call updateNotification().
        ensureForeground()
        mainHandler.removeCallbacks(idleShutdown)
        if (intent?.action in CALLER_ONLY_ACTIONS && intent?.getStringExtra(EXTRA_CALLER) != CALLER_TOKEN) {
            Log.w("Readly", "ReaderService ignoring ${intent?.action} from outside Readly")
            goIdle()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_READ_SAVED -> {
                carQueue = null
                cancelCarRead()
                pendingRequests.incrementAndGet()
                val id = intent.getStringExtra(EXTRA_READING_ID).orEmpty()
                val index = intent.getIntExtra(EXTRA_INDEX, 0)
                val fromBookmark = intent.getBooleanExtra(EXTRA_FROM_BOOKMARK, false)
                executeRead("READ_SAVED") {
                    val done = AtomicBoolean(false)
                    val finish = { if (done.compareAndSet(false, true)) pendingRequests.decrementAndGet(); Unit }
                    try {
                        closePdf()
                        val saved = app.readly.library.ReadingStore(this).use { it.reading(id) }
                        app.readly.library.BookmarkRules.validate(saved, index)
                        if (saved.url.startsWith("document:") && "#page=" in saved.url) {
                            val id = saved.url.removePrefix("document:").substringBefore("#page=")
                            val page = saved.url.substringAfter("#page=").substringBefore("&source=").toInt()
                            val source = if ("&source=" in saved.url) saved.url.substringAfter("&source=").toInt() else index
                            if (PdfImportStore(this).use { it.find(id) } != null) {
                                openPdf(id, page, source)
                                return@executeRead
                            }
                            Log.w("Readly", "fallback=true attempted=pdf_bookmark reason=removed taken=saved_page")
                            mainHandler.post { Toast.makeText(this, R.string.pdf_saved_page_only, Toast.LENGTH_LONG).show() }
                        }
                        val chunks = saved.sentences.map { Chunk(it, 0, it.length) }
                        stopPipeline()
                        currentHost = saved.host
                        currentSourceUrl = saved.url
                        val docId = saved.url.removePrefix("document:")
                            .takeIf { saved.url.startsWith("document:") && "#page=" !in saved.url && it.isNotBlank() }
                            .orEmpty()
                        val resume = resolveDocumentResume(docId, chunks, shouldResolve = index == 0 && !fromBookmark)
                        currentDocumentId = if (resume.exists) docId else ""
                        currentDocumentLocations = resume.locations
                        currentDocumentTotalPages = if (resume.exists && resume.kind == "pdf") resume.totalPages else 0
                        val startIndex = resume.startLocation?.chunkIndex ?: index
                        val choice = SmartVoice.pick(saved.language, installedPacks(), installedLangPack(saved.language),
                            rtfByPack(), isSmartOn(this), activePack(this), canAutoDownload = false)
                        val pack = when (choice) {
                            is SmartVoice.Choice.Use -> choice.pack
                            SmartVoice.Choice.MainVoice -> activePack(this)
                            else -> {
                                postError(IOException("Download a ${languageName(saved.language)} voice in Settings → Voices, then reopen this saved reading."))
                                return@executeRead
                            }
                        }
                        startPipeline(chunks, saved.title, startIndex, pack, saved.language, finish, savedReadingId = saved.id)
                        val resumeNotice = resume.startLocation?.let {
                            formatDocumentResumeNotice(resume.kind, it.page, startIndex, chunks.size)
                        }
                        if (!resumeNotice.isNullOrBlank()) {
                            ReaderState.update { it.copy(notice = resumeNotice) }
                            mainHandler.post { Toast.makeText(this, resumeNotice, Toast.LENGTH_LONG).show() }
                        }
                    } catch (error: Exception) {
                        Log.e("Readly", "Couldn't replay saved reading id=$id", error)
                        postError(IOException("Couldn't open the saved reading. Reopen your library and try again.", error))
                    } finally { finish() }
                }
            }
            ACTION_READ -> {
                carQueue = null
                cancelCarRead()
                pendingRequests.incrementAndGet()
                handleRead(
                    intent.getStringExtra(EXTRA_TEXT) ?: "",
                    intent.getStringExtra(EXTRA_TITLE) ?: "",
                    intent.getStringExtra(EXTRA_FORMAT) ?: SourceFormat.PLAIN.name,
                    intent.getStringExtra(EXTRA_NOTICE),
                    intent.getStringExtra(EXTRA_PDF_ID),
                    intent.getStringExtra(EXTRA_URL).orEmpty(),
                    intent.getStringExtra(EXTRA_DOCUMENT_ID).orEmpty(),
                    intent.getIntExtra(EXTRA_START_PAGE, 0),
                )
            }
            ACTION_READ_URL -> {
                carQueue = null
                cancelCarRead()
                pendingRequests.incrementAndGet()
                handleReadUrl(
                    intent.getStringExtra(EXTRA_URL) ?: "",
                    intent.getStringExtra(EXTRA_TITLE_HINT),
                    extraNotice = null,
                )
            }
            // On its own thread: going through readerExecutor would block the page
            // fetch behind the whole model load. A READ's ensureEngineOrThrow() then
            // waits behind this on the EngineManager's FIFO queue.
            ACTION_PRELOAD -> preloadExecutor.execute(::preloadEngine)
            ACTION_TOGGLE -> toggleReading()
            ACTION_PAUSE -> pauseReading()
            ACTION_PLAY -> resumeReading()
            ACTION_NEXT -> moveBy(1)
            ACTION_SEEK -> jumpTo { _ -> intent.getIntExtra(EXTRA_INDEX, ReaderState.snapshot.index) }
            ACTION_SEEK_PAGE -> seekToPage(intent.getIntExtra(EXTRA_PAGE, 1))
            ACTION_PREVIOUS -> moveBy(-1)
            ACTION_STOP -> handleStop()
            ACTION_READ_ANYWAY -> handleReadAnyway()
            ACTION_DOWNLOAD_VOICE -> handleDownloadVoice()
            ACTION_PREVIEW -> handlePreview(
                intent.getStringExtra(EXTRA_PREVIEW_PACK) ?: "",
                intent.getIntExtra(EXTRA_PREVIEW_SPEAKER, 0),
                intent.getStringExtra(EXTRA_PREVIEW_TEXT) ?: "",
                intent.getStringExtra(EXTRA_PREVIEW_LANGUAGE).orEmpty(),
                intent.getIntExtra(EXTRA_TRIAL, 0),
            )
            else -> Log.w("Readly", "ReaderService ignoring unknown action ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(idleShutdown)
        mainHandler.removeCallbacks(watchdogCheck)
        cancelPreview()
        cancelCarRead()
        carReader?.close()
        carReader = null
        closePdf()
        pdfExecutor.shutdown()
        readerExecutor.shutdownNow()
        preloadExecutor.shutdownNow()
        previewExecutor.shutdownNow()
        // Join playback first: the producer may be inside a synth call on readly-tts,
        // and the engine must not close under it. The readly-tts thread itself is
        // app-owned and stays alive for the system TTS service.
        stopPipeline()
        engines.closeAll()
        synchronized(trackLock) {
            try {
                audioTrack?.release()
            } catch (_: Exception) {
                // Shutting down; nothing to report to.
            }
            audioTrack = null
        }
        notificationManager.cancel(NOTIF_ID)
        abandonFocus()
        setNoisyRegistered(false)
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(appearanceListener)
        carBrowser.close()
        mediaSession.isActive = false
        mediaSession.release()
        ReaderState.update { it.copy(status = ReaderStatus.IDLE, pdfChunks = emptyList()) }
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------

    /** Runs [block] on `readly-read`, tracking its [name] for the hang watchdog. */
    private fun executeRead(name: String, block: () -> Unit) {
        readerExecutor.execute {
            synchronized(readTaskLock) {
                readTaskName = name
                readTaskStartMs = SystemClock.elapsedRealtime()
            }
            try {
                block()
            } finally {
                synchronized(readTaskLock) {
                    readTaskName = ""
                    readTaskStartMs = 0
                }
            }
        }
    }

    /** One session per open or explicit page jump. All transitions run on readly-read. */
    private inner class PdfReading(val item: PdfImportStore.Import, var startPaused: Boolean) {
        private val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        private val choice = PdfFiles.bookModeKey(item.id)
        private val detected = "pdfDetectedBook.${item.id}"
        var book: BookText? = null
        private var newlyDetected = false

        private fun automatic() = item.pageCount > 1 && prefs.getBoolean(PdfFiles.KEY_AUTO_BOOK, PdfFiles.DEFAULT_AUTO_BOOK)
        fun enabled() = prefs.getBoolean(choice, automatic() && prefs.getBoolean(detected, false))

        private fun prepareBook(text: String, ocr: Boolean): BookText? {
            val selected = enabled()
            if (!selected && (!ocr || !automatic() || prefs.contains(choice) || !BookText.mightBeBook(text))) return null
            val view = BookText(TextSanitizer.sanitize(text, SourceFormat.PLAIN, isHiddenTextOn(this@ReaderService)), ocr)
            if (!selected) {
                if (!view.looksLikeScannedBook) return null
                prefs.edit().putBoolean(detected, true).apply()
                newlyDetected = true
            }
            return view
        }

        var page = 0
        var sentence = 0
        var removedFooter = false
        @Volatile var lastWarning: String? = null
        var announcedOcr = false
        var toastNotice = true
        @Volatile var waitingFor = 0
        private val source = StoredPdfPages(this@ReaderService, item.id) { number, _ ->
            if (waitingFor == number) showLoading(number, R.string.pdf_recognizing)
        }
        val pages = PdfPageQueue(item.pageCount, pdfExecutor, source::load, source::close,
            maxEmptyPages = PdfFiles.limits(this@ReaderService).maxEmptyPages,
            bookText = ::prepareBook,
            skipPageNumbers = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PdfFiles.KEY_SKIP_PAGE_NUMBERS, PdfFiles.DEFAULT_SKIP_PAGE_NUMBERS),
            onError = { error ->
                if (!destroyed) executeRead("PDF_ERROR") {
                    if (pdf === this) pagesFailed(error)
                }
            },
            onBackgroundError = { error ->
                Log.e("Readly", "PDF background preparation or cleanup failed", error)
                mainHandler.post {
                    Toast.makeText(this@ReaderService, R.string.pdf_background_failed, Toast.LENGTH_LONG).show()
                }
            })

        private fun pagesFailed(error: Exception) {
            Log.e("Readly", "PDF page load failed page=$waitingFor", error)
            waitingFor = 0
            postError(if (error is PdfImportException) error else IOException(getString(R.string.pdf_read_failed)))
        }

        private fun showLoading(number: Int, label: Int) {
            val message = getString(label, number, item.pageCount)
            ReaderState.update {
                if (pdf !== this || waitingFor != number) it else ReaderSnapshot(
                    status = ReaderStatus.FETCHING, title = item.title, currentText = message,
                    documentId = item.id, currentPage = number, totalPages = item.pageCount,
                )
            }
            updateNotification()
        }

        fun request(number: Int, index: Int = 0, advancing: Boolean = false, backwards: Boolean = false) {
            val previous = ReaderState.snapshot
            waitingFor = number
            pages.request(number, backwards, loading = {
                waitingFor = it
                showLoading(it, R.string.pdf_extracting)
            }) delivered@{ draft ->
                if (destroyed) return@delivered
                executeRead("PDF_PAGE") {
                    if (pdf !== this || destroyed) return@executeRead
                    waitingFor = 0
                    try {
                        if (draft == null) {
                            if (!advancing) throw PdfImportException("No readable text from page $number. Check OCR settings or choose another page.")
                            Log.w("Readly", "fallback=true attempted=pdf_text reason=empty_pages taken=finish from=$number")
                            pages.close()
                            markDocumentFinished(item.id)
                            setNoisyRegistered(false)
                            ReaderState.update { previous.copy(status = ReaderStatus.FINISHED,
                                notice = "No readable text from page $number to the end of the PDF.") }
                            updateNotification()
                            goIdle()
                            return@executeRead
                        }
                        page = draft.page + 1
                        book = draft.book
                        removedFooter = draft.removedFooter
                        if (removedFooter) Log.i("Readly", "PDF omitted matching footer page=$page")
                        sentence = if (backwards) Int.MAX_VALUE else if (page == number) index else 0
                        val notes = mutableListOf<String>()
                        if (newlyDetected) {
                            notes += getString(R.string.pdf_book_detected)
                            newlyDetected = false
                        }
                        if (page != number) {
                            Log.w("Readly", "fallback=true attempted=pdf_text reason=empty_pages taken=skip from=$number to=$page")
                            notes += "Skipped pages without readable text. Reading page $page."
                        }
                        toastNotice = notes.isNotEmpty() || !announcedOcr
                        if (draft.source == PdfPageSource.OCR) {
                            announcedOcr = true
                            notes += "Page $page uses on-device OCR. Recognition may contain errors."
                        }
                        currentHost = ""
                        currentSourceUrl = "document:${item.id}"
                        Log.i("Readly", "PDF playback page=$page total=${item.pageCount}")
                        startReading(item.title, draft.text, SourceFormat.PLAIN, notes.joinToString(" ").ifBlank { null },
                            onRequestDone = {}, documentId = item.id, startPage = page)
                    } catch (error: Exception) {
                        pagesFailed(error)
                    }
                }
            }
        }

        fun playing() {
            if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(PdfFiles.KEY_READ_AHEAD, PdfFiles.DEFAULT_READ_AHEAD)) {
                pages.playing(page)
            }
        }
    }

    private fun closePdf() {
        val old = pdf
        pdf = null
        old?.pages?.close()
    }

    private fun openPdf(id: String, start: Int, sentence: Int = 0, backwards: Boolean = false, paused: Boolean = false) {
        closePdf()
        stopPipeline()
        pendingAsk = null
        synchronized(pipelineLock) { currentChunks = emptyList() }
        currentDocumentLocations = emptyList()
        val item = PdfImportStore(this).use { store ->
            store.find(id)?.takeIf { it.status == "ready" && it.kind == "pdf" }?.let(store::withPageCount)
        } ?: throw PdfImportException("This PDF is unavailable. Open the original file again.")
        currentDocumentId = id
        currentDocumentTotalPages = item.pageCount
        val resume = start == 0 && item.progress.hasResumePoint
        val number = if (resume) item.lastPage else start.coerceAtLeast(1)
        if (number !in 1..item.pageCount) throw PdfImportException("Choose a page between 1 and ${item.pageCount}.")
        (application as ReadlyApp).speechUpdates.onRead()
        val session = PdfReading(item, paused)
        pdf = session
        session.request(number, if (resume) item.lastPageSentence else sentence, backwards = backwards)
    }

    private fun handleRead(
        text: String,
        title: String,
        formatName: String,
        notice: String?,
        pdfId: String? = null,
        sourceUrl: String = "",
        documentId: String = "",
        startPage: Int = 0,
    ) {
        executeRead("READ") {
            closePdf()
            currentSourceUrl = if (documentId.isNotBlank() && sourceUrl.isBlank()) "document:$documentId" else sourceUrl
            currentHost = if (sourceUrl.isBlank()) "" else FeedSites.hostOf(sourceUrl)
            val finished = AtomicBoolean(false)
            fun finish() {
                if (finished.compareAndSet(false, true)) pendingRequests.decrementAndGet()
            }
            try {
                val format = try {
                    SourceFormat.valueOf(formatName)
                } catch (e: IllegalArgumentException) {
                    finish()
                    postError(e)
                    return@executeRead
                }
                if (documentId.isNotBlank() && pdfId == null) {
                    openPdf(documentId, startPage)
                    return@executeRead
                }
                val content = if (pdfId == null) text else PdfFiles.read(this, pdfId)
                startReading(title, content, format, notice = notice, onRequestDone = ::finish, documentId = documentId, startPage = startPage)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                finish()
            } catch (e: Exception) {
                finish()
                if (documentId.isNotBlank() && pdfId == null && e !is PdfImportException) {
                    Log.e("Readly", "Could not open PDF", e)
                    postError(IOException(getString(R.string.pdf_read_failed)))
                } else postError(e)
            } finally {
                finish()
            }
        }
    }

    /**
     * Reads [url] with the in-service quick reader. [engineFailure] is set when this is
     * the fallback after the article engine failed, so a double failure names both.
     */
    private fun handleReadUrl(
        url: String,
        titleHint: String?,
        extraNotice: String?,
        engineFailure: String? = null,
        carSeq: Int? = null,
    ) {
        executeRead("READ_URL") {
            val finished = AtomicBoolean(false)
            fun finish() {
                if (finished.compareAndSet(false, true)) pendingRequests.decrementAndGet()
            }
            fun superseded(): Boolean = carSeq != null && carReadSeq.get() != carSeq
            try {
                if (superseded()) {
                    finish()
                    return@executeRead
                }
                closePdf()
                stopPipeline()
                currentDocumentId = ""
                currentDocumentLocations = emptyList()
                currentDocumentTotalPages = 0
                val host = try {
                    URI(url).host ?: url
                } catch (_: Exception) {
                    url
                }
                currentHost = host
                currentSourceUrl = url
                // Foreground was already entered in onStartCommand; a worker-side
                // startForeground here could run after a concurrent goIdle() detached.
                ReaderState.update {
                    it.copy(
                        status = ReaderStatus.FETCHING,
                        title = titleHint.orEmpty(),
                        currentText = "Opening $host…",
                        index = 0,
                        total = 0,
                        errorMessage = null,
                        notice = null,
                        prevText = "",
                        nextText = "",
                        host = host,
                        packId = "",
                        playedChunks = 0,
                        msPerChar = 0.0,
                        remainingChars = 0,
                        totalChars = 0,
                        retryUrl = null,
                        documentId = "",
                        currentPage = 0,
                        totalPages = 0,
                    )
                }
                updateNotification()
                val sites = (application as ReadlyApp).siteRules
                sites.ensureStarted()
                // Snapshot the current catalog without waiting for any update
                // download; the refresh runs separately on readly-sites.
                val snapshot = sites.snapshotForReading()
                val usage = SiteUsage()
                val opener = if (snapshot != null) {
                    SiteFetchPolicy.opener(
                        snapshot,
                        usage,
                        ArticleFetcher::httpUrlOpenerWithHeaders,
                    )
                } else {
                    ArticleFetcher::httpUrlOpener
                }
                val doc = ArticleFetcher(
                    opener,
                    siteRules = snapshot,
                    siteUsage = usage,
                    readHiddenText = isHiddenTextOn(this),
                ).fetch(url)
                val siteNotice = when {
                    snapshot != null && usage.applied() -> {
                        sites.onRead()
                        val state = sites.siteUiState()
                        SiteUpdateCoordinator.readingNotice(
                            usage.noticeHost(),
                            snapshot.version(),
                            usage.partialApplied,
                            if (usage.legacyUsed) usage.legacyVersion else null,
                            state.base.startupNotice,
                            state.base.warning,
                            state.base.lastError,
                        )
                    }
                    snapshot == null -> sites.uiState().startupError
                    else -> null
                }
                // Articles bring their own title; fetched text/markdown falls back
                // to the shared headline when there is one.
                val title = if (doc.format == SourceFormat.HTML) {
                    doc.title
                } else {
                    titleHint?.takeIf { it.isNotBlank() } ?: doc.title
                }
                val notice = listOfNotNull(extraNotice, doc.notice, siteNotice)
                    .joinToString(" ").takeIf { it.isNotBlank() }
                if (superseded()) {
                    finish()
                    return@executeRead
                }
                startReading(title, doc.text, doc.format, notice, ::finish)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                finish()
            } catch (e: Exception) {
                finish()
                if (superseded()) return@executeRead
                // A failed eligible link keeps its exact source URL for the
                // user-invoked browser fallback; anything else clears it.
                val error = if (engineFailure == null) {
                    e
                } else {
                    val quickFailure = e.message ?: e.javaClass.simpleName
                    Log.e(
                        "Readly",
                        "Car article failed in both readers for $url: engine=\"$engineFailure\" quick=\"$quickFailure\"",
                        e,
                    )
                    IOException(CarErrorFormatter.combinedFailure(engineFailure, quickFailure), e)
                }
                postError(error, SiteBrowserPolicy.retryUrlForFailure(url))
            } finally {
                finish()
            }
        }
    }

    /**
     * Sanitizes [text], picks a voice with Smart voice, chunks it and starts the
     * pipeline, replacing any current reading. Runs on `readly-read`. [notice] is
     * shown on the main screen and Toasted once reading starts. [onRequestDone] is
     * invoked exactly once when the request starts a pipeline, asks, or ends empty
     * (before any idle transition). [forceMain] reads with the main voice without
     * asking (the Ask notification's "Read anyway"). [approvedDownloadId] is a
     * voice the user agreed to download from the Ask prompt: when it covers the
     * detected language it is downloaded (any size, any network) and read with.
     */
    private fun startReading(
        title: String,
        text: String,
        format: SourceFormat,
        notice: String?,
        onRequestDone: () -> Unit,
        forceMain: Boolean = false,
        approvedDownloadId: String? = null,
        documentId: String = "",
        startPage: Int = 0,
    ) {
        if (pdf == null) (application as ReadlyApp).speechUpdates.onRead()
        stopPipeline()
        pendingAsk = null
        currentDocumentId = ""
        currentDocumentLocations = emptyList()
        currentDocumentTotalPages = 0
        // A car reading (from startCarRead) brings its resume point and intro; any
        // other reading is a phone reading with no car history.
        val carStart = pendingCarStart.getAndSet(null)
        currentCarStart = null
        ReaderState.update { it.copy(notice = null, smartLine = null) }
        val book = pdf?.takeIf { it.item.id == documentId }?.book
        val clean = book?.source ?: TextSanitizer.sanitize(text, format, isHiddenTextOn(this))
        val detected = LanguageDetector.detect(this, book?.text ?: clean)
        val lang = detected.lang
        val smartOn = isSmartOn(this)
        val mainPack = activePack(this)
        val mainInstalled =
            VoiceModelStore(mainPack, voicesDir(), VoiceModelStore::httpUrlOpener).isInstalled()
        if (forceMain) {
            Log.i(
                "Readly",
                "Smart voice: lang=$lang (conf ${detected.confidence}, ${detected.source}) " +
                    "→ ReadAnyway ${mainPack.id}",
            )
            if (SmartVoice.needsMissingMain(SmartVoice.Choice.MainVoice, mainPack, mainInstalled)) {
                showMissingMain(title, lang, mainPack, onRequestDone)
                return
            }
            startWithPack(title, clean, lang, mainPack, notice, onRequestDone, carStart, documentId, startPage)
            return
        }
        val approved = approvedDownloadId?.let { VoiceCatalog.byId(it) }
        if (approvedDownloadId != null) {
            if (approved != null && approved.downloadable && lang in approved.languages()) {
                Log.i("Readly", "Smart voice: lang=$lang → approved download ${approved.id}")
                if (VoiceModelStore(approved, voicesDir(), VoiceModelStore::httpUrlOpener).isInstalled()) {
                    setSmartLine(lang, approved)
                    startWithPack(title, clean, lang, approved, notice, onRequestDone, carStart, documentId, startPage)
                } else {
                    autoDownloadAndRead(title, text, clean, lang, format, notice, approved, onRequestDone, documentId, startPage)
                }
                return
            }
            Log.w(
                "Readly",
                "fallback=true attempted=approved-download pack=$approvedDownloadId lang=$lang " +
                    "reason=\"pack missing or doesn't cover the language\" taken=smart-voice-pick",
            )
        }
        val explicit = installedLangPack(lang)
        val recommended = SmartVoice.recommendedPack(lang)
        val canAuto = isAutoDownloadOn(this) && !isMetered() && !isInstallRunning()
        val choice = SmartVoice.pick(
            lang, installedPacks(), explicit, rtfByPack(), smartOn,
            mainPack, recommended, canAuto,
        )
        Log.i(
            "Readly",
            "Smart voice: lang=$lang (conf ${detected.confidence}, ${detected.source}) " +
                "→ ${describe(choice, mainPack)}",
        )
        if (SmartVoice.needsMissingMain(choice, mainPack, mainInstalled)) {
            showMissingMain(title, lang, mainPack, onRequestDone)
            return
        }
        when (choice) {
            is SmartVoice.Choice.Use -> {
                setSmartLine(lang, choice.pack)
                startWithPack(title, clean, lang, choice.pack, notice, onRequestDone, carStart, documentId, startPage)
            }
            SmartVoice.Choice.MainVoice -> {
                val langNotice = if (!smartOn && (lang == "fa" || lang == "ar") && explicit == null) {
                    val name = langName(lang)
                    Log.w("Readly", "Text looks $name but no $name voice is selected; using the main voice")
                    "This text looks $name, but no $name voice is selected. " +
                        "Open Change voice pack → Piper → Language: $name to pick one."
                } else {
                    null
                }
                startWithPack(
                    title, clean, lang, mainPack,
                    listOfNotNull(notice, langNotice).joinToString(" ").takeIf { it.isNotBlank() },
                    onRequestDone,
                    carStart,
                    documentId,
                    startPage,
                )
            }
            is SmartVoice.Choice.AutoDownload ->
                autoDownloadAndRead(title, text, clean, lang, format, notice, choice.pack, onRequestDone, documentId, startPage)
            is SmartVoice.Choice.Ask ->
                showAsk(title, text, format, notice, lang, choice.pack, onRequestDone, documentId, startPage)
        }
    }

    /** Chunks [clean] and starts the pipeline with [docPack], or reports empty. */
    private fun startWithPack(
        title: String,
        clean: String,
        lang: String,
        docPack: VoicePack,
        notice: String?,
        onRequestDone: () -> Unit,
        carStart: CarStart? = null,
        documentId: String = "",
        startPage: Int = 0,
    ) {
        val session = pdf?.takeIf { it.item.id == documentId }
        val original = SentenceChunker.chunk(clean, lang)
        val filtered = session?.book?.sentences(original)
        val body = filtered?.map { it.value } ?: original
        if (body.isEmpty()) {
            showEmpty(title, clean.length, onRequestDone)
            return
        }
        // A half-heard car article or previously started PDF picks up at the statement
        // it stopped on; content that changed starts over.
        var startIndex = 0
        var resumeNotice: String? = null
        var activeDocumentId = ""
        var docLocations: List<app.readly.input.pdf.PdfChunkLocation> = emptyList()
        var docTotalPages = 0
        if (session != null) {
            activeDocumentId = documentId
            docTotalPages = session.item.pageCount
            // Resume and bookmarks refer to the original split, independent of Book mode.
            val requested = session.sentence
            val pastFooter = session.removedFooter && requested == original.size
            val pastNotes = filtered != null && requested in original.indices && requested > filtered.last().index
            if ((pastFooter || pastNotes) && session.page < docTotalPages) {
                Log.i("Readly", "PDF resume past omitted text page=${session.page}")
                session.request(session.page + 1, advancing = true)
                onRequestDone()
                return
            }
            startIndex = filtered?.indexOfFirst { it.index >= requested }?.takeIf { it >= 0 }
                ?: requested.coerceIn(body.indices)
            if (session.sentence in 1 until Int.MAX_VALUE) {
                resumeNotice = "Resuming on page ${session.page}, sentence ${startIndex + 1}."
            }
            var offset = 0
            docLocations = body.mapIndexed { index, chunk ->
                app.readly.input.pdf.PdfChunkLocation(index, session.page, filtered?.get(index)?.index ?: index, offset).also { offset += chunk.text.length }
            }
        } else if (documentId.isNotBlank()) {
            val resume = resolveDocumentResume(documentId, body, startPage = startPage)
            if (resume.exists) {
                activeDocumentId = documentId
                docLocations = resume.locations
                docTotalPages = if (resume.kind == "pdf") resume.totalPages else 0
                val resumed = resume.startLocation
                if (resumed != null) {
                    startIndex = resumed.chunkIndex
                    resumeNotice = if (resume.explicitStartPage > 0) {
                        if (resume.explicitStartPage > 1 || resumed.page > 1) {
                            if (resumed.page != resume.explicitStartPage) {
                                "Page ${resume.explicitStartPage} had no readable text; starting from page ${resumed.page} (sentence ${startIndex + 1} of ${body.size})."
                            } else {
                                "Starting from page ${resumed.page} (sentence ${startIndex + 1} of ${body.size})."
                            }
                        } else {
                            null
                        }
                    } else {
                        formatDocumentResumeNotice(resume.kind, resumed.page, startIndex, body.size)
                    }
                }
            }
        } else if (carStart != null && carStart.resumeOffsetChars > 0) {
            val lengths = body.map { it.text.length }
            if (carStart.resumeOffsetChars < lengths.sum()) {
                startIndex = ReadingProgress.indexAt(lengths, carStart.resumeOffsetChars.toLong(), 1.0)
                resumeNotice = "Picking up where you left off (sentence ${startIndex + 1} of ${body.size})."
            } else {
                Log.w(
                    "Readly",
                    "fallback=true attempted=resume reason=\"article is shorter than the saved point\" " +
                        "taken=start-over host=${FeedSites.hostOf(carStart.url)}",
                )
                resumeNotice = "This article changed since you last listened, so it starts from the beginning."
            }
        }
        // The spoken intro is English, so other languages skip it.
        val intro = if (carStart?.intro == true && lang == "en") {
            SentenceChunker.chunk(carIntro(carStart, title, clean.length, docPack), lang)
        } else {
            emptyList()
        }
        if (carStart != null) { currentSourceUrl = carStart.url; currentHost = FeedSites.hostOf(carStart.url) }
        currentCarStart = carStart?.copy(introChunks = intro.size)
        currentDocumentId = activeDocumentId
        currentDocumentLocations = docLocations
        currentDocumentTotalPages = docTotalPages
        val previousWarning = session?.lastWarning
        session?.lastWarning = null
        val combinedNotice = listOfNotNull(previousWarning, notice, resumeNotice).joinToString(" ").ifBlank { null }
        if (session != null) ReaderState.update { it.copy(notice = combinedNotice) }
        startPipeline(intro + body, title, startIndex, docPack, lang, onRequestDone)
        if (!combinedNotice.isNullOrBlank()) {
            if (session == null) ReaderState.update { it.copy(notice = combinedNotice) }
            if (session == null || (session.toastNotice && previousWarning == null)) {
                mainHandler.post { Toast.makeText(this, combinedNotice, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private data class DocumentResume(
        val exists: Boolean = false,
        val locations: List<app.readly.input.pdf.PdfChunkLocation> = emptyList(),
        val startLocation: app.readly.input.pdf.PdfChunkLocation? = null,
        val kind: String = "pdf",
        val totalPages: Int = 0,
        val explicitStartPage: Int = 0,
    )

    private fun resolveDocumentResume(
        docId: String,
        chunks: List<Chunk>,
        shouldResolve: Boolean = true,
        startPage: Int = 0,
    ): DocumentResume {
        if (docId.isBlank()) return DocumentResume()
        return try {
            val (pages, item) = app.readly.input.pdf.PdfImportStore(this).use { store ->
                store.pages(docId) to store.find(docId)
            }
            if (item == null) return DocumentResume()
            val locations = app.readly.input.pdf.PdfText.locateChunks(pages, chunks, isHiddenTextOn(this))
            val totalPages = maxOf(item.pageCount, pages.maxOfOrNull { it.page + 1 } ?: 0, locations.maxOfOrNull { it.page } ?: 0)
            if (startPage > 0) {
                val target = app.readly.input.pdf.PdfText.resolveStartPage(startPage, locations)
                return DocumentResume(
                    exists = true,
                    locations = locations,
                    startLocation = target,
                    kind = item.kind,
                    totalPages = totalPages,
                    explicitStartPage = startPage,
                )
            }
            val resumed = if (shouldResolve) {
                app.readly.input.pdf.PdfText.resolveResume(item.progress, locations, chunks)
            } else {
                null
            }
            DocumentResume(exists = true, locations = locations, startLocation = resumed, kind = item.kind, totalPages = totalPages, explicitStartPage = 0)
        } catch (e: Exception) {
            Log.e("Readly", "Couldn't load saved PDF reading progress for $docId", e)
            DocumentResume()
        }
    }

    private fun formatDocumentResumeNotice(kind: String, page: Int, startIndex: Int, total: Int): String =
        if (kind == "image") {
            "Picking up where you left off (sentence ${startIndex + 1} of $total)."
        } else {
            "Picking up where you left off (page $page, sentence ${startIndex + 1} of $total)."
        }

    /**
     * "From Forbes. Can you trust AI? About 6 minutes." The length uses [docPack]'s pace
     * measured on earlier readings; with none yet, the length is left out.
     */
    private fun carIntro(car: CarStart, title: String, chars: Int, docPack: VoicePack): String {
        val pace = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat(paceKey(docPack.id), 0f)
        val minutes = if (pace > 0f) ((chars * pace) / 60_000f).roundToInt().coerceAtLeast(1) else null
        val heading = title.ifBlank { car.title }.trim().trimEnd('.', '!', '?')
        return listOfNotNull(
            car.siteLabel.takeIf { it.isNotBlank() }?.let { "From $it." },
            heading.takeIf { it.isNotBlank() }?.let { "$it." },
            minutes?.let { if (it == 1) "About 1 minute." else "About $it minutes." },
        ).joinToString(" ")
    }

    /** Saves how far a car article got (body characters, never the intro). */
    private fun recordCarProgress(car: CarStart, chunks: List<Chunk>, index: Int) {
        val bodyStart = car.introChunks.coerceAtMost(chunks.size)
        val offset = if (index <= bodyStart) 0 else chunks.subList(bodyStart, index).sumOf { it.text.length }
        val bodyChars = chunks.drop(bodyStart).sumOf { it.text.length }
        try {
            (application as ReadlyApp).feeds.recordProgress(
                car.url, ReaderState.snapshot.title.ifBlank { car.title }, car.siteLabel, offset, bodyChars,
            )
        } catch (e: Exception) {
            Log.e("Readly", "Saving car listening progress failed for ${FeedSites.hostOf(car.url)}", e)
        }
    }

    private fun showEmpty(title: String, inChars: Int, onRequestDone: () -> Unit) {
        val message =
            "Nothing to read: the text was empty after removing formatting, " +
            "links and symbols."
        Log.w("Readly", "READ produced no chunks ($inChars chars in)")
        terminalError(title, message, onRequestDone)
    }

    /**
     * The choice needs the main voice but it isn't installed (Persian-only
     * setup reading another language). Points at Voices instead of starting.
     */
    private fun showMissingMain(
        title: String,
        lang: String,
        mainPack: VoicePack,
        onRequestDone: () -> Unit,
    ) {
        val message = "This text looks ${langName(lang)}, but no voice for it is installed. " +
            "Open Voices to download one."
        Log.w("Readly", "lang=$lang main voice ${mainPack.id} is not installed: $message")
        terminalError(title, message, onRequestDone)
    }

    /**
     * A read that can't start for lack of a voice: shows [message] verbatim on
     * the main screen and as a Toast (unlike [postError], no exception prefix).
     */
    private fun terminalError(title: String, message: String, onRequestDone: () -> Unit) {
        pdf?.pages?.close()
        ReaderState.update {
            it.copy(
                status = ReaderStatus.ERROR,
                title = title,
                currentText = "",
                index = 0,
                total = 0,
                retryUrl = null,
                errorMessage = message,
                notice = null,
                smartLine = null,
                prevText = "",
                nextText = "",
                host = "",
                packId = "",
                playedChunks = 0,
                msPerChar = 0.0,
                remainingChars = 0,
                totalChars = 0,
                documentId = "",
                currentPage = 0,
                totalPages = 0,
            )
        }
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        updateNotification()
        onRequestDone()
        goIdle()
    }

    private fun describe(choice: SmartVoice.Choice, mainPack: VoicePack): String = when (choice) {
        is SmartVoice.Choice.Use -> "Use ${choice.pack.id}"
        is SmartVoice.Choice.AutoDownload -> "AutoDownload ${choice.pack.id}"
        is SmartVoice.Choice.Ask -> "Ask ${choice.pack?.id ?: "none"}"
        SmartVoice.Choice.MainVoice -> "MainVoice ${mainPack.id}"
    }

    /** Shows `Smart voice: <Language> → <shortName>` on the main screen. */
    private fun setSmartLine(lang: String, pack: VoicePack) {
        val line = getString(R.string.smart_line_format, languageName(lang), VoiceCatalog.shortName(pack))
        ReaderState.update { it.copy(smartLine = line) }
    }

    /**
     * Downloads [pack] with the single shared [InstallTask], then reads with it.
     * Runs on `readly-read`. Failures Toast the exact text and fall back to asking.
     */
    private fun autoDownloadAndRead(
        title: String,
        text: String,
        clean: String,
        lang: String,
        format: SourceFormat,
        notice: String?,
        pack: VoicePack,
        onRequestDone: () -> Unit,
        documentId: String = "",
        startPage: Int = 0,
    ) {
        val chunks = SentenceChunker.chunk(clean, lang)
        if (chunks.isEmpty()) {
            showEmpty(title, clean.length, onRequestDone)
            return
        }
        val display = languageName(lang)
        ReaderState.update {
            it.copy(
                status = ReaderStatus.FETCHING,
                title = title,
                currentText = "Downloading a $display voice (${pack.sizeMb} MB)…",
                downloadPercent = 0,
                index = 0,
                total = 0,
                retryUrl = null,
                errorMessage = null,
                notice = null,
                prevText = "",
                nextText = "",
                host = currentHost,
                packId = "",
                playedChunks = 0,
                msPerChar = 0.0,
                remainingChars = 0,
                totalChars = 0,
                documentId = "",
                currentPage = 0,
                totalPages = 0,
            )
        }
        updateNotification()
        val error = runSharedInstall(pack, display)
        if (error != null) {
            val message = "Voice download failed: ${error.javaClass.name}: ${error.message}"
            Log.e("Readly", "$message (${pack.id})", error)
            mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
            showAsk(title, text, format, notice, lang, pack, onRequestDone, documentId, startPage)
            return
        }
        setSmartLine(lang, pack)
        startWithPack(title, clean, lang, pack, notice, onRequestDone, documentId = documentId, startPage = startPage)
    }

    /**
     * Runs [pack]'s install on the shared app-wide task and waits. Returns null on
     * success, the failure otherwise. Callers checked [isInstallRunning] first, so a
     * live task here means a race (also returned as a failure to ask instead).
     */
    private fun runSharedInstall(pack: VoicePack, display: String): Exception? {
        val app = application as ReadlyApp
        if (app.installTask?.isDone == false) {
            return IOException("another voice is already downloading")
        }
        val store = VoiceModelStore(pack, voicesDir(), VoiceModelStore::httpUrlOpener)
        val done = CountDownLatch(1)
        // Written on the main thread, read after the latch: the latch guarantees visibility.
        var failure: Exception? = null
        var lastPercent = -1
        val task = InstallTask(store) { finished ->
            if (app.installTask === finished) app.installTask = null
        }
        task.listener = object : InstallTask.Listener {
            override fun onProgress(stage: app.readly.model.InstallStage, bytesDone: Long, bytesTotal: Long) {
                if (bytesTotal <= 0) return
                val percent = (bytesDone * 100 / bytesTotal).toInt().coerceIn(0, 100)
                if (percent == lastPercent) return
                lastPercent = percent
                ReaderState.update {
                    if (it.status != ReaderStatus.FETCHING) {
                        it
                    } else {
                        it.copy(
                            currentText = "Downloading a $display voice (${pack.sizeMb} MB)… $percent%",
                            downloadPercent = percent,
                        )
                    }
                }
            }
            override fun onDone() {
                done.countDown()
            }
            override fun onCancelled() {
                failure = IOException("voice download was cancelled")
                done.countDown()
            }
            override fun onError(e: Exception) {
                failure = e
                done.countDown()
            }
        }
        app.installTask = task
        try {
            task.run()
        } catch (e: Exception) {
            // InstallTask.run already reported via the listener; the latch still trips.
            if (failure == null) failure = e
            while (done.count > 0) done.countDown()
        }
        try {
            // Main-thread callbacks trip the latch; the looper is always alive here.
            while (!done.await(5, TimeUnit.SECONDS)) {
                if (destroyed || Thread.currentThread().isInterrupted) {
                    task.cancel()
                    Thread.currentThread().interrupt()
                    return IOException("voice download was interrupted")
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            task.cancel()
            return IOException("voice download was interrupted")
        }
        if (failure == null && !store.isInstalled()) {
            failure = IOException("voice install finished but files are missing")
        }
        return failure
    }

    /**
     * Asks which voice to download: holds [text] in [pendingAsk], shows the Ask
     * notification and the same message as the main-screen notice. Nothing plays.
     */
    private fun showAsk(
        title: String,
        text: String,
        format: SourceFormat,
        notice: String?,
        lang: String,
        recommended: VoicePack?,
        onRequestDone: () -> Unit,
        documentId: String = "",
        startPage: Int = 0,
    ) {
        pdf?.pages?.pause()
        pendingAsk = PendingAsk(title, text, format, notice, recommended?.id, documentId, startPage)
        val display = languageName(lang)
        val ask = if (recommended != null) {
            "This text is in $display. Download a $display voice (${recommended.sizeMb} MB)?"
        } else {
            "This text is in $display. No $display voice is available yet."
        }
        val combined = listOfNotNull(notice?.takeIf { it.isNotBlank() }, ask).joinToString(" ")
        ReaderState.update {
            it.copy(
                status = ReaderStatus.ASK,
                askPackId = recommended?.id,
                title = title,
                currentText = "",
                index = 0,
                total = 0,
                retryUrl = null,
                errorMessage = null,
                notice = combined,
                smartLine = null,
                prevText = "",
                nextText = "",
                host = "",
                packId = "",
                playedChunks = 0,
                msPerChar = 0.0,
                remainingChars = 0,
                totalChars = 0,
                documentId = "",
                currentPage = 0,
                totalPages = 0,
            )
        }
        mainHandler.post {
            Toast.makeText(this, ask, Toast.LENGTH_LONG).show()
        }
        updateNotification()
        onRequestDone()
        goIdle()
    }

    /** The Ask prompt's "Download": downloads the recommended voice, then reads the held text. */
    private fun handleDownloadVoice() {
        executeRead("DOWNLOAD_VOICE") {
            try {
                val held = pendingAsk ?: run {
                    Log.w("Readly", "Download tapped with nothing held; ignoring")
                    mainHandler.post { Toast.makeText(this, "Nothing is waiting for a voice any more. Start the reading again.", Toast.LENGTH_LONG).show() }
                    return@executeRead
                }
                val packId = held.recommendedId ?: run {
                    Log.w("Readly", "Download tapped but no voice is recommended; ignoring")
                    mainHandler.post { Toast.makeText(this, "No voice is available to download for this language yet.", Toast.LENGTH_LONG).show() }
                    return@executeRead
                }
                if (isInstallRunning()) {
                    val message = "Another voice is already downloading. Try again when it finishes."
                    Log.w("Readly", "Download of $packId refused: another install is running")
                    mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
                    return@executeRead
                }
                pendingAsk = null
                pendingRequests.incrementAndGet()
                val finished = AtomicBoolean(false)
                fun finish() {
                    if (finished.compareAndSet(false, true)) pendingRequests.decrementAndGet()
                }
                try {
                    if (held.documentId.isNotBlank()) {
                        currentSourceUrl = "document:${held.documentId}"
                        currentHost = ""
                    }
                    startReading(
                        held.title, held.text, held.format, held.notice, ::finish,
                        approvedDownloadId = packId,
                        documentId = held.documentId,
                        startPage = held.startPage,
                    )
                } finally {
                    finish()
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                postError(e)
            }
        }
    }

    /** The Ask notification's "Read anyway": reads the held text with the main voice. */
    private fun handleReadAnyway() {
        executeRead("READ_ANYWAY") {
            try {
                val held = pendingAsk ?: run {
                    Log.w("Readly", "Read-anyway tapped with nothing held; ignoring")
                    return@executeRead
                }
                pendingAsk = null
                pendingRequests.incrementAndGet()
                val finished = AtomicBoolean(false)
                fun finish() {
                    if (finished.compareAndSet(false, true)) pendingRequests.decrementAndGet()
                }
                try {
                    if (held.documentId.isNotBlank()) {
                        currentSourceUrl = "document:${held.documentId}"
                        currentHost = ""
                    }
                    startReading(
                        held.title, held.text, held.format, held.notice, ::finish,
                        forceMain = true,
                        documentId = held.documentId,
                        startPage = held.startPage,
                    )
                } finally {
                    finish()
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                postError(e)
            }
        }
    }

    /**
     * Plays a short speaker preview through the shared AudioTrack. Runs on
     * `readly-preview`, never on `readly-read`: a new READ cancels an in-flight
     * preview instead of queueing behind it ([cancelPreview]), waiting at most
     * 300 ms for the cancelled task's `finally` so its track flush can't clip
     * the new reading. Title and index are untouched; the previous status is
     * restored afterwards (PAUSED stays PAUSED), unless a READ took over meanwhile.
     */
    private fun handlePreview(packId: String, speakerId: Int, text: String, language: String, token: Int) {
        val mySeq = previewSeq.incrementAndGet()
        previewTask = previewExecutor.submit {
            val isCancelled = { mySeq <= previewCancelSeq.get() || liveTrial.get() != token }
            try {
                // A READ posted after this preview owns the track from here: leave
                // the status alone, it is already showing the new reading.
                if (destroyed || mySeq <= previewCancelSeq.get()) return@submit
                val snap = ReaderState.snapshot
                if (isCancelled()) {
                    if (snap.status == ReaderStatus.IDLE || snap.status == ReaderStatus.FINISHED) goIdle()
                    return@submit
                }
                if (snap.status in setOf(ReaderStatus.READING, ReaderStatus.FETCHING, ReaderStatus.LOADING_VOICE)) {
                    mainHandler.post {
                        Toast.makeText(this, R.string.preview_busy, Toast.LENGTH_LONG).show()
                    }
                    return@submit
                }
                val pack = VoiceCatalog.byId(packId)
                if (pack == null || text.isBlank() || (language.isNotBlank() && language !in pack.languages())) {
                    previewError(
                        packId,
                        IllegalStateException("Unknown voice pack $packId"),
                    )
                    return@submit
                }
                // A READ may have started while this preview was queued. Every READ sets
                // the cancel flag before it ever posts READING, so bailing here keeps
                // the restore below from landing after the READ takes over.
                if (isCancelled()) return@submit
                val sid = speakerId.coerceIn(pack.speakers.indices)
                val name = ReadingVoices.speakerName(pack, sid)
                val prevStatus = snap.status
                val prevText = snap.currentText
                ReaderState.update {
                    it.copy(
                        status = ReaderStatus.PREVIEWING,
                        currentText = getString(R.string.previewing_format, name),
                    )
                }
                updateNotification()
                try {
                    playPreviewAudio(pack, text, sid, ReadingVoices.readingLanguage(language, pack), isCancelled)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@submit
                } catch (e: Exception) {
                    // A READ that cancelled this preview reports its own errors.
                    if (isCancelled()) {
                        Log.w("Readly", "Preview ${pack.id} failed after cancel; ignoring", e)
                    } else {
                        previewError(pack.id, e)
                    }
                    return@submit
                } finally {
                    // A concurrent preload failure may have set ERROR meanwhile, and a
                    // new READ may have taken over; only restore when the preview
                    // status is still ours. The check runs on the main thread, where
                    // every status change is serialized: reading the status here and
                    // restoring later could pause under a live reading and wedge its
                    // consumer.
                    mainHandler.post {
                        if (destroyed || ReaderState.snapshot.status != ReaderStatus.PREVIEWING) {
                            return@post
                        }
                        ReaderState.update { it.copy(status = prevStatus, currentText = prevText) }
                        if (prevStatus == ReaderStatus.PAUSED) {
                            synchronized(trackLock) { audioTrack?.pause() }
                        }
                        updateNotification()
                        // A paused reading session stays foreground; anything else
                        // detaches (a no-op while a request is live).
                        if (prevStatus != ReaderStatus.PAUSED) goIdle()
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                // A READ that cancelled this preview reports its own errors.
                if (isCancelled()) {
                    Log.w("Readly", "Preview $packId failed after cancel; ignoring", e)
                } else {
                    previewError(packId, e)
                }
            }
        }
    }

    /**
     * Cancels the in-flight preview, if any; the next READ owns the track from here.
     * Also waits (up to 300 ms) for the cancelled task's `finally`, which flushes
     * the track: without the wait it can run after the new pipeline's first writes
     * and clip the start of the shared text (round 21). Never waits on the main
     * thread (onDestroy also calls this); there the flag alone suffices because
     * the track is released right after.
     */
    private fun cancelPreview() {
        previewCancelSeq.set(previewSeq.get())
        if (Looper.myLooper() == Looper.getMainLooper()) return
        awaitPreviewDone(previewTask, PREVIEW_CANCEL_TIMEOUT_MS) {
            Log.w("Readly", "Timed out waiting for the cancelled preview to finish")
        }
    }

    /**
     * Synthesizes [text] and plays it through the shared track, then drains it.
     * [isCancelled] aborts the synth, the write loop and the drain loop; every exit
     * path after the track is touched flushes it and resets the shared frame
     * accounting, so the reader's drain math stays consistent.
     */
    private fun playPreviewAudio(
        pack: VoicePack,
        text: String,
        speakerId: Int,
        lang: String,
        isCancelled: () -> Boolean,
    ) {
        val speed = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getFloat(KEY_SPEED, 1.0f).coerceIn(0.25f, 4.0f)
        val rate = engines.preload(pack.id)
        val spoken = SpokenText.forVoice(text, lang, normalizeOptions(this))
        val notice = when (spoken.notice) {
            SpokenNotice.APPROXIMATE_PERSIAN -> R.string.persian_approximate_notice
            SpokenNotice.SKIPPED_TEXT -> R.string.persian_skipped_notice
            null -> if (spoken.degraded) R.string.pronunciation_degraded_notice else null
        }
        if (notice != null) {
            Log.w("Readly", "fallback=true attempted=voice-test pack=${pack.id} " +
                "reason=${spoken.notice ?: "normalization"} taken=adjusted-text")
            mainHandler.post {
                if (!isCancelled()) Toast.makeText(this, notice, Toast.LENGTH_LONG).show()
            }
        }
        if (isCancelled() || spoken.text.isBlank()) return
        val audio = engines.synthesize(pack.id, spoken.text, speakerId, speed, lang, isStopped = isCancelled)
        if (isCancelled()) return
        check(audio.isNotEmpty()) { "Preview produced no audio" }
        val track = ensureTrack(rate)
        // A READ owns the track from here; don't touch it (a flush would drop the new
        // reading's first audio).
        if (isCancelled()) return
        // Flush first: a paused session may hold stale queued audio, and the head must
        // read 0 so the drain target below measures exactly this preview. Dropping the
        // queued half-second means resume skips it; playing it first would cut the
        // preview short instead.
        resetTrack(track)
        track.play()
        try {
            // The head advances during blocking writes, so capture it BEFORE writing:
            // measuring it after overshoots, and the drain then loops forever once
            // playback stops (round 20 hang).
            val startHead = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val target = DrainLoop.drainTarget(startHead, audio.size.toLong())
            val deadlineMs = maxOf(3_000L, audio.size * 1_000L / rate + 2_000)
            val startMs = SystemClock.elapsedRealtime()
            var offset = 0
            // Non-blocking: a blocking write on a paused-full track never returns, and
            // STOP pauses the track from the main thread. Cancellation then always lands
            // within one 10 ms sleep.
            while (offset < audio.size) {
                if (isCancelled()) return
                val n = track.write(audio, offset, audio.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                if (n < 0) throw IOException("AudioTrack.write failed with error $n")
                if (n == 0) {
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                    continue
                }
                offset += n
            }
            while (true) {
                if (isCancelled()) return
                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                val elapsed = SystemClock.elapsedRealtime() - startMs
                if (DrainLoop.isDrained(head, target, elapsed, deadlineMs)) {
                    if (elapsed >= deadlineMs) {
                        Log.w(
                            "Readly",
                            "Playback drain timed out after $elapsed ms (head=$head, target=$target)",
                        )
                    }
                    return
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        } finally {
            resetTrack(track)
        }
    }

    /**
     * Drops everything queued on [track] and zeroes the shared frame accounting,
     * atomically under [trackLock]. [cancelPreview] waits for the cancelled
     * preview's `finally`, so this reset normally lands before the new pipeline's
     * first writes; if that wait timed out, the atomic reset still keeps `drain()`
     * consistent either way. Ends playing: leaving a pause here could wedge a
     * racing new pipeline's consumer (blocking writes on a paused track stall once
     * its buffer fills); the preview's caller re-pauses for a paused session.
     */
    private fun resetTrack(track: AudioTrack) {
        synchronized(trackLock) {
            try {
                track.pause()
                track.flush()
            } catch (_: Exception) {
                // Terminal state; the write loop surfaces real errors.
            }
            framesWritten = 0
            try {
                track.play()
            } catch (_: Exception) {
                // ensureTrack re-plays for the next pipeline.
            }
        }
    }

    private fun previewError(packId: String, e: Throwable) {
        val name = VoiceCatalog.byId(packId)?.let(VoiceCatalog::shortName) ?: getString(R.string.voices_title)
        val message = (e as? PersianVoiceError)?.message ?: getString(R.string.test_voice_failed, name)
        Log.e("Readly", "Preview failed for $packId", e)
        mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
        updateNotification()
        goIdle()
    }

    /** Ignore stale assignments and packs missing from disk. */
    private fun installedLangPack(lang: String): VoicePack? {
        val id = packIdForLang(this, lang) ?: return null
        val pack = VoiceCatalog.byId(id)?.takeIf { lang in it.languages() } ?: return null
        return if (VoiceModelStore(pack, voicesDir(), VoiceModelStore::httpUrlOpener).isInstalled()) {
            pack
        } else {
            null
        }
    }

    /** Installed packs in catalog order. */
    private fun installedPacks(): List<VoicePack> {
        val ids = VoiceModelStore.installedIds(voicesDir()).toSet()
        return VoiceCatalog.ALL.filter { it.id in ids }
    }

    /** Measured RTF (EMA) by pack id, for packs that have synthesized at least once. */
    private fun rtfByPack(): Map<String, Double> {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        return measuredSpeeds(prefs, installedPacks())
    }

    /** True when another screen or download currently owns the shared install task. */
    private fun isInstallRunning(): Boolean =
        (application as ReadlyApp).installTask?.isDone == false

    /** True on mobile data (or when the state can't be read: fail closed, ask instead). */
    private fun isMetered(): Boolean = try {
        getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true
    } catch (e: Exception) {
        Log.w("Readly", "Couldn't read metered state; treating as metered", e)
        true
    }

    /**
     * Loads the engine from `readly-preload` (never through `readly-read`, so the
     * fetch and the load run in parallel). A concurrent READ waits behind this on
     * the EngineManager's FIFO queue via [ensureEngineOrThrow].
     */
    private fun preloadEngine() {
        try {
            if (destroyed) return
            val mainId = activePackId(this)
            if (engines.isLoaded(mainId)) return
            // A warm-up, not a request: skip when the main voice isn't
            // installed (Persian-only setup) instead of posting a load error.
            val mainPack = VoiceCatalog.byId(mainId)
            if (mainPack == null) {
                Log.i("Readly", "Preload skipped: unknown main voice $mainId")
                return
            }
            if (!VoiceModelStore(mainPack, voicesDir(), VoiceModelStore::httpUrlOpener).isInstalled()) {
                Log.i("Readly", "Preload skipped: main voice ${mainPack.id} is not installed")
                return
            }
            try {
                engines.preload(mainId)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                postError(e)
                return
            }
            if (pendingRequests.get() > 0) return
            // Warm-up on the preload path only: the first inference after a load is
            // slower than later ones, so run a throwaway synth now (discarded). Never
            // on the READ path, where it would add latency before the real first
            // chunk. A request landing mid-warm-up aborts it via the 0/1 callback.
            // The throwaway stays out of the RTF EMA (recordRtf = false).
            val pack = activePack(this)
            val warmSpeaker = speakerIdFor(this, pack.id).coerceIn(pack.speakers.indices)
            try {
                val warmStart = SystemClock.elapsedRealtime()
                engines.synthesize(
                    mainId,
                    "Hello.",
                    speakerId = warmSpeaker,
                    speed = 1.0f,
                    lang = "en",
                    isStopped = { pendingRequests.get() > 0 },
                    recordRtf = false,
                )
                Log.i("Readly", "Voice warm-up took ${SystemClock.elapsedRealtime() - warmStart} ms")
            } catch (e: Exception) {
                Log.w("Readly", "Voice warm-up failed; the first read will warm the engine instead", e)
            }
            if (pendingRequests.get() > 0) return
            val active = synchronized(pipelineLock) { pipeline != null }
            if (!active && ReaderState.snapshot.status == ReaderStatus.LOADING_VOICE) {
                ReaderState.update { it.copy(status = ReaderStatus.IDLE, retryUrl = null) }
                updateNotification()
                goIdle()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            postError(e)
        }
    }

    private fun toggleReading() {
        when (ReaderState.snapshot.status) {
            ReaderStatus.READING -> pauseReading()
            ReaderStatus.PAUSED -> resumeReading()
            ReaderStatus.ERROR -> if (carQueue != null) resumeReading()
            else -> Unit
        }
    }

    private fun pauseReading(clearFocusResume: Boolean = true) {
        val current = synchronized(pipelineLock) { pipeline } ?: return
        if (ReaderState.snapshot.status != ReaderStatus.READING) return
        if (clearFocusResume) pausedForFocusLoss = false
        current.pause()
        synchronized(trackLock) {
            trackPaused = true
            audioTrack?.pause()
        }
        pdf?.pages?.pause()
        setNoisyRegistered(false)
        ReaderState.update { it.copy(status = ReaderStatus.PAUSED) }
        updateNotification()
    }

    private fun resumeReading() {
        if (ReaderState.snapshot.status == ReaderStatus.ERROR) {
            val queue = carQueue
            if (queue != null) {
                startCarRead(queue.current)
                return
            }
        }
        val current = synchronized(pipelineLock) { pipeline } ?: return
        if (ReaderState.snapshot.status != ReaderStatus.PAUSED) return
        if (voiceChangePending) {
            // The voice changed while paused: restart here with the new one.
            pausedForFocusLoss = false
            applyVoiceChange()
            return
        }
        pausedForFocusLoss = false
        requestFocus()
        synchronized(trackLock) {
            trackPaused = false
            if (!waitingForAudio) audioTrack?.play()
        }
        current.resume()
        pdf?.playing()
        setNoisyRegistered(true)
        ReaderState.update { it.copy(status = ReaderStatus.READING) }
        updateNotification()
    }

    private fun moveBy(delta: Int) {
        val snap = ReaderState.snapshot
        if (pdf != null && snap.totalPages > 0 && snap.total > 0 && snap.index + delta !in 0 until snap.total &&
            snap.currentPage + delta in 1..snap.totalPages) {
            seekToPage(snap.currentPage + delta, backwards = delta < 0)
            return
        }
        jumpTo(if (delta > 0) "NEXT" else "PREVIOUS") { snap.index + delta }
    }

    /** A media-session seek (car, notification): the sentence playing at [positionMs]. */
    private fun seekToPosition(positionMs: Long) {
        val msPerChar = ReaderState.snapshot.msPerChar
        jumpTo { chunks -> ReadingProgress.indexAt(chunks.map { it.text.length }, positionMs, msPerChar) }
    }

    /** Jumps to 1-based [page] of the active PDF reading. */
    private fun seekToPage(page: Int, backwards: Boolean = false) {
        val session = pdf
        if (session != null) {
            executeRead("PDF_SEEK") {
                if (pdf !== session) return@executeRead
                try {
                    openPdf(session.item.id, page, backwards = backwards)
                } catch (error: Exception) {
                    Log.e("Readly", "Couldn't seek to PDF page $page", error)
                    postError(IOException(getString(R.string.pdf_read_failed)))
                }
            }
            return
        }
        val locations = currentDocumentLocations
        if (locations.isEmpty()) return
        val target = app.readly.input.pdf.PdfText.resolveStartPage(page, locations) ?: return
        jumpTo("SEEK_PAGE") { _ -> target.chunkIndex }
    }

    /** Restarts the current reading at the sentence [target] picks (clamped to the reading). */
    private fun jumpTo(name: String = "SEEK", target: (List<Chunk>) -> Int) {
        executeRead(name) {
            try {
                val chunks: List<Chunk>
                val title: String
                val packId: String
                val lang: String
                synchronized(pipelineLock) {
                    chunks = currentChunks
                    title = currentTitle
                    packId = currentPackId
                    lang = currentLang
                }
                if (chunks.isEmpty() || (pdf?.waitingFor ?: 0) != 0) return@executeRead
                // Same document, so the same voice and language (no re-detection).
                val pack = VoiceCatalog.byId(packId) ?: activePack(this)
                val index = target(chunks).coerceIn(0, chunks.size - 1)
                stopPipeline()
                startPipeline(chunks, title, index, pack, lang)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                postError(e)
            }
        }
    }

    private fun handleStop() {
        carQueue = null
        cancelCarRead()
        prefetched = null
        prefetchedUrl = null
        currentCarStart = null
        // Immediate silence on the main thread; the join happens below.
        synchronized(trackLock) { audioTrack?.pause() }
        executeRead("STOP") {
            try {
                closePdf()
                stopPipeline()
                currentDocumentId = ""
                currentDocumentLocations = emptyList()
                currentDocumentTotalPages = 0
                synchronized(pipelineLock) {
                    currentChunks = emptyList()
                    currentTitle = ""
                    currentPackId = ""
                    currentLang = "en"
                }
                setNoisyRegistered(false)
                ReaderState.update {
                    it.copy(
                        status = ReaderStatus.IDLE,
                        pdfChunks = emptyList(),
                        title = "",
                        currentText = "",
                        index = 0,
                        total = 0,
                        retryUrl = null,
                        errorMessage = null,
                        notice = null,
                        smartLine = null,
                        prevText = "",
                        nextText = "",
                        host = "",
                        packId = "",
                        playedChunks = 0,
                        msPerChar = 0.0,
                        remainingChars = 0,
                        totalChars = 0,
                        documentId = "",
                        currentPage = 0,
                        totalPages = 0,
                    )
                }
                updateNotification()
                goIdle()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                postError(e)
            }
        }
    }

    // ------------------------------------------------------------------
    // Engine + pipeline
    // ------------------------------------------------------------------

    /**
     * Returns the sample rate for [packId], loading its engine first. Throws on load
     * failure (callers report via [postError] after settling their request). Must
     * not be called on the main thread (it blocks).
     */
    private fun ensureEngineOrThrow(packId: String): Int {
        if (!engines.isLoaded(packId)) {
            // A fetch shows FETCHING until the engine load actually starts; only
            // then does the status become LOADING_VOICE.
            val voice = VoiceCatalog.byId(packId)?.let { VoiceCatalog.shortName(it) }.orEmpty()
            ReaderState.update { it.copy(status = ReaderStatus.LOADING_VOICE, errorMessage = null, loadingVoice = voice) }
            updateNotification()
        }
        return engines.preload(packId)
    }

    private fun voicesDir(): File = File(noBackupFilesDir, "voices")

    /**
     * Starts playback with [docPack]'s voice for 2-letter [lang]. [onRequestDone]
     * settles the originating READ/READ_URL request (null for NEXT/PREVIOUS
     * restarts, which own no request): it runs exactly once, before any error
     * report and right after the pipeline starts.
     */
    private fun startPipeline(
        chunks: List<Chunk>,
        title: String,
        startIndex: Int,
        docPack: VoicePack,
        lang: String,
        onRequestDone: (() -> Unit)? = null,
        savedReadingId: String? = null,
    ) {
        if (destroyed || Thread.currentThread().isInterrupted) {
            onRequestDone?.invoke()
            return
        }
        // A fresh document restarts the time-left stats; NEXT/PREVIOUS restarts
        // (onRequestDone == null) keep measuring the same document.
        if (onRequestDone != null) {
            docAudioMs = 0.0
            docChars = 0
            docSpokenNoticeShown = false
            docPersianApproxNoticeShown = false
            docPersianSkippedNoticeShown = false
        }
        val rate = try {
            ensureEngineOrThrow(docPack.id)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            onRequestDone?.invoke()
            return
        } catch (e: Exception) {
            onRequestDone?.invoke()
            postError(e)
            return
        }
        val track = try {
            ensureTrack(rate)
        } catch (e: Exception) {
            onRequestDone?.invoke()
            postError(e)
            return
        }
        val session = pdf?.takeIf { it.item.id == currentDocumentId }
        val startPaused = session?.startPaused == true
        session?.startPaused = false
        try {
            // The import store already indexes the text. Save a sentence snapshot only on bookmark.
            if (session != null) currentReadingId = ""
            else if (savedReadingId != null) currentReadingId = savedReadingId
            else if (onRequestDone != null) currentReadingId = app.readly.library.ReadingStore(this).use {
                it.saveReading(title, currentHost, lang, currentSourceUrl, chunks.map { chunk -> chunk.text })
            }
        } catch (error: Exception) {
            Log.e("Readly", "Couldn't save the reading for search and bookmarks", error)
            onRequestDone?.invoke()
            postError(IOException("Couldn't save this reading. Free some storage and try again.", error))
            return
        }
        // Only use an already-installed English voice. Keep the original
        // document pack, timeline, bookmark offsets and output rate throughout.
        val mixedEnglish = lang == "fa" && "fa" in docPack.languages() &&
            isSmartOn(this) && chunks.any { MixedReading.english(it.text) }
        val englishPack = if (mixedEnglish) {
            val installed = installedPacks()
            SmartVoice.voiceAfterChange(
                "en", installed, installedLangPack("en"), rtfByPack(), true, activePack(this),
            )?.takeIf { "en" in it.languages() }
        } else null
        if (mixedEnglish && englishPack == null) {
            Log.w("Readly", "fallback: true, attempted=english_passage, reason=no_installed_voice, taken=persian_reading")
            ReaderState.update { it.copy(notice = getString(R.string.missing_english_passage_voice)) }
        }
        val docId = currentDocumentId
        val docLocations = currentDocumentLocations
        val docTotalPages = currentDocumentTotalPages
        // No ensureForeground(): onStartCommand entered the foreground on the main
        // thread for this command already. A worker-side startForeground here could
        // throw ForegroundServiceStartNotAllowedException after a goIdle() detach.
        val ravi = if (docPack.id == "pokka-ravi") pocketTuning(this).performance else null
        val reserveMs = ravi?.raviBufferMs ?: 0
        val incomplete = java.util.concurrent.ConcurrentSkipListSet<Int>()
        lateinit var mine: ChunkPipeline
        mine = ChunkPipeline(
            chunks = chunks,
            startIndex = startIndex,
            sampleRate = rate,
            reserveMs = reserveMs,
            maxExtraSeconds = ravi?.raviExtraSeconds ?: 0,
            synth = { index, isStopped, emit ->
                readSentence(
                    pdf = docTotalPages > 0,
                    synthesize = {
                        val text = chunks[index].text
                        val next = chunks.getOrNull(index + 1)?.text
                        if (englishPack != null && MixedReading.english(text)) {
                            val sourceRate = engines.preload(englishPack.id)
                            synthChunk(text, isStopped, { pcm ->
                                if (!isStopped()) {
                                    emit(if (sourceRate == rate) pcm else PocketAudio.applySpeed(pcm, sourceRate.toFloat() / rate))
                                }
                            }, englishPack, "en", next?.takeIf(MixedReading::english))
                        } else {
                            synthChunk(text, isStopped, emit, docPack, lang,
                                next?.takeUnless { englishPack != null && MixedReading.english(it) })
                        }
                    },
                    onRejected = { error ->
                        if (!isStopped()) {
                            val location = docLocations.getOrNull(index)?.takeIf { docTotalPages > 0 }
                            val message = if (location != null) {
                                getString(R.string.pdf_incomplete_sentence, location.page, if (session != null) index + 1 else location.pageSentenceIndex + 1)
                                    .also { session?.lastWarning = it }
                            } else {
                                incomplete.add(index)
                                getString(R.string.ravi_incomplete_sentence, index + 1)
                            }
                            Log.e("Readly", "fallback=true attempted=synthesis reason=sentence_failure taken=continue_reading " +
                                "page=${location?.page} sentence=${(location?.pageSentenceIndex ?: index) + 1}", error)
                            ReaderState.update { it.copy(notice = message) }
                            mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
                        }
                    },
                )
            },
            sink = TrackSink(track),
            onChunkStarted = { index ->
                // A stopped generation never calls back; this guard is belt and braces
                // for callbacks already in flight when a restart lands.
                synchronized(pipelineLock) { if (pipeline !== mine) return@ChunkPipeline }
                ReaderState.update {
                    it.copy(
                        index = index,
                        currentText = chunks[index].text,
                        pdfSourceIndex = docLocations.getOrNull(index)?.pageSentenceIndex ?: index,
                        status = if (it.status == ReaderStatus.PAUSED) {
                            ReaderStatus.PAUSED
                        } else {
                            ReaderStatus.READING
                        },
                        prevText = chunks.getOrNull(index - 1)?.text.orEmpty(),
                        nextText = chunks.getOrNull(index + 1)?.text.orEmpty(),
                        playedChunks = it.playedChunks + 1,
                        msPerChar = avgMsPerChar(),
                        remainingChars = chunks.drop(index).sumOf { chunk -> chunk.text.length },
                        totalChars = chunks.sumOf { chunk -> chunk.text.length },
                        documentId = docId,
                        currentPage = if (docId.isNotBlank() && docTotalPages > 0) (docLocations.getOrNull(index)?.page ?: 1) else 0,
                        totalPages = if (docId.isNotBlank()) docTotalPages else 0,
                    )
                }
                if (index == startIndex) session?.playing()
                currentCarStart?.let { car -> recordCarProgress(car, chunks, index) }
                if (docId.isNotBlank()) recordDocumentProgress(docId, docLocations, chunks, index)
                val snap = ReaderState.snapshot
                if (snap.playedChunks >= 2 && snap.msPerChar > 0 && snap.packId.isNotBlank()) {
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putFloat(paceKey(snap.packId), snap.msPerChar.toFloat()).apply()
                }
                updateNotification()
            },
            onFinished = {
                synchronized(pipelineLock) {
                    if (pipeline !== mine) return@ChunkPipeline
                    pipeline = null
                }
                // PDF failures were reported in place. Never turn one into an end-of-page stop.
                if (docTotalPages == 0 && incomplete.isNotEmpty()) {
                    val numbers = incomplete.joinToString { (it + 1).toString() }
                    postError(IOException(getString(R.string.ravi_incomplete_reading, numbers)))
                    return@ChunkPipeline
                }
                if (session != null && session.page < docTotalPages && !destroyed) {
                    executeRead("PDF_NEXT") {
                        if (pdf === session && synchronized(pipelineLock) { pipeline == null }) {
                            session.request(session.page + 1, advancing = true)
                        }
                    }
                    return@ChunkPipeline
                }
                session?.pages?.close()
                setNoisyRegistered(false)
                ReaderState.update { it.copy(status = ReaderStatus.FINISHED) }
                updateNotification()
                if (docId.isNotBlank()) markDocumentFinished(docId)
                currentCarStart?.let { car ->
                    (application as ReadlyApp).feeds.markFinished(car.url)
                    // Heard marks and Recents change in the car's lists.
                    mainHandler.post {
                        notifyChildrenChanged(CarBrowser.RECENTS)
                        carQueue?.current?.listId?.let { notifyChildrenChanged(CarBrowser.parentOf(it)) }
                    }
                }
                // Play next: an Android Auto reading moves on to the next article in its
                // list instead of going idle.
                val queue = carQueue
                if (queue != null && queue.hasNext && (application as ReadlyApp).feeds.isPlayNextOn()) {
                    Log.i("Readly", "Play next: starting article ${queue.index + 2} of ${queue.entries.size}")
                    mainHandler.post { skipBy(1) }
                } else {
                    goIdle()
                }
            },
            onError = { e ->
                synchronized(pipelineLock) {
                    if (pipeline !== mine) return@ChunkPipeline
                    pipeline = null
                }
                // Joins the sibling worker (never the caller, so no deadlock) before
                // reporting, so no further callback can follow the error.
                mine.stop()
                postError(e)
            },
            onUnderrun = { index ->
                if (pipeline === mine) {
                    Log.w("Readly", "Playback underrun pack=${docPack.id} sentence=${index + 1} reserveMs=$reserveMs")
                    ReaderState.update { if (pipeline === mine) it.copy(buffering = true) else it }
                }
            },
            onRefilled = {
                ReaderState.update { if (pipeline === mine) it.copy(buffering = false) else it }
            },
        )
        if (startPaused) mine.pause()
        synchronized(trackLock) {
            waitingForAudio = true
            trackPaused = startPaused
        }
        synchronized(pipelineLock) {
            pipeline = mine
            currentChunks = chunks
            currentTitle = title
            currentPackId = docPack.id
            currentSpeakerId = speakerIdFor(this, docPack.id).coerceIn(docPack.speakers.indices)
            currentLang = lang
        }
        ReaderState.update {
            it.copy(
                readingId = currentReadingId,
                pdfChunks = if (session == null) emptyList() else chunks,
                pdfSourceIndex = docLocations.getOrNull(startIndex)?.pageSentenceIndex ?: startIndex,
                bookMode = session?.let { it.book != null },
                status = if (startPaused) ReaderStatus.PAUSED else ReaderStatus.READING,
                title = title,
                currentText = chunks[startIndex].text,
                index = startIndex,
                total = chunks.size,
                retryUrl = null,
                errorMessage = null,
                prevText = chunks.getOrNull(startIndex - 1)?.text.orEmpty(),
                nextText = chunks.getOrNull(startIndex + 1)?.text.orEmpty(),
                host = currentHost,
                packId = docPack.id,
                readingLanguage = lang,
                playedChunks = 0,
                buffering = false,
                msPerChar = avgMsPerChar(),
                remainingChars = chunks.drop(startIndex).sumOf { chunk -> chunk.text.length },
                totalChars = chunks.sumOf { chunk -> chunk.text.length },
                documentId = docId,
                currentPage = if (docId.isNotBlank() && docTotalPages > 0) (docLocations.getOrNull(startIndex)?.page ?: 1) else 0,
                totalPages = if (docId.isNotBlank()) docTotalPages else 0,
            )
        }
        if (docId.isNotBlank()) recordDocumentProgress(docId, docLocations, chunks, startIndex)
        if (!startPaused) {
            requestFocus()
            setNoisyRegistered(true)
        }
        updateNotification()
        mine.start()
        onRequestDone?.invoke()
    }

    private fun recordDocumentProgress(
        docId: String,
        locations: List<app.readly.input.pdf.PdfChunkLocation>,
        chunks: List<Chunk>,
        index: Int,
    ) {
        if (docId.isBlank() || chunks.isEmpty()) return
        val safeIndex = index.coerceIn(0, chunks.lastIndex)
        val loc = locations.getOrNull(safeIndex)
            ?: app.readly.input.pdf.PdfChunkLocation(
                chunkIndex = safeIndex,
                page = 1,
                pageSentenceIndex = safeIndex,
                offsetChars = chunks.take(safeIndex).sumOf { it.text.length },
            )
        try {
            app.readly.input.pdf.PdfImportStore(this).use { store ->
                store.recordProgress(docId, loc, chunks.size)
            }
        } catch (e: Exception) {
            Log.e("Readly", "Saving document reading progress failed for $docId", e)
        }
    }

    private fun markDocumentFinished(docId: String) {
        if (docId.isBlank()) return
        try {
            app.readly.input.pdf.PdfImportStore(this).use { store ->
                store.markFinished(docId)
            }
        } catch (e: Exception) {
            Log.e("Readly", "Marking document finished failed for $docId", e)
        }
    }

    private fun stopPipeline() {
        // A new READ owns the track from here: stop any in-flight preview first, so it
        // can never write into the new pipeline (every pipeline starts here).
        cancelPreview()
        val current = synchronized(pipelineLock) {
            val existing = pipeline
            pipeline = null
            existing
        }
        current?.stop()
        // Stop/NEXT/PREVIOUS/new READ: the prefetched next chunk is stale.
        engines.cancelPrefetch()
    }

    /**
     * Synthesizes one chunk with [pack]'s voice for 2-letter [lang], reading speaker
     * and speed from settings every time so changes apply from the next sentence.
     * Runs on the producer thread; the engine call itself runs on `readly-tts`
     * inside [EngineManager] (which also records the per-pack RTF EMA). Pocket and
     * Phonon stream partial pieces through [emit] as they finish (emitted on
     * `readly-tts`); sherpa engines emit once at the end, as before. [nextText]
     * starts the next chunk's G2P on the prefetch thread (Pocket v2 only) while
     * this chunk synthesizes. The time-left stats below still use the whole chunk's
     * audio.
     */
    private fun synthChunk(
        text: String,
        isStopped: () -> Boolean,
        emit: (FloatArray) -> Unit,
        pack: VoicePack,
        lang: String,
        nextText: String?,
    ) {
        if (nextText != null && pack.family == VoiceFamily.POCKET) {
            engines.prefetch(pack.id, nextText)
        }
        val speakerId = speakerIdFor(this, pack.id).coerceIn(pack.speakers.indices)
        val speed = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getFloat(KEY_SPEED, 1.0f).coerceIn(0.25f, 4.0f)
        // The voice reads normalized text ("2 kg" as "two kilograms"); the screen keeps
        // the chunk as written.
        val spokenResult = SpokenText.forVoice(text, lang, normalizeOptions(this))
        val spokenNote = when (spokenResult.notice) {
            SpokenNotice.APPROXIMATE_PERSIAN -> if (!docPersianApproxNoticeShown) {
                docPersianApproxNoticeShown = true
                getString(R.string.persian_approximate_notice)
            } else {
                null
            }
            SpokenNotice.SKIPPED_TEXT -> if (!docPersianSkippedNoticeShown) {
                docPersianSkippedNoticeShown = true
                getString(R.string.persian_skipped_notice)
            } else {
                null
            }
            null -> if (spokenResult.degraded && !docSpokenNoticeShown) {
                docSpokenNoticeShown = true
                getString(R.string.pronunciation_degraded_notice)
            } else {
                null
            }
        }
        if (spokenNote != null) {
            ReaderState.update { it.copy(notice = listOfNotNull(it.notice, spokenNote).joinToString(" ")) }
        }
        val spoken = spokenResult.text
        val begin = SystemClock.elapsedRealtime()
        val frames = engines.stream(pack.id, spoken, speakerId, speed, lang, isStopped, emit)
        if (isStopped()) return
        val synthMs = SystemClock.elapsedRealtime() - begin
        val rate = engines.sampleRateIfLoaded(pack.id) ?: 0
        val audioMs = if (rate > 0) frames * 1000.0 / rate else 0.0
        docAudioMs += audioMs
        docChars += text.length
        ReaderState.update { it.copy(lastRtf = if (audioMs > 0) synthMs / audioMs else 0.0) }
    }

    /** Average audio-ms per char synthesized so far in this document (0 = unknown). */
    private fun avgMsPerChar(): Double {
        val chars = docChars
        return if (chars > 0) docAudioMs / chars else 0.0
    }

    // ------------------------------------------------------------------
    // AudioTrack
    // ------------------------------------------------------------------

    /** Builds the float PCM streaming track once per sample rate and reuses it. */
    private fun ensureTrack(rate: Int): AudioTrack {
        synchronized(trackLock) {
            val existing = audioTrack
            if (existing != null && trackSampleRate == rate) {
                if (existing.playState == AudioTrack.PLAYSTATE_PLAYING) existing.pause()
                return existing
            }
            try {
                existing?.release()
            } catch (_: Exception) {
                // Replacing a dead track; the new one below is what matters.
            }
            val minBuf = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(if (minBuf > 0) minBuf else 0, rate * 4 / 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                try {
                    track.release()
                } catch (_: Exception) {
                    // Reporting the init failure below is what matters.
                }
                throw IOException("AudioTrack failed to initialize (sampleRate=$rate)")
            }
            audioTrack = track
            trackSampleRate = rate
            framesWritten = 0
            return track
        }
    }

    private inner class TrackSink(private val track: AudioTrack) : AudioSink {
        override fun hasPendingAudio(): Boolean = synchronized(trackLock) {
            framesWritten > (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
        }

        override fun write(samples: FloatArray, isStopped: () -> Boolean) =
            writeSlice(samples, 0, samples.size, isStopped)

        override fun writeSlice(samples: FloatArray, from: Int, until: Int, isStopped: () -> Boolean) {
            synchronized(trackLock) {
                if (isStopped()) return
                if (waitingForAudio) {
                    waitingForAudio = false
                    if (!trackPaused) track.play()
                }
            }
            var offset = from
            while (offset < until) {
                if (isStopped()) return
                val n = track.write(samples, offset, until - offset, AudioTrack.WRITE_BLOCKING)
                if (n < 0) throw IOException("AudioTrack.write failed with error $n")
                if (n == 0) {
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                    continue
                }
                synchronized(trackLock) { framesWritten += n }
                offset += n
            }
        }

        override fun flush() {
            try {
                // flush() is a no-op on a running track, so pause first: that also
                // drops the ~0.5 s already queued, and the head reads 0 again after
                // flushing a paused track, so the next pipeline's drain() measures
                // correctly. The next pipeline starts on its first write.
                track.pause()
                track.flush()
            } catch (_: Exception) {
                // Terminal state; stop() must still join.
            }
            synchronized(trackLock) { framesWritten = 0 }
        }

        override fun drain() {
            val total = synchronized(trackLock) { framesWritten }
            // The head epoch is 0: every flush and every new track resets it (see
            // flush() and ensureTrack), and framesWritten counts from the same point.
            val target = DrainLoop.drainTarget(0L, total)
            val rate = track.sampleRate
            val deadlineMs = if (rate > 0) maxOf(3_000L, total * 1_000 / rate + 2_000) else 3_000L
            val startMs = SystemClock.elapsedRealtime()
            while (true) {
                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                val elapsed = SystemClock.elapsedRealtime() - startMs
                if (DrainLoop.isDrained(head, target, elapsed, deadlineMs)) {
                    if (elapsed >= deadlineMs) {
                        Log.w(
                            "Readly",
                            "Playback drain timed out after $elapsed ms (head=$head, target=$target)",
                        )
                        flush()
                    }
                    return
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Errors + foreground
    // ------------------------------------------------------------------

    /**
     * Reports a terminal failure. [retryUrl] is the exact failed-link URL
     * for the browser fallback, set only by a failed eligible link read;
     * every other error clears it so no stale link button appears elsewhere.
     */
    private fun postError(e: Throwable, retryUrl: String? = null) {
        pdf?.pages?.close()
        // Readable failures (fetch errors are IOExceptions with a written message) are
        // shown as written; anything else names its type so it can be reported.
        val message = if (e is PersianVoiceError) {
            e.message ?: e.summary
        } else if (e is IOException && !e.message.isNullOrBlank()) {
            "Couldn't read aloud: ${e.message}"
        } else {
            "Couldn't read aloud: ${e.javaClass.name}: ${e.message}"
        }
        Log.e("Readly", message, e)
        pendingCarStart.set(null)
        setNoisyRegistered(false)
        ReaderState.update {
            it.copy(
                status = ReaderStatus.ERROR,
                pdfChunks = emptyList(),
                currentText = "",
                prevText = "",
                nextText = "",
                index = 0,
                total = 0,
                errorMessage = message,
                retryUrl = retryUrl,
            )
        }
        val toast = (e as? PersianVoiceError)?.summary ?: message
        mainHandler.post { Toast.makeText(this, toast, Toast.LENGTH_LONG).show() }
        updateNotification()
        goIdle()
    }

    private fun ensureForeground() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ensureForegroundNow()
        } else {
            mainHandler.post { ensureForegroundNow() }
        }
    }

    private fun ensureForegroundNow() {
        if (inForeground || destroyed) return
        inForeground = true
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: IllegalStateException) {
            // Android 12+ can refuse a background start (ForegroundServiceStartNotAllowedException),
            // e.g. a car request while Readly isn't open. Reading still runs while Android
            // Auto is connected; the user is told it may stop when it disconnects.
            inForeground = false
            Log.e("Readly", "Couldn't keep reading in the foreground: ${e.javaClass.name}: ${e.message}", e)
            Toast.makeText(
                this,
                "Readly can't show its playback notification, so reading may stop if Android Auto disconnects.",
                Toast.LENGTH_LONG,
            ).show()
            updateNotification()
        }
    }

    /**
     * Leaves the foreground and schedules the idle shutdown. Does nothing while a
     * READ/READ_URL request is still live, so an older completion can't detach
     * under a newer fetch or engine load.
     */
    private fun goIdle() {
        mainHandler.post {
            if (pendingRequests.get() > 0 || (pdf?.waitingFor ?: 0) != 0) return@post
            val status = ReaderState.snapshot.status
            val quiet = status == ReaderStatus.IDLE || status == ReaderStatus.FINISHED
            if (inForeground) {
                inForeground = false
                stopForeground(if (quiet) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
            }
            if (quiet) {
                // No lingering "Ready" notification: nothing is actionable.
                notificationManager.cancel(NOTIF_ID)
            }
            abandonFocus()
            // Only ERROR keeps a detached notification so the user can see the text.
            if (status == ReaderStatus.ERROR) updateNotification() else syncSession()
            mainHandler.removeCallbacks(idleShutdown)
            mainHandler.postDelayed(idleShutdown, IDLE_TIMEOUT_MS)
        }
    }

    // ------------------------------------------------------------------
    // Audio focus + headphones
    // ------------------------------------------------------------------

    /**
     * Requests permanent focus on every start and resume unless it is already held, so
     * a loss (the car's radio, navigation, a call, another app) or an earlier denial
     * never leaves us playing without it, which Android Auto plays as silence. A denial
     * is logged and shown with the reading; playback proceeds anyway (the phone
     * speaker or headphones still work without focus).
     */
    private fun requestFocus() {
        val granted = synchronized(focusLock) {
            if (focusHeld) return
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                // Speech under a navigation prompt is two voices at once: pause instead.
                .setWillPauseWhenDucked(isPauseForPromptsOn(this))
                .setOnAudioFocusChangeListener(focusListener, mainHandler)
                .build()
            focusRequest = request
            focusHeld = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            focusHeld
        }
        if (!granted) {
            Log.w(
                "Readly",
                "fallback=true attempted=audio-focus reason=denied taken=play-without-focus " +
                    "(Android Auto may route nothing to the car)",
            )
            ReaderState.update {
                val existing = it.notice
                val notice = when {
                    existing.isNullOrBlank() -> FOCUS_DENIED_NOTICE
                    FOCUS_DENIED_NOTICE in existing -> existing
                    else -> "$existing $FOCUS_DENIED_NOTICE"
                }
                it.copy(notice = notice)
            }
            updateNotification()
        }
    }

    private fun abandonFocus() {
        synchronized(focusLock) {
            focusHeld = false
            focusRequest?.let {
                focusRequest = null
                audioManager.abandonAudioFocusRequest(it)
            }
        }
        pausedForFocusLoss = false
    }

    /** The headphones-unplugged receiver lives only while reading. */
    private fun setNoisyRegistered(reading: Boolean) {
        synchronized(noisyLock) {
            if (reading && !noisyRegistered) {
                noisyRegistered = true
                val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    registerReceiver(noisyReceiver, filter)
                }
            } else if (!reading && noisyRegistered) {
                noisyRegistered = false
                unregisterReceiver(noisyReceiver)
            }
        }
    }

    // ------------------------------------------------------------------
    // Notification + media session
    // ------------------------------------------------------------------

    private fun updateNotification() {
        if (destroyed) return
        try {
            notificationManager.notify(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            Log.w("Readly", "Updating the notification failed", e)
        }
        syncSession()
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, ReaderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE,
        )

    private fun buildNotification(): Notification {
        val snap = ReaderState.snapshot
        if (snap.status == ReaderStatus.ASK) return buildAskNotification(snap)
        val playing = snap.status == ReaderStatus.READING
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val statusLine = when (snap.status) {
            ReaderStatus.LOADING_VOICE -> "Loading voice…"
            ReaderStatus.FETCHING -> snap.currentText.ifBlank { "Opening…" }
            ReaderStatus.READING -> "Reading…"
            ReaderStatus.PAUSED -> "Paused"
            ReaderStatus.FINISHED -> "Finished."
            ReaderStatus.ERROR -> snap.errorMessage ?: "Something went wrong"
            ReaderStatus.IDLE -> "Ready"
            ReaderStatus.ASK -> snap.notice ?: "Choose a voice"
            ReaderStatus.PREVIEWING -> snap.currentText.ifBlank { "Previewing…" }
        }
        // No ic_media_stop on the platform; the close glyph reads as stop here.
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_play)
            .setContentTitle(notificationTitle(snap))
            .setContentText(snap.currentText.ifBlank { statusLine })
            .setContentIntent(openApp)
            .setOngoing(
                snap.status == ReaderStatus.READING ||
                    snap.status == ReaderStatus.PAUSED ||
                    snap.status == ReaderStatus.LOADING_VOICE ||
                    snap.status == ReaderStatus.FETCHING ||
                    snap.status == ReaderStatus.PREVIEWING,
            )
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                android.R.drawable.ic_media_previous,
                "Previous sentence",
                serviceAction(ACTION_PREVIOUS, 1),
            )
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause" else "Play",
                serviceAction(if (playing) ACTION_PAUSE else ACTION_PLAY, 2),
            )
            .addAction(
                android.R.drawable.ic_media_next,
                "Next sentence",
                serviceAction(ACTION_NEXT, 3),
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                serviceAction(ACTION_STOP, 4),
            )
            .setStyle(
                if (snap.status == ReaderStatus.ERROR) {
                    Notification.BigTextStyle().bigText(statusLine)
                } else {
                    Notification.MediaStyle()
                        .setMediaSession(mediaSession.sessionToken)
                        .setShowActionsInCompactView(0, 1, 2)
                },
            )
            .build()
    }

    /** Non-ongoing Ask notification: pick a voice or read with the main one. */
    private fun buildAskNotification(snap: ReaderSnapshot): Notification {
        val ask = snap.notice ?: "Choose a voice"
        val recommended = pendingAsk?.recommendedId?.let { VoiceCatalog.byId(it) }
        val chooseIntent = Intent(this, VoicesActivity::class.java).apply {
            recommended?.let { pack ->
                putExtra(VoicesActivity.EXTRA_PRESELECT_FAMILY, pack.family.name)
                putExtra(VoicesActivity.EXTRA_PRESELECT_PACK, pack.id)
                if (pack.lang != null) putExtra(VoicesActivity.EXTRA_PRESELECT_LANG, pack.lang)
                if (pack.voiceName != null) putExtra(VoicesActivity.EXTRA_PRESELECT_VOICE, pack.voiceName)
            }
        }
        val choose = PendingIntent.getActivity(
            this, 10, chooseIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_play)
            .setContentTitle(snap.title.ifBlank { "Readly" })
            .setContentText(ask)
            .setStyle(Notification.BigTextStyle().bigText(ask))
            .setContentIntent(openApp)
            .setOngoing(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .apply {
                if (recommended != null) {
                    addAction(
                        android.R.drawable.stat_sys_download, "Download",
                        serviceAction(ACTION_DOWNLOAD_VOICE, 12),
                    )
                }
            }
            .addAction(android.R.drawable.ic_menu_add, "Choose voice", choose)
            .addAction(
                android.R.drawable.ic_media_play, "Read anyway",
                serviceAction(ACTION_READ_ANYWAY, 11),
            )
            .build()
    }

    /** The document title, or the first 60 chars of the text. */
    private fun notificationTitle(snap: ReaderSnapshot): String {
        if (snap.title.isNotBlank()) return snap.title
        val first = synchronized(pipelineLock) { currentChunks.firstOrNull()?.text }
        return first?.take(60)?.ifBlank { "Readly" } ?: "Readly"
    }

    /** The list last sent as the car's Up next, so it is only re-sent when it changes. */
    private var sentQueue: List<CarEntry>? = null

    /** The car's Up next: the articles of the list this reading came from. */
    private fun syncQueue(queue: CarQueue?) {
        val entries = queue?.entries
        if (entries === sentQueue) return
        sentQueue = entries
        if (queue == null || entries == null) {
            mediaSession.setQueue(null)
            return
        }
        mediaSession.setQueueTitle(queue.title)
        mediaSession.setQueue(
            entries.mapIndexed { i, entry ->
                MediaSession.QueueItem(
                    MediaDescription.Builder()
                        .setMediaId(CarBrowser.articleId(entry.listId, entry.headline.url))
                        .setTitle(entry.headline.title)
                        .setSubtitle(entry.siteLabel)
                        .build(),
                    i.toLong(),
                )
            },
        )
    }

    /** Keeps PlaybackState and MediaMetadata in sync with [ReaderState]. */
    private fun syncSession() {
        if (destroyed) return
        val snap = ReaderState.snapshot
        val queue = carQueue
        val progress = if (snap.status == ReaderStatus.READING || snap.status == ReaderStatus.PAUSED) {
            ReadingProgress.estimate(snap)
        } else {
            null
        }
        val keepCarUiOnError = snap.status == ReaderStatus.ERROR && queue != null
        val state = when (snap.status) {
            ReaderStatus.READING -> PlaybackState.STATE_PLAYING
            ReaderStatus.PAUSED -> PlaybackState.STATE_PAUSED
            ReaderStatus.LOADING_VOICE, ReaderStatus.FETCHING, ReaderStatus.PREVIEWING ->
                PlaybackState.STATE_BUFFERING
            ReaderStatus.FINISHED, ReaderStatus.IDLE, ReaderStatus.ASK -> PlaybackState.STATE_STOPPED
            ReaderStatus.ERROR -> if (keepCarUiOnError) PlaybackState.STATE_PAUSED else PlaybackState.STATE_ERROR
        }
        try {
            mediaSession.setPlaybackState(
                PlaybackState.Builder()
                    // The car and notification move the bar on from the sentence's start.
                    .setState(state, progress?.positionMs ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            // At either end of a site's list the car greys that button out.
                            (if (queue?.hasNext != false) PlaybackState.ACTION_SKIP_TO_NEXT else 0L) or
                            (if (queue?.hasPrevious != false) PlaybackState.ACTION_SKIP_TO_PREVIOUS else 0L) or
                            PlaybackState.ACTION_STOP or
                            (if (progress != null) PlaybackState.ACTION_SEEK_TO else 0L) or
                            PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH,
                    )
                    .apply {
                        if (queue != null) {
                            if (!keepCarUiOnError) {
                                addCustomAction(
                                    PlaybackState.CustomAction.Builder(
                                        CUSTOM_SENTENCE_BACK, "Previous sentence", R.drawable.ic_sentence_back,
                                    ).build(),
                                )
                                addCustomAction(
                                    PlaybackState.CustomAction.Builder(
                                        CUSTOM_SENTENCE_FORWARD, "Next sentence", R.drawable.ic_sentence_forward,
                                    ).build(),
                                )
                            }
                            val speed = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat(KEY_SPEED, 1.0f)
                            addCustomAction(
                                PlaybackState.CustomAction.Builder(
                                    CUSTOM_SPEED, "Speed ${speedLabel(speed)}", speedIcon(speed),
                                ).build(),
                            )
                            val playNext = (application as ReadlyApp).feeds.isPlayNextOn()
                            addCustomAction(
                                PlaybackState.CustomAction.Builder(
                                    CUSTOM_PLAY_NEXT,
                                    if (playNext) "Play next: on" else "Play next: off",
                                    if (playNext) R.drawable.ic_play_next_on else R.drawable.ic_play_next_off,
                                ).build(),
                            )
                        }
                    }
                    .apply { if (queue != null) setActiveQueueItemId(queue.index.toLong()) }
                    .apply {
                        // Android Auto shows this message on its playback screen.
                        if (state == PlaybackState.STATE_ERROR) {
                            setErrorMessage(CarErrorFormatter.carMessage(snap.errorMessage))
                        }
                    }
                    .build(),
            )
            syncQueue(queue)
            val title = notificationTitle(snap)
            val carErrorLine = if (keepCarUiOnError) CarErrorFormatter.carMessage(snap.errorMessage) else null
            val sentence = snap.currentText.takeIf {
                (snap.status == ReaderStatus.READING || snap.status == ReaderStatus.PAUSED) &&
                    it.isNotBlank() && isCarSentenceOn(this)
            }
            // The reading's notice (e.g. the quick-reader note) shows on the small line
            // for the first sentence, so it is seen without hiding the title all along.
            val notice = snap.notice?.takeIf { it.isNotBlank() && snap.playedChunks <= 1 }?.take(200)
            val siteLabel = (currentCarStart?.siteLabel ?: queue?.current?.siteLabel)?.ifBlank { null }
            val speedLine = if (SystemClock.elapsedRealtime() < speedConfirmUntil) {
                val speed = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat(KEY_SPEED, 1.0f)
                "Speed: ${speedLabel(speed)} (from the next sentence)"
            } else {
                null
            }
            mediaSession.setMetadata(
                MediaMetadata.Builder()
                    // The car's big line: the error reason, the sentence being read, or the title.
                    .putString(MediaMetadata.METADATA_KEY_TITLE, carErrorLine ?: sentence ?: title)
                    // The car's small line under it.
                    .putString(
                        MediaMetadata.METADATA_KEY_ARTIST,
                        if (carErrorLine != null) {
                            title.ifBlank { siteLabel ?: "Readly" }
                        } else {
                            speedLine ?: notice ?: if (sentence != null) title else siteLabel ?: "Readly"
                        },
                    )
                    // The car's art square: the website's name.
                    .putBitmap(
                        MediaMetadata.METADATA_KEY_ALBUM_ART,
                        siteArtwork.forName(siteLabel ?: snap.host.ifBlank { null }),
                    )
                    .putString(
                        MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                        carErrorLine ?: notice ?: snap.host.ifBlank { "Readly" },
                    )
                    .apply { if (progress != null) putLong(MediaMetadata.METADATA_KEY_DURATION, progress.durationMs) }
                    .build(),
            )
        } catch (e: Exception) {
            Log.w("Readly", "Syncing the media session failed", e)
        }
    }
}
