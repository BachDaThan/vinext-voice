package com.vinext.voice

/**
 * Engine gear-switching (chế độ chuyển số).
 *
 * AUTO     — pick the quality engine (Turbo 48 kHz) unless the device is
 *            under stress: battery < 20% or battery-saver on, in which case
 *            the rung drops to Nano INT8 (half the bytes, ~48 M params).
 * FORCE_TURBO / FORCE_NANO — user locks the gear; battery never overrides.
 *
 * The policy itself is pure ([BatteryPolicy.choose]) so EngineModeTest can
 * exercise every combination without Android; the service only supplies
 * `batteryPct` (BatteryManager) and `powerSave` (PowerManager.isPowerSaveMode).
 */
enum class EngineMode(val prefKey: String) {
    AUTO("auto"),
    FORCE_TURBO("force_turbo"),
    FORCE_NANO("force_nano");

    companion object {
        fun fromPref(value: String?): EngineMode =
            entries.firstOrNull { it.prefKey == value } ?: AUTO
    }
}

object BatteryPolicy {

    /** Below this percentage AUTO drops a rung (user's spec: < 20%). */
    const val LOW_BATTERY_PCT = 20

    enum class Tier { TURBO, NANO }

    fun choose(mode: EngineMode, batteryPct: Int?, powerSave: Boolean): Tier =
        when (mode) {
            EngineMode.FORCE_TURBO -> Tier.TURBO
            EngineMode.FORCE_NANO -> Tier.NANO
            EngineMode.AUTO -> {
                val lowBattery = batteryPct != null && batteryPct < LOW_BATTERY_PCT
                if (lowBattery || powerSave) Tier.NANO else Tier.TURBO
            }
        }

    /** Human-readable reason (for logs / settings UI). */
    fun reason(mode: EngineMode, batteryPct: Int?, powerSave: Boolean): String =
        when (choose(mode, batteryPct, powerSave)) {
            Tier.TURBO -> if (mode == EngineMode.FORCE_TURBO) "forced" else "turbo (battery ok)"
            Tier.NANO -> when {
                mode == EngineMode.FORCE_NANO -> "forced nano"
                batteryPct != null && batteryPct < LOW_BATTERY_PCT ->
                    "nano (pin ${batteryPct}% < $LOW_BATTERY_PCT%)"
                else -> "nano (tiết kiệm pin)"
            }
        }
}
