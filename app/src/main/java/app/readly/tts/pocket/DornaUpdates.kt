package app.readly.tts.pocket

import app.readly.input.sites.CoordinatorLabels
import app.readly.input.sites.JsonRuleStorage
import app.readly.input.sites.RuleUpdateCoordinator
import app.readly.input.sites.RuleUpdateResult
import app.readly.input.sites.SiteVersions
import app.readly.input.sites.StoreLabels
import app.readly.input.sites.StoreOps
import app.readly.input.sites.VersionedRuleStore
import java.io.IOException
import org.json.JSONException

internal const val SPEECH_URL =
    "https://raw.githubusercontent.com/saostad/smart-voices/main/assets/persian/speech.json"
internal const val AUTO_SPEECH = "autoPersianSpeech"

internal typealias SpeechStore = VersionedRuleStore<DornaSpeech>

internal fun speechStore(
    storage: JsonRuleStorage,
    download: (String) -> ByteArray,
    warn: (String) -> Unit,
): SpeechStore = VersionedRuleStore(
    bundledJson = DornaSpeech.bundled.json,
    storage = storage,
    download = download,
    officialUrl = SPEECH_URL,
    labels = StoreLabels(
        "Bundled Persian speech", "Cached Persian speech", "Cached Persian speech",
        "bundled pronunciations", "pronunciations", "Persian speech status",
        "Persian speech update", "Persian speech", "readly-persian",
    ),
    decodePolicy = { json, _ -> DornaSpeech.parse(json) },
    encodePolicy = { it.json },
    versionOf = { it.version },
    compareVersions = SiteVersions::compareVersions,
    parseUpdate = { bytes, _, _ -> DornaSpeech.parse(bytes.toString(Charsets.UTF_8)) },
    isPolicyError = { it is IllegalArgumentException || it is JSONException },
    sameContent = { a, b -> a == b },
    immutableVersions = true,
    onWarn = warn,
)

/** Reuse the daily throttle, offline cache and manual check from the reading rules. */
internal class DornaUpdates(
    factory: () -> SpeechStore,
    enabled: () -> Boolean,
    background: (Runnable) -> Unit,
    warn: (String) -> Unit,
) : RuleUpdateCoordinator<SpeechStore, DornaSpeech, RuleUpdateResult>(
    factory, enabled, background,
    object : StoreOps<SpeechStore, DornaSpeech, RuleUpdateResult> {
        override fun checkForUpdates(store: SpeechStore, manual: Boolean) = store.checkForUpdates(manual)
        override fun status(store: SpeechStore) = store.status()
        override fun policy(store: SpeechStore) = store.policy()
        override fun startupNotice(store: SpeechStore) = store.startupNotice
        override fun isThrottled(result: RuleUpdateResult) = result is RuleUpdateResult.Throttled
    },
    CoordinatorLabels("Persian speech update", "Persian speech", "pronunciations"),
    warn,
) {
    fun current(): DornaSpeech = policyForReading()
        ?: throw IOException("Persian speech data could not be loaded. Check Pocket settings.")
}
