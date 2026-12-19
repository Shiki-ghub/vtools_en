package com.omarea.fpslite

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Persistent root shell strictly restricted to an immutable READ-ONLY allowlist.
 * Arbitrary shell strings cannot be executed through this class.
 */
class ReadOnlyRootShell : Closeable {

    enum class AllowedCommand(val cmd: String) {
        CHECK_ID("id"),
        CAT_DRM_SDE("cat /sys/class/drm/sde-crtc-0/measured_fps 2>/dev/null"),
        CAT_FB0("cat /sys/class/graphics/fb0/measured_fps 2>/dev/null"),
        SF_CALL_1013("service call SurfaceFlinger 1013"),
        SF_LATENCY("dumpsys SurfaceFlinger --latency")
    }

    private val lock = Any()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    private fun ensureOpen(): Boolean {
        val current = process
        if (current != null && isAlive(current) && writer != null && reader != null) {
            return true
        }
        closeLocked()
        return try {
            val pb = ProcessBuilder("su")
            pb.redirectErrorStream(true)
            val p = pb.start()
            process = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream))
            reader = BufferedReader(InputStreamReader(p.inputStream))
            true
        } catch (_: Exception) {
            closeLocked()
            false
        }
    }

    private fun isAlive(p: Process): Boolean {
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    fun exec(command: AllowedCommand): String? {
        synchronized(lock) {
            if (!ensureOpen()) return null
            return try {
                val w = writer ?: return null
                val r = reader ?: return null
                w.write(command.cmd)
                w.newLine()
                w.write("echo $END_MARKER")
                w.newLine()
                w.flush()

                val sb = StringBuilder()
                while (true) {
                    val line = r.readLine() ?: break
                    if (line == END_MARKER) break
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(line)
                }
                sb.toString().trim()
            } catch (_: Exception) {
                closeLocked()
                null
            }
        }
    }

    fun hasRoot(): Boolean {
        val out = exec(AllowedCommand.CHECK_ID) ?: return false
        return out.contains("uid=0")
    }

    override fun close() {
        synchronized(lock) {
            closeLocked()
        }
    }

    private fun closeLocked() {
        try {
            writer?.write("exit\n")
            writer?.flush()
        } catch (_: Exception) {
        }
        try { writer?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { process?.destroy() } catch (_: Exception) {}
        writer = null
        reader = null
        process = null
    }

    companion object {
        private const val END_MARKER = "__FPSLITE_RO_EOF__"
    }
}
