package com.vinext.voice

/** Pure policy for the preview AudioTrack; Android itself remains the final arbiter. */
internal object AudioLatencyPolicy {
    const val DEFAULT_SLICE_BYTES = 4_800

    /** Only rates the existing 1x/2x preview path can actually produce. */
    fun candidateRates(sampleRate: Int, nativeRate: Int?, preferNative: Boolean): List<Int> {
        fun compatible(rate: Int) = rate > 0 &&
            (rate == sampleRate || (sampleRate <= Int.MAX_VALUE / 2 && rate == sampleRate * 2))
        val native = nativeRate?.takeIf { compatible(it) }
        val preferred = if (preferNative && native != null) listOf(native) else emptyList()
        return (preferred + listOf(sampleRate, native ?: 0, 48_000, 44_100))
            .filter { compatible(it) }
            .distinct()
    }

    fun shouldRequestLowLatency(
        sdkInt: Int,
        allowed: Boolean,
        feature: Boolean,
        chosenRate: Int,
        nativeRate: Int?,
    ): Boolean = sdkInt >= 26 && allowed && feature && chosenRate > 0 && nativeRate == chosenRate

    fun safeBufferBytes(rawMin: Int, rate: Int): Int {
        val desired = maxOf(rawMin.toLong(), rate.toLong())
        return ((desired + 1) / 2 * 2).coerceAtMost(Int.MAX_VALUE - 1L).toInt()
    }

    fun sliceBytes(framesPerBuffer: Int?, lowLatency: Boolean): Int {
        if (!lowLatency) return DEFAULT_SLICE_BYTES
        val hardware = framesPerBuffer?.takeIf { it > 0 }?.coerceIn(1, 2_048) ?: 256
        // Two hardware buffers per write, two bytes per mono PCM16 sample.
        return (hardware * 2 * 2).coerceIn(512, DEFAULT_SLICE_BYTES) and 1.inv()
    }

    fun targetBufferFrames(rawMin: Int, framesPerBuffer: Int?, capacity: Int): Int {
        val hardware = framesPerBuffer?.takeIf { it > 0 }?.coerceIn(1, 4_096) ?: 256
        return maxOf(rawMin / 2, hardware * 4).coerceAtMost(capacity)
    }
}
