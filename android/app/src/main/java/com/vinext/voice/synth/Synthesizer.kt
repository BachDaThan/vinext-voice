package com.vinext.voice.synth

/**
 * PCM synthesis backend (phase 3.2).
 *
 * The scaffold implements everything up to phonemes: router, chunker and G2P
 * are complete and unit-tested against vectors generated from the Python
 * reference. Turning phonemes into 24 kHz PCM requires the ONNX models
 * (VieNeu Turbo/Nano, Kokoro) with a load-on-demand runtime — deliberately
 * NOT faked here: until an implementation is wired in, VinextVoiceService
 * reports TextToSpeech.ERROR_SYNTHESIS instead of emitting placeholder audio.
 *
 * Planned backends (see docs/ANDROID_TTS.md roadmap):
 *   - VieNeu Turbo/Nano ONNX (Apache-2.0) for Vietnamese voices,
 *   - Kokoro ONNX (Apache-2.0) for en/ja/zh voices,
 *   - anime/VieNeu voice-cloning presets ride on the VieNeu backend.
 */
interface Synthesizer {

    /** Sample rate the backend produces (VieNeu 48 kHz, Kokoro 24 kHz). */
    val sampleRateHz: Int

    /**
     * Synthesize one chunk of text.
     *
     * @param phonemes G2P output for [text] (precomputed by the service).
     * @return PCM mono 16-bit little-endian samples.
     * @throws UnsupportedOperationException until phase 3.2 lands.
     */
    fun synthesize(text: String, phonemes: String): ShortArray
}
