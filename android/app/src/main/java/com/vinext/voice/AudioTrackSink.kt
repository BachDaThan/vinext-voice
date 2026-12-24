package com.vinext.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** Plays speech for the control panel's "try it" button. */
class AudioTrackSink(private val stopped: () -> Boolean) : SpeechSink {

    private var track: AudioTrack? = null
    private var written = 0
    private var upsample2x = false

    override fun start(sampleRate: Int): Boolean {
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
        track = audioTrack
        return true
    }

    override fun write(pcm: ByteArray): Boolean {
        val t = track ?: return false
        val data = if (upsample2x) stretch2x(pcm) else pcm
        var offset = 0
        while (offset < data.size) {
            if (stopped()) return false
            val n = t.write(data, offset, minOf(SLICE_BYTES, data.size - offset))
            if (n <= 0) return false
            offset += n
            written += n / 2
        }
        return true
    }

    /** Let the buffered audio play out (unless stopped), then free the track. */
    fun finish() {
        val t = track ?: return
        track = null
        try {
            if (stopped()) {
                t.pause()
                t.flush()
            } else {
                t.stop()
                var stalled = 0
                var last = 0
                while (!stopped() && last < written && stalled < 10) {
                    Thread.sleep(100)
                    val head = t.playbackHeadPosition
                    stalled = if (head == last) stalled + 1 else 0
                    last = head
                }
            }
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
