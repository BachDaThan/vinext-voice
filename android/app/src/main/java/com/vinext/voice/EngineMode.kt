package com.vinext.voice

/**
 * Engine gear-switching (chế độ chuyển số).
 *
 * AUTO        — ViZipVoice; Piper-Vi when the battery is < 20 %, the battery
 *               saver is on, the battery is hot (>= 39 °C), or the phone is too
 *               weak for a flow-matching render: [BatteryPolicy].
 * FORCE_VIZIPVOICE / FORCE_PIPER — the user locks the engine; nothing overrides it.
 * BATTERY_SAVER — prefers Piper-Vi and uses one CPU thread, including on a
 *               strong phone; the existing missing-engine fallback remains.
 *
 * [SpeechEngine] uses the other engine when the wanted one is not downloaded.
 *
 * The stored keys keep their old `force_turbo` / `force_nano` spelling readable
 * through [fromPref]: a user who chose "Turbo" before the 11.0 upgrade keeps
 * the quality engine instead of silently dropping to AUTO.
 */
enum class EngineMode(val prefKey: String) {
    AUTO("auto"),
    FORCE_VIZIPVOICE("force_vizipvoice"),
    FORCE_PIPER("force_piper"),
    BATTERY_SAVER("battery_saver");

    /** Automatic fallback is useful in AUTO and Battery Saver, but a manual
     *  quality/fast choice must not be silently changed by render speed. */
    val adaptive: Boolean get() = this == AUTO || this == BATTERY_SAVER

    companion object {
        /** Values written by releases before the ViZipVoice engine existed. */
        private val LEGACY = mapOf(
            "force_turbo" to FORCE_VIZIPVOICE,
            "force_nano" to FORCE_PIPER,
        )

        fun fromPref(value: String?): EngineMode =
            entries.firstOrNull { it.prefKey == value } ?: LEGACY[value] ?: AUTO
    }
}
