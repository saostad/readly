package app.readly.playback

import app.readly.tts.pocket.PersianVoiceError

/**
 * The native reader already retried the rejected phrase in shorter pieces.
 * Replaying the whole sentence could repeat audio already sent to the speaker.
 * Keep configuration, runtime and device errors fatal.
 */
internal inline fun readSentence(synthesize: () -> Unit, onRejected: (PersianVoiceError) -> Unit) {
    try {
        synthesize()
    } catch (error: PersianVoiceError) {
        if (!error.unstableTake) throw error
        onRejected(error)
    }
}
