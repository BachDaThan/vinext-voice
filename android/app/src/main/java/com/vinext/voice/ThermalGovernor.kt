package com.vinext.voice

import kotlin.math.abs

/**
 * Thermal/battery governor: a PID over battery temperature that decides how
 * many ORT threads synthesis may use and how long to cool down between
 * chunks. Pure-Kotlin port of ViNext `vxs_governor.c` (same gains, clamps and
 * fail-closed invalid-input behaviour; verified against the C original by
 * scripts/host_test_voice_sdk.sh and by ThermalGovernorTest).
 *
 * Three algorithms were compared (docs/OMEGA_UPGRADE.md):
 *  1. threshold only (HeatGuard alone): simple, but bang-bang oscillation
 *     around 39 °C reloads models; already exists as the outer tier switch.
 *  2. this PID: smooth frequency scale, derivative clamped so sensor jumps
 *     cannot kick it, integral clamped so a hot afternoon cannot wind up.
 *  3. fixed table by (temp, pct): predictable, but 40+ magic cells to keep
 *     in sync between Kotlin and C.
 * Chosen: 2, with 1 kept as the engine-tier guard and the native PID used
 * verbatim when libvinext_voice_sdk.so is present.
 */
class ThermalGovernor(private val targetTempC: Double = 39.0) {

    data class Decision(
        val threads: Int,
        val cooldownMs: Int,
        val throttled: Boolean,
        val frequencyScale: Float,
    )

    private var integral = 0.0
    private var previousTempC = 0.0
    private var initialized = false

    /**
     * One control step. [dtSec] is the real interval since the last step;
     * NaN/Inf or out-of-range readings fail closed to [CONSERVATIVE]
     * (1 thread, 1 s cooldown) — a broken sensor must slow speech down,
     * never speed it up.
     */
    @Synchronized
    fun update(tempC: Double, batteryPct: Double, dtSec: Double): Decision {
        if (!tempC.isFinite() || !batteryPct.isFinite() || !dtSec.isFinite() ||
            batteryPct < 0.0 || batteryPct > 100.0 || dtSec <= 0.0 || dtSec > 10.0
        ) {
            return CONSERVATIVE
        }
        if (!initialized) {
            previousTempC = tempC
            integral = 0.0
            initialized = true
        }
        val derivative = ((tempC - previousTempC) / dtSec).coerceIn(-50.0, 50.0)
        previousTempC = tempC

        val error = tempC - targetTempC
        integral = (integral + error * dtSec).coerceIn(-20.0, 20.0)
        val control = KP * error + KI * integral + KD * derivative
        var scale = 1.0 - maxOf(control, 0.0)
        if (batteryPct < 20.0 && scale > 0.72) scale = 0.72
        if (batteryPct < 10.0 && scale > 0.50) scale = 0.50
        if (tempC >= 43.0 && scale > 0.35) scale = 0.35
        if (tempC >= 46.0) scale = 0.125
        scale = scale.coerceIn(0.125, 1.0)

        val threads = (1 + (scale * 7.0).toInt()).coerceIn(1, 8)
        val cooldown = ((1.0 - scale) * 1000.0).toInt().coerceIn(0, 1000)
        return Decision(
            threads = threads,
            cooldownMs = cooldown,
            throttled = scale < 0.90,
            frequencyScale = scale.toFloat(),
        )
    }

    companion object {
        private const val KP = 0.045
        private const val KI = 0.008
        private const val KD = 0.0005

        /** One thread and a full cooldown: the safe answer to bad data. */
        val CONSERVATIVE = Decision(threads = 1, cooldownMs = 1000, throttled = true, frequencyScale = 0.125f)

        /** Target the governor was tuned for (>= 39 °C throttles, see BatteryPolicy). */
        const val DEFAULT_TARGET_C = 39.0
    }
}

/**
 * How [AdaptiveThreading] and the governor combine: the governor may only
 * reduce the thread count the device policy picked, never raise it, and a
 * throttled decision pins synthesis to one thread. Pure function for tests.
 */
object GovernorPolicy {
    fun effectiveThreads(policyThreads: Int, governorThreads: Int, throttled: Boolean): Int {
        if (throttled) return 1
        return minOf(policyThreads.coerceAtLeast(1), governorThreads.coerceAtLeast(1))
    }

    /** True when the device is in the governor's emergency zone (>= 46 °C). */
    fun emergency(tempC: Double): Boolean = tempC.isFinite() && tempC >= 46.0

    /** Defensive absolute peak for bucket math; keeps isFinite obvious. */
    internal fun finiteAbs(x: Float): Float = if (abs(x).isFinite()) abs(x) else 0f
}
