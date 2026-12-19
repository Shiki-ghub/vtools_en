package com.omarea.fpslite

import android.content.Context
import java.io.File

/**
 * App-private storage (SharedPreferences + internal TSV file).
 * Requires zero external storage permissions.
 */
class FpsSessionStore(context: Context) {

    private val prefs = context.getSharedPreferences("fpslite_prefs", Context.MODE_PRIVATE)
    private val historyFile = File(context.filesDir, "sessions.tsv")

    fun getSelectedSource(): FpsSource {
        val name = prefs.getString(KEY_SOURCE, FpsSource.AUTO.name) ?: FpsSource.AUTO.name
        return try {
            FpsSource.valueOf(name)
        } catch (_: Exception) {
            FpsSource.AUTO
        }
    }

    fun setSelectedSource(source: FpsSource) {
        prefs.edit().putString(KEY_SOURCE, source.name).apply()
    }

    fun getOverlayX(defaultX: Int): Int = prefs.getInt(KEY_X, defaultX)
    fun getOverlayY(defaultY: Int): Int = prefs.getInt(KEY_Y, defaultY)

    fun saveOverlayPosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_X, x).putInt(KEY_Y, y).apply()
    }

    fun appendSession(summary: FpsSessionSummary) {
        try {
            val line = listOf(
                summary.timestampMs,
                summary.durationSec,
                summary.sampleCount,
                summary.avgFps,
                summary.minFps,
                summary.maxFps,
                summary.low1PercentFps,
                summary.smoothPercent
            ).joinToString("\t")
            historyFile.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }

    fun loadSessions(limit: Int = 30): List<FpsSessionSummary> {
        if (!historyFile.exists()) return emptyList()
        return try {
            historyFile.readLines()
                .asReversed()
                .mapNotNull { parseLine(it) }
                .take(limit)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearSessions() {
        try {
            if (historyFile.exists()) historyFile.delete()
        } catch (_: Exception) {
        }
    }

    private fun parseLine(line: String): FpsSessionSummary? {
        val p = line.split('\t')
        if (p.size < 8) return null
        return try {
            FpsSessionSummary(
                timestampMs = p[0].toLong(),
                durationSec = p[1].toInt(),
                sampleCount = p[2].toInt(),
                avgFps = p[3].toFloat(),
                minFps = p[4].toFloat(),
                maxFps = p[5].toFloat(),
                low1PercentFps = p[6].toFloat(),
                smoothPercent = p[7].toFloat()
            )
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val KEY_SOURCE = "fps_source"
        private const val KEY_X = "overlay_x"
        private const val KEY_Y = "overlay_y"
    }
}
