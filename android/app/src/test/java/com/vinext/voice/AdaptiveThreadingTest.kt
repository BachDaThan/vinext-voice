package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveThreadingTest {

    @Test
    fun strongPhoneUsesAtMostHalfTheCores() {
        assertEquals(1, AdaptiveThreading.threadsFor(AdaptiveThreading.State(1, strong = true)))
        assertEquals(2, AdaptiveThreading.threadsFor(AdaptiveThreading.State(4, strong = true)))
        assertEquals(4, AdaptiveThreading.threadsFor(AdaptiveThreading.State(8, strong = true)))
        assertEquals(4, AdaptiveThreading.threadsFor(AdaptiveThreading.State(32, strong = true)))
    }

    @Test
    fun resourcePressureFallsBackToOneThread() {
        for (state in listOf(
            AdaptiveThreading.State(8, strong = false),
            AdaptiveThreading.State(8, strong = true, powerSave = true),
            AdaptiveThreading.State(8, strong = true, hot = true),
            AdaptiveThreading.State(8, strong = true, batteryPct = 19),
            AdaptiveThreading.State(8, strong = true, batteryPct = 0),
            AdaptiveThreading.State(8, strong = true, batteryPct = -1),
        )) {
            assertEquals(1, AdaptiveThreading.threadsFor(state))
        }
        assertEquals(4, AdaptiveThreading.threadsFor(AdaptiveThreading.State(8, strong = true, batteryPct = 20)))
    }

    @Test
    fun invalidCoreCountIsSafe() {
        assertEquals(1, AdaptiveThreading.threadsFor(AdaptiveThreading.State(0, strong = true)))
        assertEquals(1, AdaptiveThreading.threadsFor(AdaptiveThreading.State(-4, strong = true)))
    }
}
