package com.vinext.voice.g2p

/**
 * Grapheme-to-phoneme front end.
 *
 * Output format: sea-g2p's IPA-like phoneme strings (tones as trailing digits
 * after the nucleus, e.g. `tʃˈaː2w` for "chào"). The Vietnamese implementation
 * is a lookup table generated from real sea-g2p output with a 100% parity
 * gate (scripts/gen_android_assets.py); espeak-ng implements other languages
 * behind the -PwithEspeakNg flavor.
 */
interface G2p {
    /** Convert one text chunk to phonemes. */
    fun convert(text: String): String
}
