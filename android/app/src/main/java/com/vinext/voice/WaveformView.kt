package com.vinext.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Mini-player waveform: vertical bars from real PCM peaks
 * ([AmplitudeBuckets.snapshotInto]). Drawing allocates nothing per frame —
 * the levels array is reused and [setLevels] only copies into it.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val levels = FloatArray(AmplitudeBuckets.DEFAULT_BUCKETS)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF006A60.toInt()
        style = Paint.Style.FILL
    }
    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9FF5E7.toInt()
        style = Paint.Style.FILL
    }

    /** Newest peak (0..1) for the bright edge bar; emphasises live audio. */
    @Volatile
    var livePeak: Float = 0f

    fun setLevels(source: AmplitudeBuckets) {
        source.snapshotInto(levels)
        livePeak = source.currentPeak()
        invalidate()
    }

    fun clear() {
        levels.fill(0f)
        livePeak = 0f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val barCount = levels.size
        val slot = w / barCount
        val barW = max(1f, slot * 0.62f)
        val mid = h / 2f
        for (i in 0 until barCount) {
            val level = levels[i].coerceIn(0f, 1f)
            val barH = max(2f, level * h * 0.92f)
            val paint = when {
                i == barCount - 1 && livePeak > 0.02f -> playedPaint
                level > 0.02f -> barPaint
                else -> playedPaint
            }
            val left = i * slot + (slot - barW) / 2f
            canvas.drawRoundRect(left, mid - barH / 2f, left + barW, mid + barH / 2f, barW / 2f, barW / 2f, paint)
        }
    }
}
