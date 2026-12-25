package com.vinext.voice

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

    /** The last battery broadcast is kept by Android: nothing to listen to. */
    val hot: Boolean = heat.isHot(
        context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE),
    )

    /** 64-bit, 6 cores and "4 GB" (the kernel keeps a part of it for itself). */
    val strong: Boolean =
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.let { am ->
            val memory = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
            !am.isLowRamDevice && memory.totalMem >= 3_300_000_000L &&
                Runtime.getRuntime().availableProcessors() >= 6 &&
                Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        } ?: false

    val tier: BatteryPolicy.Tier
        get() = BatteryPolicy.choose(mode, batteryPct, powerSave, strong, hot)

    /** Re-evaluated for each model load/render; ORT thread pools are fixed
     *  when a session is created, so SpeechEngine reloads an idle model when
     *  this value changes. */
    val cpuThreads: Int
        get() = if (mode == EngineMode.BATTERY_SAVER) 1 else AdaptiveThreading.threadsFor(
            AdaptiveThreading.State(
                cores = Runtime.getRuntime().availableProcessors(),
                strong = strong,
                powerSave = powerSave,
                hot = hot,
                batteryPct = batteryPct,
            ),
        )

    companion object {
        const val PREFS_NAME = "vinext_voice"
        const val PREF_MODE = "mode"

        /** Remembers between requests that the phone is still cooling down. */
        private val heat = HeatGuard()
    }
}
