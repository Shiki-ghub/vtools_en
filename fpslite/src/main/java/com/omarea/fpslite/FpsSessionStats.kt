package com.omarea.fpslite

import java.util.Arrays
import kotlin.math.max

data class FpsSessionSummary(
    val timestampMs: Long,
    val durationSec: Int,
    val sampleCount: Int,
    val avgFps: Float,
    val minFps: Float,
    val maxFps: Float,
    val low1PercentFps: Float,
    val smoothPercent: Float
) {
    fun toCompactLine(): String {
        return String.format(
            "Avg %.1f | 1%%Low %.1f | Min %.0f | Max %.0f | Smooth %.0f%% (%ds)",
            avgFps, low1PercentFps, minFps, maxFps, smoothPercent, durationSec
        )
    }
}

/**
 * Primitive FloatArray collector to avoid per-sample boxing/GC during gameplay.
 */
class FpsSessionRecorder {
    private var samples = FloatArray(256)
    private var size = 0
    private var startTimeMs = 0L
    var isRecording: Boolean = false
        private set

    fun start() {
        size = 0
        startTimeMs = System.currentTimeMillis()
        isRecording = true
    }

    fun addSample(fps: Float) {
        if (!isRecording) return
        if (size == samples.size) {
            samples = Arrays.copyOf(samples, samples.size * 2)
        }
        samples[size++] = fps
    }

    fun stop(): FpsSessionSummary? {
        if (!isRecording) return null
        isRecording = false
        if (size == 0) return null

        val durationSec = max(1, ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt())
        val copy = Arrays.copyOf(samples, size)
        Arrays.sort(copy)

        var sum = 0.0
        var smoothCount = 0
        for (i in 0 until size) {
            val v = copy[i]
            sum += v
            if (v >= 45.0f) smoothCount++
        }

        val avg = (sum / size).toFloat()
        val minVal = copy[0]
        val maxVal = copy[size - 1]

        val lowCount = max(1, size / 100)
        var lowSum = 0.0
        for (i in 0 until lowCount) {
            lowSum += copy[i]
        }
        val low1Pct = (lowSum / lowCount).toFloat()
        val smoothPct = smoothCount * 100.0f / size

        return FpsSessionSummary(
            timestampMs = startTimeMs,
            durationSec = durationSec,
            sampleCount = size,
            avgFps = avg,
            minFps = minVal,
            maxFps = maxVal,
            low1PercentFps = low1Pct,
            smoothPercent = smoothPct
        )
    }
}
