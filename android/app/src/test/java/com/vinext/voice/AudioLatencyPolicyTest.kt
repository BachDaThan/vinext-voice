package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioLatencyPolicyTest {

    @Test
    fun lowLatencyRequiresApiFeaturePolicyAndMatchingNativeRate() {
        assertTrue(AudioLatencyPolicy.shouldRequestLowLatency(26, true, true, 48_000, 48_000))
        assertFalse(AudioLatencyPolicy.shouldRequestLowLatency(25, true, true, 48_000, 48_000))
        assertFalse(AudioLatencyPolicy.shouldRequestLowLatency(30, false, true, 48_000, 48_000))
        assertFalse(AudioLatencyPolicy.shouldRequestLowLatency(30, true, false, 48_000, 48_000))
        assertFalse(AudioLatencyPolicy.shouldRequestLowLatency(30, true, true, 24_000, 48_000))
        assertFalse(AudioLatencyPolicy.shouldRequestLowLatency(30, true, true, 24_000, null))
    }

    @Test
    fun nativeTwoTimesRateCanUseTheExistingPreviewPath() {
        assertEquals(listOf(48_000, 24_000), AudioLatencyPolicy.candidateRates(24_000, 48_000, true))
        assertEquals(listOf(24_000, 48_000), AudioLatencyPolicy.candidateRates(24_000, 44_100, true))
        assertEquals(listOf(36_000), AudioLatencyPolicy.candidateRates(36_000, 48_000, true))
    }

    @Test
    fun bufferSizesStayEvenBoundedAndSafe() {
        val bytes = AudioLatencyPolicy.safeBufferBytes(1_001, 24_000)
        assertTrue(bytes >= 1_001)
        assertTrue(bytes >= 24_000)
        assertEquals(0, bytes % 2)

        val slice = AudioLatencyPolicy.sliceBytes(192, lowLatency = true)
        assertEquals(768, slice)
        assertEquals(0, slice % 2)
        assertEquals(AudioLatencyPolicy.DEFAULT_SLICE_BYTES,
            AudioLatencyPolicy.sliceBytes(192, lowLatency = false))
        assertTrue(AudioLatencyPolicy.sliceBytes(999_999, lowLatency = true) <=
            AudioLatencyPolicy.DEFAULT_SLICE_BYTES)

        assertEquals(1_024, AudioLatencyPolicy.targetBufferFrames(2_048, 256, 4_096))
        assertEquals(128, AudioLatencyPolicy.targetBufferFrames(2_048, 256, 128))
    }
}
