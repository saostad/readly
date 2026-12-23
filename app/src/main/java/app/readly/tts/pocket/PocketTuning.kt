package app.readly.tts.pocket

/**
 * Pocket generation tuning: the defaults that used to be scattered
 * constants, in one place.
 */
data class PocketTuning(
    /** Highest token budget per chunk. */
    val maxTokens: Int = 50,
    /** Lowest token budget per chunk. */
    val minTokens: Int = 8,
    /** Characters per window when pronouncing a sentence with G2P. */
    val g2pWindowChars: Int = 120,
    /** Sampling temperature for generation. */
    val temperature: Float = 0.3f,
    /** EOS logit threshold above which generation ends. */
    val eosThreshold: Float = -2.0f,
    /** Frames to keep generating after EOS. */
    val framesAfterEos: Int = 0,
    /** Sampler decode steps; 0 uses the model's own `sampler_decode_steps`. */
    val decodeSteps: Int = 0,
    /** Euler integration steps for the local radio converter only. */
    val dariushSteps: Int = 10,
    val sentenceFallSemitones: Float = 3f,
    val sentenceFallMs: Int = 300,
    val pitchFloorHz: Int = 100,
    val pitchCeilingHz: Int = 400,
    val voicingThreshold: Float = 0.63f,
    val presenceDb: Float = 2.5f,
    val noiseFloorDb: Float = -34f,
    val noiseDb: Float = 8f,
) {
    /**
     * @throws IllegalArgumentException naming the `pocket.*` key of the
     *   first out-of-range field, with the same ranges as the reference.
     */
    fun validate() {
        require(dariushSteps in 2..10) { "Mana → Dariush steps must be between 2 and 10" }
        require(noiseDb in 0f..15f) { "pocket.noise_db out of range (0..15)" }
        require(noiseFloorDb in -65f..-30f) { "pocket.noise_floor_db out of range (-65..-30)" }
        require(presenceDb in 0f..5f) { "pocket.presence_db out of range (0..5)" }
        require(maxTokens in 8..50) { "pocket.max_tokens must be between 8 and 50" }
        require(minTokens in 1..maxTokens) { "pocket.min_tokens must be between 1 and $maxTokens" }
        require(temperature.isFinite() && temperature in 0.0f..1.5f) {
            "pocket.temperature must be between 0 and 1.5"
        }
        require(decodeSteps in 0..4) { "pocket.decode_steps must be between 0 and 4" }
        require(eosThreshold.isFinite() && eosThreshold in -10.0f..10.0f) {
            "pocket.eos_threshold must be between -10 and 10"
        }
        require(framesAfterEos in 0..10) { "pocket.frames_after_eos must be between 0 and 10" }
        require(sentenceFallSemitones in 0f..6f) { "pocket.sentence_fall_semitones must be in 0..6" }
        require(sentenceFallMs in 100..600) { "pocket.sentence_fall_ms must be in 100..600" }
        require(pitchFloorHz in 60..180) { "pocket.pitch_floor_hz must be in 60..180" }
        require(pitchCeilingHz in 200..600) { "pocket.pitch_ceiling_hz must be in 200..600" }
        require(voicingThreshold in 0.5f..1f) { "pocket.voicing_threshold must be in 0.5..1" }
        require(g2pWindowChars in 40..1000) {
            "pocket.g2p_window_chars must be between 40 and 1000"
        }
    }
}

internal data class TextChunk(val text: String, val end: PocketAudio.PieceEnd, val fullStop: Boolean = false)
