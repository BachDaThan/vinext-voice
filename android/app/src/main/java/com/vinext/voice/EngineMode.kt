package com.vinext.voice

/**
 * Engine gear-switching (chế độ chuyển số).
 *
 * AUTO        — VieNeu Turbo; VieNeu Nano when the battery is < 20%, the
 *               battery saver is on, the battery is hot (>= 39 °C), or the phone
 *               is too weak for Turbo: [BatteryPolicy].
 * FORCE_TURBO / FORCE_NANO — the user locks the engine; nothing overrides it.
 * BATTERY_SAVER — prefers Nano and uses one CPU thread, including on a strong
 * phone; the existing missing-engine fallback remains available.
 *
 * [SpeechEngine] uses the other engine when the wanted one is not downloaded.
 */
enum class EngineMode(val prefKey: String) {
    AUTO("auto"),
    FORCE_TURBO("force_turbo"),
    FORCE_NANO("force_nano"),
    BATTERY_SAVER("battery_saver");

    /** Automatic fallback is useful in AUTO and Battery Saver, but a manual
     *  quality/fast choice must not be silently changed by render speed. */
    val adaptive: Boolean get() = this == AUTO || this == BATTERY_SAVER

    companion object {
        fun fromPref(value: String?): EngineMode =
            entries.firstOrNull { it.prefKey == value } ?: AUTO
    }
}
