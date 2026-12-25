package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OMEGA Hạng mục 1.3 / Black-Swan #3: thermal + battery governor.
 *
 * Expected vectors are computed by hand from the same constants as the C
 * original (vxs_governor.c: kp .045, ki .008, kd .0005, target 39 °C,
 * integral clamp ±20, derivative clamp ±50, battery caps .72/.50 at
 * <20 %/<10 %, .35 at ≥43 °C, forced .125 at ≥46 °C). The C side is
 * host-verified by scripts/host_test_voice_sdk.sh; these vectors pin the
 * Kotlin port to the identical recurrence. Device audio-break behaviour
 * itself needs a phone (docs/OMEGA_UPGRADE.md).
 */
class ThermalGovernorTest {

    private fun ThermalGovernor.step(temp: Double, batt: Double = 80.0, dt: Double = 1.0) =
        update(temp, batt, dt)

    @Test
    fun coolSteadyDeviceRunsUnthrottled() {
        val g = ThermalGovernor()
        // error -14, integral clamps at -20 after step 2; control < 0 → scale 1.
        val first = g.step(25.0)
        assertEquals(8, first.threads)
        assertEquals(0, first.cooldownMs)
        assertFalse(first.throttled)
        assertEquals(1.0f, first.frequencyScale, 0.0f)
        val second = g.step(25.0)
        assertEquals(8, second.threads)
        assertEquals(0, second.cooldownMs)
    }

    @Test
    fun exactlyAtTargetStaysUnthrottled() {
        val g = ThermalGovernor()
        val d = g.step(39.0)
        assertEquals(8, d.threads)
        assertEquals(0, d.cooldownMs)
        assertFalse(d.throttled)
    }

    @Test
    fun warmRampProducesExactPidDecision() {
        val g = ThermalGovernor()
        g.step(35.0) // integral -4
        // 40 °C: deriv 5, error 1, integral -3 →
        // control = .045 - .024 + .0025 = .0235 → scale .9765
        val d = g.step(40.0)
        assertEquals(0.9765f, d.frequencyScale, 1e-6f)
        assertEquals(7, d.threads) // 1 + (0.9765*7).toInt() = 1 + 6
        assertEquals(23, d.cooldownMs) // (1-.9765)*1000 = 23.5 → 23
        assertFalse(d.throttled) // .9765 >= .90: narrowed threads, not pinned to 1
    }

    @Test
    fun hotAt43CapsScaleToPoint35() {
        val g = ThermalGovernor()
        // error 5, integral 5 → control .225 + .04 = .265 → scale .735 → cap .35
        val d = g.step(44.0)
        assertEquals(0.35f, d.frequencyScale, 0.0f)
        assertEquals(3, d.threads) // 1 + (0.35*7).toInt() = 1 + 2
        assertEquals(650, d.cooldownMs)
        assertTrue(d.throttled)
    }

    @Test
    fun emergencyZone46ForcesMinimumScale() {
        val g = ThermalGovernor()
        val d = g.step(46.0)
        assertEquals(0.125f, d.frequencyScale, 0.0f)
        assertEquals(1, d.threads)
        assertEquals(875, d.cooldownMs)
        assertTrue(d.throttled)
        assertTrue(GovernorPolicy.emergency(46.0))
        assertFalse(GovernorPolicy.emergency(45.9))
        assertFalse(GovernorPolicy.emergency(Double.NaN))
    }

    @Test
    fun lowBatteryCapsEvenWhenCool() {
        // Black-Swan #3: battery < 15 % must lower load safely.
        val g = ThermalGovernor()
        val d = g.step(25.0, batt = 5.0) // scale 1.0 → capped .50
        assertEquals(0.50f, d.frequencyScale, 0.0f)
        assertEquals(4, d.threads) // 1 + (0.5*7).toInt()
        assertEquals(500, d.cooldownMs)
        val g2 = ThermalGovernor()
        val d2 = g2.step(25.0, batt = 15.0) // capped .72
        assertEquals(0.72f, d2.frequencyScale, 1e-6f)
        assertEquals(6, d2.threads) // 1 + (0.72*7).toInt() = 1 + 5
    }

    @Test
    fun sensorJumpDerivativeIsClamped() {
        val g = ThermalGovernor()
        g.step(0.0)
        // Raw derivative would be (100-0)/0.1 = 1000 °C/s; clamped to 50.
        // ≥46 °C forces scale .125 regardless, so the kick cannot speed up.
        val d = g.update(100.0, 80.0, 0.1)
        assertEquals(0.125f, d.frequencyScale, 0.0f)
        assertEquals(1, d.threads)
    }

    @Test
    fun invalidReadingsFailClosedToConservative() {
        val g = ThermalGovernor()
        val expected = ThermalGovernor.CONSERVATIVE
        assertEquals(expected, g.update(Double.NaN, 80.0, 1.0))
        assertEquals(expected, g.update(30.0, Double.POSITIVE_INFINITY, 1.0))
        assertEquals(expected, g.update(30.0, 101.0, 1.0))
        assertEquals(expected, g.update(30.0, -1.0, 1.0))
        assertEquals(expected, g.update(30.0, 80.0, 0.0))
        assertEquals(expected, g.update(30.0, 80.0, 11.0))
        assertEquals(1, expected.threads)
        assertEquals(1000, expected.cooldownMs)
    }

    @Test
    fun sustainedHeatCannotWindUpTheIntegral() {
        val g = ThermalGovernor()
        repeat(50) { g.step(30.0, dt = 10.0) } // integral would be -4500 unclamped
        val d = g.step(39.0, dt = 10.0)
        // integral clamped at -20 → control = 0 + .008*(-20) + 0 < 0 → scale 1
        assertEquals(1.0f, d.frequencyScale, 0.0f)
        assertEquals(8, d.threads)
    }

    @Test
    fun governorOnlyNarrowsDevicePolicy() {
        assertEquals(4, GovernorPolicy.effectiveThreads(policyThreads = 4, governorThreads = 8, throttled = false))
        assertEquals(2, GovernorPolicy.effectiveThreads(policyThreads = 4, governorThreads = 2, throttled = false))
        assertEquals(1, GovernorPolicy.effectiveThreads(policyThreads = 4, governorThreads = 8, throttled = true))
        assertEquals(1, GovernorPolicy.effectiveThreads(policyThreads = 0, governorThreads = 8, throttled = false))
    }
}
