package com.vinext.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Plays speech for the control panel's "try it" button. */
class AudioTrackSink(private val stopped: () -> Boolean) : SpeechSink {

    private val track = AtomicReference<AudioTrack?>()
    private val cancelled = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)

    @Volatile
    private var written = 0

    @Volatile
    private var upsample2x = false

    override fun start(sampleRate: Int): Boolean {
        if (cancelled.get() || finishing.get()) return false
        written = 0
        upsample2x = false

        val candidateRates = listOf(sampleRate, 48_000, 44_100).distinct()
        val chosenRate = candidateRates.firstOrNull { rate ->
            AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ) > 0
        } ?: return false

        upsample2x = (chosenRate == sampleRate * 2)

        val rawMin = AudioTrack.getMinBufferSize(
            chosenRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val safeBytes = (maxOf(rawMin, chosenRate) + 1) and 1.inv()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(chosenRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val audioTrack = AudioTrack(
            attributes,
            format,
            safeBytes,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            audioTrack.release()
            return false
        }

        audioTrack.play()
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

    override fun write(pcm: ByteArray): Boolean {
        if (cancelled.get() || finishing.get() || stopped()) return false
        val t = track.get() ?: return false
        val data = if (upsample2x) stretch2x(pcm) else pcm
        try {
            var offset = 0
            while (offset < data.size) {
                if (cancelled.get() || stopped()) return false
                val n = t.write(data, offset, minOf(SLICE_BYTES, data.size - offset))
                if (n <= 0) return false
                offset += n
                written += n / 2
            }
        } catch (_: IllegalStateException) {
            // cancel() releases the track concurrently with a blocked write.
            return false
        }
        return true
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

    private fun stretch2x(src: ByteArray): ByteArray {
        val dst = ByteArray(src.size * 2)
        var i = 0
        while (i + 1 < src.size) {
            val b0 = src[i]
            val b1 = src[i + 1]
            val out = i * 2
            dst[out] = b0
            dst[out + 1] = b1
            dst[out + 2] = b0
            dst[out + 3] = b1
            i += 2
        }
        return dst
    }

    private companion object {
        const val SLICE_BYTES = 4_800
    }
}
