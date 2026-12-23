package com.vinext.voice

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager

/** The saved gear and the battery facts [BatteryPolicy] decides on. */
class DeviceState(context: Context) {
    val mode = EngineMode.fromPref(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(PREF_MODE, null),
    )
    val batteryPct: Int? =
        (context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
    val powerSave: Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    val tier: BatteryPolicy.Tier get() = BatteryPolicy.choose(mode, batteryPct, powerSave)

    companion object {
        const val PREFS_NAME = "vinext_voice"
        const val PREF_MODE = "mode"
    }
}
