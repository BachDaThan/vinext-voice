package com.vinext.voice

/** CPU-thread policy shared by model loading and rendering.
 *
 * A normal phone uses at most half of its cores (capped at four). Weak
 * hardware, power saving, low battery and heat use one thread: adding workers
 * then costs more in scheduling and heat than it saves in latency.
 */
object AdaptiveThreading {

    data class State(
        val cores: Int,
        val strong: Boolean,
        val powerSave: Boolean = false,
        val hot: Boolean = false,
        val batteryPct: Int? = null,
    )

    fun threadsFor(state: State): Int {
        val lowBattery = state.batteryPct?.let { it in 0..19 } == true
        if (!state.strong || state.powerSave || state.hot || lowBattery) return 1
        return (state.cores.coerceAtLeast(1) / 2).coerceIn(1, 4)
    }
}
