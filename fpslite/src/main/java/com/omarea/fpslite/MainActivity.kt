package com.omarea.fpslite

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var store: FpsSessionStore
    private lateinit var statusView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var sourceBtn: Button
    private lateinit var testBtn: Button
    private lateinit var diagView: TextView
    private lateinit var sessionsView: TextView
    @Volatile private var testing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = FpsSessionStore(this)

        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val gap = (10 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF121212.toInt())
        }

        val title = TextView(this).apply {
            text = "FPS Lite (Read-Only Root)"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFB0BEC5.toInt())
            setPadding(0, gap / 2, 0, gap)
        }
        root.addView(statusView)

        toggleBtn = Button(this).apply {
            setOnClickListener { onToggleOverlay() }
        }
        root.addView(toggleBtn)

        sourceBtn = Button(this).apply {
            setOnClickListener { onCycleSource() }
        }
        root.addView(sourceBtn)

        testBtn = Button(this).apply {
            text = "Test FPS Source"
            setOnClickListener { onTestSources() }
        }
        root.addView(testBtn)

        diagView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFCFD8DC.toInt())
            setPadding(0, gap, 0, gap)
            text = "Tap 'Test FPS Source' to verify read-only FPS sensors."
        }
        root.addView(diagView)

        val sessionHeader = TextView(this).apply {
            text = "Recorded Sessions (Tap FPS pill to Start/Stop)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, gap, 0, gap / 2)
        }
        root.addView(sessionHeader)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val copyBtn = Button(this).apply {
            text = "Copy Latest"
            setOnClickListener { onCopyLatest() }
        }
        val clearBtn = Button(this).apply {
            text = "Clear"
            setOnClickListener {
                store.clearSessions()
                refreshUi()
            }
        }
        btnRow.addView(copyBtn)
        btnRow.addView(clearBtn)
        root.addView(btnRow)

        sessionsView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFE0E0E0.toInt())
            setPadding(0, gap / 2, 0, gap)
        }
        root.addView(sessionsView)

        val footer = TextView(this).apply {
            text = "Strict read-only root allowlist • Zero system writes • GPL-3.0"
            textSize = 11f
            setTextColor(0xFF78909C.toInt())
        }
        root.addView(footer)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF121212.toInt())
            addView(
                root,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        val running = FpsOverlayService.isRunning
        statusView.text = "Overlay permission: ${if (canOverlay) "GRANTED" else "MISSING"} | Service: ${if (running) "RUNNING" else "STOPPED"}"
        toggleBtn.text = if (running) "Stop FPS Overlay" else "Start FPS Overlay"
        sourceBtn.text = "FPS Source: ${store.getSelectedSource().label}"

        val sessions = store.loadSessions()
        if (sessions.isEmpty()) {
            sessionsView.text = "No sessions recorded yet."
        } else {
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
            sessionsView.text = sessions.joinToString("\n") { s ->
                "${fmt.format(Date(s.timestampMs))}  ${s.toCompactLine()}"
            }
        }
    }

    private fun onToggleOverlay() {
        if (FpsOverlayService.isRunning) {
            stopService(Intent(this, FpsOverlayService::class.java))
            toggleBtn.postDelayed({ refreshUi() }, 150)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        val svc = Intent(this, FpsOverlayService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc)
        } else {
            startService(svc)
        }
        toggleBtn.postDelayed({ refreshUi() }, 250)
    }

    private fun onCycleSource() {
        val values = FpsSource.values()
        val next = values[(store.getSelectedSource().ordinal + 1) % values.size]
        store.setSelectedSource(next)
        if (FpsOverlayService.isRunning) {
            val svc = Intent(this, FpsOverlayService::class.java).apply {
                action = FpsOverlayService.ACTION_RELOAD_SOURCE
            }
            startService(svc)
        }
        refreshUi()
    }

    private fun onTestSources() {
        if (testing) return
        testing = true
        testBtn.isEnabled = false
        diagView.text = "Testing read-only root FPS sources..."
        Thread {
            val reader = FpsReader()
            try {
                reader.testAllSources { partial ->
                    runOnUiThread {
                        diagView.text = partial
                    }
                }
            } finally {
                reader.close()
                testing = false
                runOnUiThread {
                    testBtn.isEnabled = true
                }
            }
        }.start()
    }

    private fun onCopyLatest() {
        val latest = store.loadSessions(1).firstOrNull()
        if (latest == null) {
            Toast.makeText(this, "No session to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("FPS Session", latest.toCompactLine()))
        Toast.makeText(this, "Copied latest session", Toast.LENGTH_SHORT).show()
    }
}
