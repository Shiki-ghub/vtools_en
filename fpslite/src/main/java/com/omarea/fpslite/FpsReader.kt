package com.omarea.fpslite

import android.os.SystemClock
import java.io.Closeable

enum class FpsSource(val label: String) {
    AUTO("Auto"),
    DRM_SDE("DRM SDE (Qualcomm)"),
    FB0("FB0 (Legacy)"),
    SF_1013("SurfaceFlinger 1013"),
    SF_LATENCY("SurfaceFlinger Latency")
}

/**
 * Lightweight FPS reader using strictly read-only root commands.
 * Reuses a single persistent su shell to avoid per-second fork overhead.
 */
class FpsReader(private val shell: ReadOnlyRootShell = ReadOnlyRootShell()) : Closeable {

    private var preferredSource: FpsSource = FpsSource.AUTO
    private var resolvedAutoSource: FpsSource? = null

    private var lastSfFrames: Long = -1L
    private var lastSfTimeMs: Long = -1L

    fun setSource(source: FpsSource) {
        preferredSource = source
        resolvedAutoSource = null
        resetDelta()
    }

    fun getActiveSource(): FpsSource {
        return if (preferredSource == FpsSource.AUTO) {
            resolvedAutoSource ?: FpsSource.AUTO
        } else {
            preferredSource
        }
    }

    fun resetDelta() {
        lastSfFrames = -1L
        lastSfTimeMs = -1L
    }

    fun readFps(): Float? {
        val target = if (preferredSource == FpsSource.AUTO) {
            resolvedAutoSource ?: detectSource()
        } else {
            preferredSource
        } ?: return null

        return when (target) {
            FpsSource.DRM_SDE -> readSysfsFps(ReadOnlyRootShell.AllowedCommand.CAT_DRM_SDE)
            FpsSource.FB0 -> readSysfsFps(ReadOnlyRootShell.AllowedCommand.CAT_FB0)
            FpsSource.SF_1013 -> readSf1013Fps()
            FpsSource.SF_LATENCY -> readSfLatencyFps()
            FpsSource.AUTO -> null
        }
    }

    private fun detectSource(): FpsSource? {
        if (readSysfsFps(ReadOnlyRootShell.AllowedCommand.CAT_DRM_SDE) != null) {
            resolvedAutoSource = FpsSource.DRM_SDE
            return FpsSource.DRM_SDE
        }
        if (readSysfsFps(ReadOnlyRootShell.AllowedCommand.CAT_FB0) != null) {
            resolvedAutoSource = FpsSource.FB0
            return FpsSource.FB0
        }
        val sfRaw = shell.exec(ReadOnlyRootShell.AllowedCommand.SF_CALL_1013)
        if (sfRaw != null && parseSf1013Counter(sfRaw) != null) {
            resolvedAutoSource = FpsSource.SF_1013
            return FpsSource.SF_1013
        }
        if (readSfLatencyFps() != null) {
            resolvedAutoSource = FpsSource.SF_LATENCY
            return FpsSource.SF_LATENCY
        }
        return null
    }

    private fun readSysfsFps(cmd: ReadOnlyRootShell.AllowedCommand): Float? {
        val raw = shell.exec(cmd) ?: return null
        if (raw.isEmpty()) return null
        // Typical Qualcomm format: "fps: 60.0 duration:1000000 frame_count:60" or plain "60.0"
        val match = FLOAT_REGEX.find(raw) ?: return null
        val value = match.value.toFloatOrNull() ?: return null
        return if (value in 0f..240f) value else null
    }

    private fun parseSf1013Counter(raw: String): Long? {
        val open = raw.indexOf('(')
        if (open < 0 || open + 9 > raw.length) return null
        val hex = raw.substring(open + 1, open + 9).trim()
        return hex.toLongOrNull(16)
    }

    private fun readSf1013Fps(): Float? {
        val raw = shell.exec(ReadOnlyRootShell.AllowedCommand.SF_CALL_1013) ?: return null
        val frames = parseSf1013Counter(raw) ?: return null
        val now = SystemClock.elapsedRealtime()
        var fps: Float? = null
        if (lastSfTimeMs > 0L && lastSfFrames >= 0L) {
            val dt = now - lastSfTimeMs
            if (dt > 50L) {
                val df = if (frames >= lastSfFrames) {
                    frames - lastSfFrames
                } else {
                    (0x100000000L - lastSfFrames) + frames
                }
                val computed = df * 1000.0f / dt.toFloat()
                if (computed in 0f..240f) {
                    fps = computed
                }
            }
        }
        lastSfFrames = frames
        lastSfTimeMs = now
        return fps
    }

    private fun readSfLatencyFps(): Float? {
        val raw = shell.exec(ReadOnlyRootShell.AllowedCommand.SF_LATENCY) ?: return null
        if (raw.isEmpty()) return null
        val lines = raw.lineSequence().drop(1) // first line is refresh period
        val timestamps = ArrayList<Long>(128)
        for (line in lines) {
            val parts = line.trim().split(WHITESPACE_REGEX)
            if (parts.size < 3) continue
            val presentNs = parts[1].toLongOrNull() ?: continue
            if (presentNs <= 0L || presentNs == Long.MAX_VALUE) continue
            timestamps.add(presentNs)
        }
        if (timestamps.size < 2) return null
        val latest = timestamps.last()
        val windowStart = latest - 1_000_000_000L
        var count = 0
        var firstInWindow = latest
        for (t in timestamps) {
            if (t >= windowStart) {
                if (count == 0) firstInWindow = t
                count++
            }
        }
        if (count < 2) return 0f
        val spanSec = (latest - firstInWindow) / 1_000_000_000.0f
        if (spanSec <= 0.05f) return null
        val fps = (count - 1) / spanSec
        return if (fps in 0f..240f) fps else null
    }

    fun testAllSources(): String {
        val sb = StringBuilder()
        val idOut = shell.exec(ReadOnlyRootShell.AllowedCommand.CHECK_ID)
        sb.appendLine("Root (id): ${idOut ?: "FAILED"}")
        sb.appendLine()

        val drm = shell.exec(ReadOnlyRootShell.AllowedCommand.CAT_DRM_SDE)
        sb.appendLine("[1] DRM SDE: ${drm?.ifEmpty { "(empty)" } ?: "N/A"}")

        val fb0 = shell.exec(ReadOnlyRootShell.AllowedCommand.CAT_FB0)
        sb.appendLine("[2] FB0: ${fb0?.ifEmpty { "(empty)" } ?: "N/A"}")

        val sf1 = shell.exec(ReadOnlyRootShell.AllowedCommand.SF_CALL_1013)
        sb.appendLine("[3] SF 1013: ${sf1?.ifEmpty { "(empty)" } ?: "N/A"}")

        val lat = shell.exec(ReadOnlyRootShell.AllowedCommand.SF_LATENCY)
        val latLines = lat?.lines()?.size ?: 0
        sb.appendLine("[4] SF Latency: $latLines lines")

        resolvedAutoSource = null
        val detected = detectSource()
        sb.appendLine()
        sb.appendLine("Auto-detected: ${detected?.label ?: "None"}")
        return sb.toString()
    }

    override fun close() {
        shell.close()
    }

    companion object {
        private val FLOAT_REGEX = Regex("\\d+(?:\\.\\d+)?")
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
