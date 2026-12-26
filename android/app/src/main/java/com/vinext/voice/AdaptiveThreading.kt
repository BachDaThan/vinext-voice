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
        val lowBattery = state.batteryPct?.let { it < 20 } == true
        if (!state.strong || state.powerSave || state.hot || lowBattery) return 1
        return (state.cores.coerceAtLeast(1) / 2).coerceIn(1, 4)
    }

    /**
     * Thread budget for piper-vi specifically.
     *
     * Piper-Vi's single small VITS graph gains nothing from more than two intra-op
     * threads on a big.LITTLE phone: with the generic cores/2 budget
     * (4 threads on an 8-core Snapdragon 730 = 2xCortex-A76 + 6xA55)
     * ONNX Runtime workers spill onto the little cores and every
     * barrier waits for the slowest. Capping at 2 keeps both workers on
     * the prime cores and first-audio latency lower (field log on the A71:
     * the retired autoregressive engine took 16-21 s per short passage with
     * 4 threads; the same budget keeps Piper-Vi at ~100 ms per sentence).
     * Devices below 8 cores keep the generic budget; weak/hot/
     * power-save states still collapse to one thread via [threadsFor].
     */
    fun fastThreadsFor(state: State): Int {
        val base = threadsFor(state)
        val cap = if (state.cores >= 8) 2 else Int.MAX_VALUE
        return minOf(base, cap).coerceAtLeast(1)
    }
}
