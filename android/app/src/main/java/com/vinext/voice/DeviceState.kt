package com.vinext.voice

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** The saved gear and the facts about the phone [BatteryPolicy] decides on. */
class DeviceState(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val mode = EngineMode.fromPref(prefs.getString(PREF_MODE, null))
    val batteryPct: Int? =
        (appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
    val powerSave: Boolean =
        (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    /** The last battery broadcast is kept by Android: nothing to listen to. */
    val batteryTempTenths: Int? =
        appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }

    /** Battery temperature in °C (EXTRA_TEMPERATURE is in tenths), or null. */
    val batteryTempC: Double? = batteryTempTenths?.let { it / 10.0 }

    val hot: Boolean = heat.isHot(batteryTempTenths)

    /** "Tự động phân vai" (auto-casting) toggle, Setup page / request param. */
    val autoCast: Boolean = prefs.getBoolean(PREF_AUTOCAST, false)

    /** Anime tone-color toggle; needs a reference WAV in [toneColorRefFile]. */
    val toneColor: Boolean = prefs.getBoolean(PREF_TONE_COLOR, PREF_TONE_COLOR_DEFAULT)

    /** Copied reference clip (3–8 s WAV) for tone-color transfer. */
    val toneColorRefFile: File = File(appContext.filesDir, TONE_REF_NAME)

    /** 64-bit, 6 cores and "4 GB" (the kernel keeps a part of it for itself). */
    val strong: Boolean =
        (appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.let { am ->
            val memory = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
            !am.isLowRamDevice && memory.totalMem >= 3_300_000_000L &&
                Runtime.getRuntime().availableProcessors() >= 6 &&
                Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        } ?: false

    val tier: BatteryPolicy.Tier
        get() = BatteryPolicy.choose(mode, batteryPct, powerSave, strong, hot)

    private fun policyState() = AdaptiveThreading.State(
        cores = Runtime.getRuntime().availableProcessors(),
        strong = strong,
        powerSave = powerSave,
        hot = hot,
        batteryPct = batteryPct,
    )

    /** Device policy before the thermal governor narrows it. */
    private fun policyThreads(): Int =
        if (mode == EngineMode.BATTERY_SAVER) 1 else AdaptiveThreading.threadsFor(policyState())

    /** Fast-engine policy before the governor narrows it (see [AdaptiveThreading.fastThreadsFor]). */
    private fun fastPolicyThreads(): Int =
        if (mode == EngineMode.BATTERY_SAVER) 1 else AdaptiveThreading.fastThreadsFor(policyState())

    /**
     * Re-evaluated for each model load/render; ORT thread pools are fixed
     * when a session is created, so SpeechEngine reloads an idle model when
     * this value changes. The thermal governor (PID over real battery
     * temperature/pct) may only narrow this count — see [GovernorPolicy].
     */
    val cpuThreads: Int
        get() {
            val base = policyThreads()
            val decision = governorDecision() ?: return base
            return GovernorPolicy.effectiveThreads(base, decision.threads, decision.throttled)
        }

    /**
     * Threads for piper-vi sessions: the 2-prime-core cap on 8-core
     * big.LITTLE phones (see [AdaptiveThreading.fastThreadsFor]), with
     * the same governor narrowing as [cpuThreads].
     */
    val fastThreads: Int
        get() {
            val base = fastPolicyThreads()
            val decision = governorDecision() ?: return base
            return GovernorPolicy.effectiveThreads(base, decision.threads, decision.throttled)
        }

    /** Governor cooldown for background (prefetch) rendering pacing. */
    fun cooldownMs(): Int = governorDecision()?.cooldownMs ?: 0

    /**
     * Latest governor decision, stepping the shared PID at most every
     * [GOVERNOR_STEP_MS]. Null when the phone reports no temperature.
     * Native PID when libvinext_voice_sdk.so is present (identical
     * constants, host-verified), Kotlin port otherwise.
     */
    fun governorDecision(): ThermalGovernor.Decision? {
        val tempC = batteryTempC ?: return null
        val pct = batteryPct?.toDouble() ?: return null
        return synchronized(governorLock) {
            val now = System.nanoTime()
            val cached = lastDecision
            val cachedAt = lastDecisionAt.get()
            if (cached != null && now - cachedAt < GOVERNOR_STEP_NANOS) return cached
            val dtSec = if (cachedAt == 0L) DEFAULT_DT_SEC else
                ((now - cachedAt) / 1e9).coerceIn(0.001, 10.0)
            val decision = nativeGovernorOrNull()?.update(tempC, pct, dtSec)
                ?: kotlinGovernor.update(tempC, pct, dtSec)
            lastDecision = decision
            lastDecisionAt.set(now)
            decision
        }
    }

    /** Load the tone-color reference at [targetRate], or null when unusable. */
    fun toneColorRefPcm16(targetRate: Int): ByteArray? {
        if (!toneColor || !toneColorRefFile.isFile) return null
        return try {
            AnimeToneColor.loadWav(toneColorRefFile, targetRate).pcm16
        } catch (t: Throwable) {
            null
        }
    }

    companion object {
        const val PREFS_NAME = "vinext_voice"
        const val PREF_MODE = "mode"
        const val PREF_AUTOCAST = "auto_cast"
        const val PREF_TONE_COLOR = "tone_color"
        const val PREF_TONE_COLOR_DEFAULT = false

        /** Reference clip file name inside filesDir (picker copies it here). */
        const val TONE_REF_NAME = "anime_ref.wav"

        /** Remembers between requests that the phone is still cooling down. */
        private val heat = HeatGuard()

        private val governorLock = Any()
        private val kotlinGovernor = ThermalGovernor(ThermalGovernor.DEFAULT_TARGET_C)

        @Volatile
        private var lastDecision: ThermalGovernor.Decision? = null
        private val lastDecisionAt = AtomicLong(0)

        @Volatile
        private var sharedNativeGovernor: NativeVoiceCore.NativeGovernor? = null

        @Volatile
        private var nativeGovernorTried = false

        private fun nativeGovernorOrNull(): NativeVoiceCore.NativeGovernor? {
            if (!nativeGovernorTried) {
                nativeGovernorTried = true
                sharedNativeGovernor = NativeVoiceCore.governor(ThermalGovernor.DEFAULT_TARGET_C)
            }
            return sharedNativeGovernor
        }

        private const val DEFAULT_DT_SEC = 1.0
        private const val GOVERNOR_STEP_MS = 250L
        private const val GOVERNOR_STEP_NANOS = GOVERNOR_STEP_MS * 1_000_000L
    }
}
