package com.lifelogger.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaDataSource
import android.view.View
import java.nio.ShortBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.log10
import kotlin.math.min

internal data class AudioWaveform(val peaks: IntArray, val seconds: Int) {
    companion object {
        fun read(source: MediaDataSource, checkActive: () -> Unit): AudioWaveform {
            val buckets = PeakBuckets()
            var duration = 0.0
            Mp3Import(source).use { audio ->
                audio.decode(checkActive) { pcm, rate, channels ->
                    val samplesPerSecond = rate * channels
                    duration += pcm.remaining().toDouble() / samplesPerSecond
                    buckets.add(pcm, samplesPerSecond)
                }
            }
            return AudioWaveform(buckets.finish(), duration.toInt())
        }
    }
}

/** Combines adjacent time windows as needed to keep the memory use independent of audio length. */
private class PeakBuckets {
    private val peaks = IntArray(40)
    private var count = 0
    private var windowSize = 0
    private var samples = 0
    private var peak = 0

    fun add(pcm: ShortBuffer, samplesPerSecond: Int) {
        if (windowSize == 0) windowSize = max(1, samplesPerSecond / 50)
        while (pcm.hasRemaining()) {
            peak = max(peak, abs(pcm.get().toInt()))
            if (++samples == windowSize) {
                appendPeak()
                samples = 0
                peak = 0
            }
        }
    }

    fun finish(): IntArray {
        if (samples > 0) appendPeak()
        return peaks.copyOf(count)
    }

    private fun appendPeak() {
        peaks[count++] = peak
        if (count < peaks.size) return
        count /= 2
        for (index in 0 until count) peaks[index] = max(peaks[index * 2], peaks[index * 2 + 1])
        windowSize *= 2
    }
}

internal class WaveformView(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        strokeCap = Paint.Cap.ROUND
    }
    private var peaks = intArrayOf()

    fun show(waveform: AudioWaveform) {
        peaks = waveform.peaks
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (peaks.isEmpty()) return
        val step = width.toFloat() / peaks.size
        val center = height / 2f
        paint.strokeWidth = min(resources.displayMetrics.density * 3, step * .55f)
        peaks.forEachIndexed { index, peak ->
            val x = (index + .5f) * step
            val decibels = 20 * log10(max(1, peak) / 32768f)
            val level = ((decibels + 48) / 48).coerceIn(0f, 1f)
            val radius = max(.5f, (center - paint.strokeWidth) * level)
            canvas.drawLine(x, center - radius, x, center + radius, paint)
        }
    }
}
