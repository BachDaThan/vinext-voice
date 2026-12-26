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

    /**
     * Field fix (Galaxy A71, Snapdragon 730 2xA76+6xA55): nano sessions
     * must not use the generic cores/2 budget (4 threads) — workers spill
     * onto the little cores and latency explodes. Cap is 2 threads on
     * 8+ core big.LITTLE phones; smaller phones keep the generic budget.
     */
    @Test
    fun nanoThreadBudgetCapsAtTwoPrimeCoresOnEightCorePhones() {
        assertEquals(2, AdaptiveThreading.fastThreadsFor(AdaptiveThreading.State(8, strong = true)))
        assertEquals(2, AdaptiveThreading.fastThreadsFor(AdaptiveThreading.State(16, strong = true)))
        // Below 8 cores the generic budget stands (6 cores -> 3).
        assertEquals(3, AdaptiveThreading.fastThreadsFor(AdaptiveThreading.State(6, strong = true)))
        assertEquals(2, AdaptiveThreading.fastThreadsFor(AdaptiveThreading.State(4, strong = true)))
        assertEquals(1, AdaptiveThreading.fastThreadsFor(AdaptiveThreading.State(2, strong = true)))
        assertEquals(1, AdaptiveThreading.fastThreadsFor(AdaptiveThreading.State(1, strong = true)))
    }

    @Test
    fun nanoThreadBudgetStillCollapsesUnderPressure() {
        for (state in listOf(
            AdaptiveThreading.State(8, strong = false),
            AdaptiveThreading.State(8, strong = true, powerSave = true),
            AdaptiveThreading.State(8, strong = true, hot = true),
            AdaptiveThreading.State(8, strong = true, batteryPct = 10),
            AdaptiveThreading.State(0, strong = true),
        )) {
            assertEquals(1, AdaptiveThreading.fastThreadsFor(state))
        }
    }

    @Test
    fun invalidCoreCountIsSafe() {
        assertEquals(1, AdaptiveThreading.threadsFor(AdaptiveThreading.State(0, strong = true)))
        assertEquals(1, AdaptiveThreading.threadsFor(AdaptiveThreading.State(-4, strong = true)))
    }
}
