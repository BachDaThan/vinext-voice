package com.vinext.voice

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/** The saved gear and the facts about the phone [BatteryPolicy] decides on. */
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

    /** 64-bit, 6 cores and "4 GB" (the kernel keeps a part of it for itself). */
    val strong: Boolean =
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.let { am ->
            val memory = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
            !am.isLowRamDevice && memory.totalMem >= 3_300_000_000L &&
                Runtime.getRuntime().availableProcessors() >= 6 &&
                Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        } ?: false

    val tier: BatteryPolicy.Tier
        get() = BatteryPolicy.choose(mode, batteryPct, powerSave, strong)

    companion object {
        const val PREFS_NAME = "vinext_voice"
        const val PREF_MODE = "mode"
    }
}
