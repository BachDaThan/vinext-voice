package com.vinext.voice

/** ViZipVoice or Piper-Vi, from the user's gear and the state of the phone. */
object BatteryPolicy {

    /** Below this percentage AUTO drops a rung (user's spec: < 20%). */
    const val LOW_BATTERY_PCT = 20

    /** From here on AUTO drops a rung too (user's spec: >= 39 °C). */
    const val HOT_TENTHS = 390

    /** ViZipVoice comes back below this, see [HeatGuard]. */
    const val COOL_TENTHS = 370

    enum class Tier { VIZIPVOICE, PIPER }

    /**
     * [strong]: the phone has the memory and cores ViZipVoice needs.
     * [hot]: the battery is too warm, by [HeatGuard].
     */
    fun choose(
        mode: EngineMode,
        batteryPct: Int?,
        powerSave: Boolean,
        strong: Boolean = true,
        hot: Boolean = false,
    ): Tier =
        when (mode) {
            EngineMode.FORCE_VIZIPVOICE -> Tier.VIZIPVOICE
            EngineMode.FORCE_PIPER, EngineMode.BATTERY_SAVER -> Tier.PIPER
            EngineMode.AUTO -> {
                val lowBattery = batteryPct != null && batteryPct < LOW_BATTERY_PCT
                if (lowBattery || powerSave || hot || !strong) Tier.PIPER else Tier.VIZIPVOICE
            }
        }
}

/**
 * Whether the battery is too warm for the flow-matching engine.
 *
 * Hot from 39 °C until it has cooled below 37 °C. With one threshold a battery
 * hovering around it would change the engine, and often the speaker, every few
 * sentences, and load a model each time (BatteryPolicyTest counts it).
 */
class HeatGuard {
    private var hot = false

    /** [tenths]: `BatteryManager.EXTRA_TEMPERATURE`, 390 = 39.0 °C. */
    @Synchronized
    fun isHot(tenths: Int?): Boolean {
        // No sensor, or one that talks nonsense: nothing new is known.
        if (tenths == null || tenths !in -400..1200) return hot
        hot = tenths >= (if (hot) BatteryPolicy.COOL_TENTHS else BatteryPolicy.HOT_TENTHS)
        return hot
    }
}
