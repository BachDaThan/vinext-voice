package com.vinext.voice

/**
 * Engine gear-switching (chế độ chuyển số).
 *
 * AUTO        — VieNeu Turbo; VieNeu Nano when the battery is < 20%, the
 *               battery saver is on, or the phone is too weak for Turbo.
 * FORCE_TURBO / FORCE_NANO — the user locks the engine; nothing overrides it.
 *
 * [SpeechEngine] uses the other engine when the wanted one is not downloaded.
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

    /** [strong]: the phone has the memory and cores Turbo needs. */
    fun choose(
        mode: EngineMode,
        batteryPct: Int?,
        powerSave: Boolean,
        strong: Boolean = true,
    ): Tier =
        when (mode) {
            EngineMode.FORCE_TURBO -> Tier.TURBO
            EngineMode.FORCE_NANO -> Tier.NANO
            EngineMode.AUTO -> {
                val lowBattery = batteryPct != null && batteryPct < LOW_BATTERY_PCT
                if (lowBattery || powerSave || !strong) Tier.NANO else Tier.TURBO
            }
        }
}
