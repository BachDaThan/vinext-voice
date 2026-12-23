package com.vinext.voice

/**
 * Engine gear-switching (chế độ chuyển số).
 *
 * AUTO        — the quality tier, unless the battery is < 20% or the battery
 *               saver is on: then the light tier.
 * FORCE_TURBO / FORCE_NANO — the user locks the tier; battery never overrides.
 *
 * Only Nano runs on the phone so far, so the tiers are Nano at 16 and at 8
 * sampling steps (`BatteryPolicy.Tier.quality`).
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
}
