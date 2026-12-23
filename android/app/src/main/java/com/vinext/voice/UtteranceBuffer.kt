package com.vinext.voice

import java.util.ArrayDeque

/**
 * Coalesces the rapid-fire short utterances a reader app (vBook/FBReader)
 * emits — "lắt nhắt trong 150 ms" — into one synthesis job so consecutive
 * lines play back without a gap.
 *
 * Debounce semantics (pure logic; the service only supplies a clock and a
 * timer):
 *  - first arrival of a burst -> HOLD up to [windowMs] waiting for the next
 *    line (readers queue the next sentence almost immediately);
 *  - every arrival RESETS the quiet-window deadline (classic debounce) but
 *    the total hold is capped at [maxHoldMs] so a slow producer can never
 *    stall playback indefinitely;
 *  - when the deadline passes (or the cap hits) -> FLUSH with every queued
 *    text, in arrival order; the flusher synthesizes them back-to-back
 *    (zero inter-line gap — that is the whole point).
 *
 * No Android dependencies: `clock` and the caller's timer make it fully
 * unit-testable (UtteranceBufferTest drives a fake clock).
 */
class UtteranceBuffer(
    private val windowMs: Long = 150,
    private val maxHoldMs: Long = 300,
    private val clock: () -> Long,
) {

    sealed class Decision {
        /** Hold the batch; call again (timer) after [retryInMs]. */
        data class Hold(val retryInMs: Long) : Decision()

        /** Flush these texts now, in arrival order. */
        data class Flush(val texts: List<String>) : Decision()
    }

    private val queued = ArrayDeque<String>()
    private var burstStartAt: Long = -1
    private var deadlineAt: Long = -1

    val pendingCount: Int get() = queued.size

    /** Submit the next utterance; returns what to do right now. */
    fun submit(text: String): Decision {
        val now = clock()
        if (queued.isEmpty()) {
            burstStartAt = now
            deadlineAt = now + windowMs
            queued.addLast(text)
            return Decision.Hold(windowMs)
        }
        queued.addLast(text)
        // debounce: a new arrival extends the quiet window...
        val extended = now + windowMs
        // ...but the cap wins: never hold past maxHoldMs from burst start.
        deadlineAt = minOf(extended, burstStartAt + maxHoldMs)
        val remaining = deadlineAt - now
        return if (remaining > 0) Decision.Hold(remaining) else flushNow()
    }

    /** Timer tick: flush if the deadline passed, else report remaining wait. */
    fun onTimer(): Decision {
        if (queued.isEmpty()) return Decision.Hold(windowMs)
        val now = clock()
        return if (now >= deadlineAt) flushNow() else Decision.Hold(deadlineAt - now)
    }

    /** Force-flush regardless of timers (onStop / engine switch). */
    fun flush(): Decision {
        if (queued.isEmpty()) return Decision.Hold(windowMs)
        return flushNow()
    }

    private fun flushNow(): Decision {
        val texts = queued.toList()
        queued.clear()
        burstStartAt = -1
        deadlineAt = -1
        return Decision.Flush(texts)
    }
}
