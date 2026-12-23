package com.vinext.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** Plays speech for the control panel's "try it" button. */
class AudioTrackSink(private val stopped: () -> Boolean) : SpeechSink {

    private var track: AudioTrack? = null
    private var written = 0

    override fun start(sampleRate: Int): Boolean {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        track = AudioTrack(
            attributes, format, maxOf(minBytes, sampleRate), // at least 0.5 s
            AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
        ).also { it.play() }
        return true
    }

    override fun write(pcm: ByteArray): Boolean {
        val t = track ?: return false
        var offset = 0
        while (offset < pcm.size) {
            if (stopped()) return false
            val n = t.write(pcm, offset, minOf(SLICE_BYTES, pcm.size - offset))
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

    private companion object {
        const val SLICE_BYTES = 4_800
    }
}
