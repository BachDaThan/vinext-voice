package com.vinext.voice

import kotlin.math.abs

/**
 * Peak-per-bucket levels of the PCM actually handed to the sink, for the
 * mini-player waveform. Fixed ring buffers, no allocation after construction:
 * [offer] runs on the audio write path and must stay allocation-free.
 *
 * The UI reads with [snapshotInto] into a reused array. Buckets are ordered
 * oldest..newest left..right, exactly like a scrolling waveform.
 */
class AmplitudeBuckets(
    buckets: Int = DEFAULT_BUCKETS,
    private val framesPerBucket: Int = DEFAULT_FRAMES_PER_BUCKET,
) {
    init {
        require(buckets >= 4) { "buckets >= 4" }
        require(framesPerBucket >= 64) { "framesPerBucket >= 64" }
    }

    private val peaks = FloatArray(buckets)
    private val count = buckets

    /** Write cursor (next bucket to fill), guarded by [lock] for offer vs read. */
    private val lock = Any()
    private var head = 0
    private var filled = 0
    private var pendingPeak = 0f
    private var pendingFrames = 0

    /** Feed one PCM16 slice (little-endian mono). Zero allocation. */
    fun offer(pcm: ByteArray, offset: Int, lengthBytes: Int) {
        if (lengthBytes < 2) return
        var frames = lengthBytes / 2
        var at = offset
        synchronized(lock) {
            while (frames > 0) {
                val room = framesPerBucket - pendingFrames
                val take = minOf(room, frames)
                var i = 0
                while (i < take) {
                    val s = (pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)
                    val v = abs(s.toFloat()) / 32768f
                    if (v > pendingPeak) pendingPeak = v
                    at += 2
                    i++
                }
                pendingFrames += take
                frames -= take
                if (pendingFrames >= framesPerBucket) {
                    peaks[head] = pendingPeak
                    head = (head + 1) % count
                    if (filled < count) filled++
                    pendingPeak = 0f
                    pendingFrames = 0
                }
            }
        }
    }

    /** Copy levels oldest..newest into [out] (zero-filled tail while sparse). */
    fun snapshotInto(out: FloatArray) {
        synchronized(lock) {
            val n = minOf(out.size, count)
            val start = (head - filled + count) % count
            for (i in 0 until n) {
                out[i] = if (i < filled) peaks[(start + i) % count] else 0f
            }
            if (filled > 0 && pendingFrames > 0) {
                // Show the in-progress bucket at the right edge.
                out[minOf(filled, n - 1)] = pendingPeak
            }
        }
    }

    /** Forget everything (new preview starts from silence). */
    fun reset() {
        synchronized(lock) {
            peaks.fill(0f)
            head = 0
            filled = 0
            pendingPeak = 0f
            pendingFrames = 0
        }
    }

    /** The current in-progress peak (0..1); 0 when nothing was offered. */
    fun currentPeak(): Float = synchronized(lock) { pendingPeak }

    fun size(): Int = count

    companion object {
        const val DEFAULT_BUCKETS = 56
        const val DEFAULT_FRAMES_PER_BUCKET = 2048 // ~85 ms at 24 kHz, ~43 ms at 48 kHz
    }
}
