package com.omarea.fpslite

import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Strictly read-only root command runner with per-command timeout and non-blocking close().
 * Uses `su -c <allowlisted_cmd>` with closed stdin so it never hangs on KernelSU/BakaSU
 * interactive shells or blocking sysfs nodes, and never deadlocks the UI thread on stop.
 */
class ReadOnlyRootShell : Closeable {

    enum class AllowedCommand(val cmd: String) {
        CHECK_ID("id"),
        CAT_DRM_SDE("cat /sys/class/drm/sde-crtc-0/measured_fps 2>/dev/null"),
        CAT_FB0("cat /sys/class/graphics/fb0/measured_fps 2>/dev/null"),
        SF_CALL_1013("service call SurfaceFlinger 1013"),
        SF_LATENCY("dumpsys SurfaceFlinger --latency")
    }

    data class ExecResult(
        val output: String?,
        val exitCode: Int,
        val timedOut: Boolean = false,
        val error: String? = null
    )

    private val closed = AtomicBoolean(false)
    private val activeProcess = AtomicReference<Process?>(null)
    @Volatile private var resolvedSuPath: String? = null

    fun exec(command: AllowedCommand, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? {
        val res = execDetailed(command, timeoutMs)
        return if (!res.timedOut && res.error == null && res.exitCode == 0) {
            res.output
        } else {
            null
        }
    }

    fun execDetailed(command: AllowedCommand, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ExecResult {
        if (closed.get()) {
            return ExecResult(null, -1, error = "closed")
        }

        val candidates = resolvedSuPath?.let { listOf(it) } ?: SU_CANDIDATES
        var lastError: String? = null

        for (suBin in candidates) {
            if (closed.get()) return ExecResult(null, -1, error = "closed")
            var process: Process? = null
            try {
                val pb = ProcessBuilder(suBin, "-c", command.cmd)
                pb.redirectErrorStream(true)
                process = pb.start()
                activeProcess.set(process)

                // Close stdin immediately so su/command never waits for interactive input
                try {
                    process.outputStream.close()
                } catch (_: Exception) {
                }

                // Read stdout/stderr in a tiny daemon thread so pipe buffer never fills up
                val outBuf = StringBuilder()
                val readerThread = Thread({
                    try {
                        BufferedReader(InputStreamReader(process.inputStream)).use { br ->
                            val buf = CharArray(1024)
                            var n: Int
                            while (br.read(buf).also { n = it } != -1) {
                                if (outBuf.length < MAX_OUTPUT_CHARS) {
                                    outBuf.append(buf, 0, n)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }, "fpslite-read").apply {
                    isDaemon = true
                    start()
                }

                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    readerThread.join(150)
                    return ExecResult(null, -1, timedOut = true, error = "TIMEOUT (${timeoutMs}ms)")
                }

                readerThread.join(250)
                val code = process.exitValue()
                resolvedSuPath = suBin
                return ExecResult(outBuf.toString().trim(), code)
            } catch (e: Exception) {
                lastError = "${suBin}: ${e.message ?: e.javaClass.simpleName}"
                process?.destroyForcibly()
            } finally {
                if (process != null) {
                    activeProcess.compareAndSet(process, null)
                }
            }
        }

        return ExecResult(null, -1, error = lastError ?: "su not found")
    }

    fun hasRoot(): Boolean {
        val out = exec(AllowedCommand.CHECK_ID) ?: return false
        return out.contains("uid=0")
    }

    override fun close() {
        closed.set(true)
        try {
            activeProcess.getAndSet(null)?.destroyForcibly()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 1200L
        private const val MAX_OUTPUT_CHARS = 16_384
        private val SU_CANDIDATES = listOf("su", "/system/bin/su", "/sbin/su", "/vendor/bin/su")
    }
}
