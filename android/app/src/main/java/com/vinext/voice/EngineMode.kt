package com.vinext.voice

/**
 * Engine gear-switching (chế độ chuyển số).
 *
 * AUTO        — VieNeu Turbo; VieNeu Nano when the battery is < 20%, the
 *               battery saver is on, the battery is hot (>= 39 °C), or the phone
 *               is too weak for Turbo: [BatteryPolicy].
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
