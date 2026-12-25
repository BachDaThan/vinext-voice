package com.vinext.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Plays speech for the control panel's "try it" button. */
class AudioTrackSink(
    private val stopped: () -> Boolean,
    private val audioManager: AudioManager? = null,
    /** Conservative device policy: weak/hot/power-saving phones keep the safe path. */
    private val lowLatencyAllowed: Boolean = false,
    private val lowLatencyFeature: Boolean = false,
) : SpeechSink {

    /** Optional live PCM levels for the mini-player waveform (preview). */
    @Volatile
    var levels: AmplitudeBuckets? = null

    private val track = AtomicReference<AudioTrack?>()
    private val cancelled = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)

    @Volatile
    private var written = 0

    @Volatile
    private var upsample2x = false

    @Volatile
    private var sliceBytes = SLICE_BYTES

    @Volatile
    private var lowLatencyTrack = false

    @Volatile
    private var observedUnderruns = 0

    /** The 2x preview path also reuses its temporary PCM array. */
    private val stretchBuffers = BoundedBufferPool<ByteArray>(
        create = { ByteArray(it) },
        capacity = { it.size },
        maxBuffers = 2,
        maxBytes = 1024 * 1024,
        maxBufferBytes = 256 * 1024,
    )

    override fun start(sampleRate: Int): Boolean {
        if (cancelled.get() || finishing.get()) return false
        written = 0
        upsample2x = false
        sliceBytes = SLICE_BYTES
        lowLatencyTrack = false
        observedUnderruns = 0

        val nativeRate = outputSampleRate()
        val framesPerBuffer = outputFramesPerBuffer()
        val canRequestLowLatency = lowLatencyAllowed && lowLatencyFeature &&
            Build.VERSION.SDK_INT >= 26
        val chosenRate = AudioLatencyPolicy.candidateRates(sampleRate, nativeRate, canRequestLowLatency)
            .firstOrNull { minBufferSize(it) > 0 } ?: return false
        val rawMin = minBufferSize(chosenRate)
        if (rawMin <= 0) return false

        upsample2x = chosenRate == sampleRate * 2
        // Allocate generous capacity first; low-latency mode may then reduce
        // the effective buffer without hitting Android's small-buffer failure.
        val safeBytes = AudioLatencyPolicy.safeBufferBytes(rawMin, chosenRate)
        val wantsLowLatency = AudioLatencyPolicy.shouldRequestLowLatency(
            Build.VERSION.SDK_INT, lowLatencyAllowed, lowLatencyFeature, chosenRate, nativeRate,
        )
        var lowLatency = false
        val lowLatencyTrack = if (Build.VERSION.SDK_INT >= 26) {
            if (wantsLowLatency) {
                buildLowLatencyTrack(chosenRate, rawMin, safeBytes, framesPerBuffer).also {
                    lowLatency = it != null
                }
            } else null
        } else null
        val audioTrack = lowLatencyTrack ?: createDefaultTrack(chosenRate, safeBytes) ?: return false
        this.lowLatencyTrack = lowLatency
        if (lowLatency) sliceBytes = AudioLatencyPolicy.sliceBytes(framesPerBuffer, lowLatency = true)

        if (playAndInstall(audioTrack)) return true
        if (cancelled.get()) return false
        if (lowLatency) {
            // A low-latency track can fail at play time even after builder
            // verification. Retry once on the conservative path.
            val fallback = createDefaultTrack(chosenRate, safeBytes) ?: return false
            this.lowLatencyTrack = false
            sliceBytes = SLICE_BYTES
            return playAndInstall(fallback)
        }
        return false
    }

    private fun playAndInstall(audioTrack: AudioTrack): Boolean {
        try {
            audioTrack.play()
        } catch (_: RuntimeException) {
            audioTrack.release()
            return false
        }
        // cancel() may have run while the track was being constructed.
        if (cancelled.get()) {
            audioTrack.release()
            return false
        }
        track.set(audioTrack)
        if (cancelled.get()) {
            if (track.compareAndSet(audioTrack, null)) audioTrack.release()
            return false
        }
        return true
    }

    private fun minBufferSize(rate: Int): Int = try {
        AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
    } catch (_: RuntimeException) {
        AudioTrack.ERROR_BAD_VALUE
    }

    private fun format(rate: Int) = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(rate)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()

    private fun attributes() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun createDefaultTrack(rate: Int, safeBytes: Int): AudioTrack? {
        val created = try {
            AudioTrack(
                attributes(),
                format(rate),
                safeBytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
        } catch (_: RuntimeException) {
            return null
        }
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            return null
        }
        return created
    }

    /** Builder requests are advisory; verify the mode and fall back if Android ignores it. */
    @RequiresApi(26)
    private fun buildLowLatencyTrack(
        rate: Int,
        rawMin: Int,
        safeBytes: Int,
        framesPerBuffer: Int?,
    ): AudioTrack? {
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes())
                .setAudioFormat(format(rate))
                .setBufferSizeInBytes(safeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (_: RuntimeException) {
            return null
        }
        try {
            if (created.state != AudioTrack.STATE_INITIALIZED ||
                created.performanceMode != AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            ) {
                created.release()
                return null
            }
            val target = AudioLatencyPolicy.targetBufferFrames(
                rawMin, framesPerBuffer, created.bufferCapacityInFrames,
            )
            if (target <= 0 || created.setBufferSizeInFrames(target) <= 0) {
                created.release()
                return null
            }
            return created
        } catch (_: RuntimeException) {
            try {
                created.release()
            } catch (_: RuntimeException) {
                // The track may already have been released by the failed call.
            }
            return null
        }
    }

    private fun outputProperty(name: String): Int? = try {
        audioManager?.getProperty(name)?.toIntOrNull()?.takeIf { it > 0 }
    } catch (_: RuntimeException) {
        null
    }

    private fun outputSampleRate(): Int? {
        outputProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.let { return it }
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                return AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
                    .takeIf { it > 0 }
            } catch (_: RuntimeException) {
                // The default path does not need a native-rate query.
            }
        }
        return null
    }

    private fun outputFramesPerBuffer(): Int? =
        outputProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)

    override fun write(pcm: ByteArray): Boolean = write(PcmSlice(pcm))

    override fun write(pcm: PcmSlice): Boolean {
        if (cancelled.get() || finishing.get() || stopped()) return false
        val t = track.get() ?: return false
        // Real peaks of what is about to play (zero-alloc ring, see PcmLevels).
        levels?.offer(pcm.data, pcm.offset, pcm.length)
        return if (upsample2x) writeStretched(t, pcm) else writeData(t, pcm.data, pcm.offset, pcm.length)
    }

    private fun writeStretched(t: AudioTrack, pcm: PcmSlice): Boolean {
        val lease = stretchBuffers.acquire(pcm.length * 2)
        try {
            val dst = lease.value
            var i = 0
            while (i + 1 < pcm.length) {
                val source = pcm.offset + i
                val out = i * 2
                dst[out] = pcm.data[source]
                dst[out + 1] = pcm.data[source + 1]
                dst[out + 2] = pcm.data[source]
                dst[out + 3] = pcm.data[source + 1]
                i += 2
            }
            if (i < pcm.length) {
                // PCM16 is normally even; keep a malformed final byte from
                // writing past the pooled array.
                dst[i * 2] = pcm.data[pcm.offset + i]
                dst[i * 2 + 1] = 0
            }
            return writeData(t, dst, 0, lease.size)
        } finally {
            lease.close()
        }
    }

    private fun writeData(t: AudioTrack, data: ByteArray, offset: Int, length: Int): Boolean {
        try {
            var at = 0
            while (at < length) {
                if (cancelled.get() || stopped()) return false
                val n = t.write(data, offset + at, minOf(sliceBytes, length - at))
                if (n <= 0) return false
                at += n
                written += n / 2
            }
            if (Build.VERSION.SDK_INT >= 26) guardUnderruns(t)
            return true
        } catch (_: IllegalStateException) {
            // cancel() releases the track concurrently with a blocked write.
            return false
        }
    }

    /** Increase only the effective buffer after an underrun; never shrink it again. */
    @RequiresApi(26)
    private fun guardUnderruns(t: AudioTrack) {
        if (!lowLatencyTrack) return
        try {
            val count = t.underrunCount
            if (count <= observedUnderruns) return
            observedUnderruns = count
            val current = t.bufferSizeInFrames
            val capacity = t.bufferCapacityInFrames
            if (current > 0 && capacity > current) {
                val enlarged = minOf(capacity.toLong(), maxOf(current + 1L, current.toLong() * 2)).toInt()
                t.setBufferSizeInFrames(enlarged)
            }
        } catch (_: IllegalStateException) {
            // Cancellation won the race; the write result is already false.
        }
    }

    /** Stop and flush the buffered audio immediately. Safe to call from a
     *  different thread while [write] or [finish] is in progress. */
    fun cancel() {
        cancelled.set(true)
        val t = track.getAndSet(null) ?: return
        release(t, flush = true)
    }

    /** Let the buffered audio play out (unless stopped), then free the track. */
    fun finish() {
        if (!finishing.compareAndSet(false, true)) return
        val t = track.get() ?: return
        try {
            if (cancelled.get() || stopped()) {
                t.pause()
                t.flush()
                t.stop()
            } else {
                t.stop()
                var stalled = 0
                var last = 0
                while (!cancelled.get() && !stopped() && last < written && stalled < 10) {
                    Thread.sleep(100)
                    val head = t.playbackHeadPosition
                    stalled = if (head == last) stalled + 1 else 0
                    last = head
                }
            }
        } catch (_: IllegalStateException) {
            // cancel() won the race and released the track.
        } finally {
            // cancel() may already have removed and released this track.
            if (track.compareAndSet(t, null)) release(t, flush = false)
        }
    }

    private fun release(t: AudioTrack, flush: Boolean) {
        try {
            if (flush) {
                t.pause()
                t.flush()
                t.stop()
            }
        } catch (_: IllegalStateException) {
            // It may already be stopped after a failed write.
        } finally {
            t.release()
        }
    }

    private companion object {
        const val SLICE_BYTES = AudioLatencyPolicy.DEFAULT_SLICE_BYTES
    }
}
