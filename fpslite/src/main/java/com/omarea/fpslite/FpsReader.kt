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
 * Lightweight FPS reader using strictly read-only root commands with timeout protection.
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

    internal fun parseSf1013Counter(raw: String): Long? {
        // Format A (multiline hex dump): "0x00000000: 0001a2b3 '...'"
        val multi = SF_HEX_DUMP_REGEX.find(raw)
        if (multi != null) {
            return multi.groupValues[1].toLongOrNull(16)
        }
        // Format B (single-line Parcel): "Result: Parcel(0001a2b3    '....')"
        val single = SF_PARCEL_REGEX.find(raw)
        if (single != null) {
            return single.groupValues[1].toLongOrNull(16)
        }
        return null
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

    private fun formatResult(res: ReadOnlyRootShell.ExecResult): String {
        if (res.timedOut) return "TIMEOUT"
        if (res.error != null) return "ERR (${res.error})"
        if (res.exitCode != 0) {
            val detail = res.output?.take(80)?.ifEmpty { "no output" } ?: "no output"
            return "EXIT ${res.exitCode}: $detail"
        }
        return res.output?.ifEmpty { "(empty)" } ?: "N/A"
    }

    fun testAllSources(onProgress: ((String) -> Unit)? = null): String {
        val sb = StringBuilder()

        val idRes = shell.execDetailed(ReadOnlyRootShell.AllowedCommand.CHECK_ID, 2000L)
        sb.appendLine("Root (id): ${formatResult(idRes)}")
        onProgress?.invoke(sb.toString())

        val drmRes = shell.execDetailed(ReadOnlyRootShell.AllowedCommand.CAT_DRM_SDE, 1500L)
        sb.appendLine("[1] DRM SDE: ${formatResult(drmRes)}")
        onProgress?.invoke(sb.toString())

        val fb0Res = shell.execDetailed(ReadOnlyRootShell.AllowedCommand.CAT_FB0, 1500L)
        sb.appendLine("[2] FB0: ${formatResult(fb0Res)}")
        onProgress?.invoke(sb.toString())

        val sf1Res = shell.execDetailed(ReadOnlyRootShell.AllowedCommand.SF_CALL_1013, 1500L)
        val parsed = sf1Res.output?.let { parseSf1013Counter(it) }
        sb.appendLine("[3] SF 1013: ${formatResult(sf1Res)}${if (parsed != null) " -> $parsed" else ""}")
        onProgress?.invoke(sb.toString())

        val latRes = shell.execDetailed(ReadOnlyRootShell.AllowedCommand.SF_LATENCY, 1500L)
        val latInfo = if (!latRes.timedOut && latRes.error == null && latRes.exitCode == 0) {
            val lineCount = latRes.output?.lines()?.count { it.isNotBlank() } ?: 0
            "$lineCount lines"
        } else {
            formatResult(latRes)
        }
        sb.appendLine("[4] SF Latency: $latInfo")

        resolvedAutoSource = null
        val detected = detectSource()
        sb.appendLine()
        sb.appendLine("Auto-detected: ${detected?.label ?: "None"}")
        onProgress?.invoke(sb.toString())
        return sb.toString()
    }

    override fun close() {
        shell.close()
    }

    companion object {
        private val FLOAT_REGEX = Regex("\\d+(?:\\.\\d+)?")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SF_HEX_DUMP_REGEX = Regex("0x[0-9a-fA-F]+:\\s*([0-9a-fA-F]{1,8})")
        private val SF_PARCEL_REGEX = Regex("Parcel\\(\\s*([0-9a-fA-F]{1,8})")
    }
}
