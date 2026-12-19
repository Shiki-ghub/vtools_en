package com.omarea.fpslite

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

class FpsOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var store: FpsSessionStore
    private var overlayView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recorder = FpsSessionRecorder()
    private val reader = FpsReader()

    @Volatile private var running = false
    @Volatile private var screenOn = true
    private var pollThread: Thread? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> screenOn = false
                Intent.ACTION_SCREEN_ON -> {
                    reader.resetDelta()
                    screenOn = true
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = FpsSessionStore(this)
        reader.setSource(store.getSelectedSource())

        startForegroundMinimal()

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission required", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenReceiver, filter)

        createOverlayView()
        startPollingThread()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD_SOURCE) {
            reader.setSource(store.getSelectedSource())
        }
        return START_NOT_STICKY
    }

    private fun startForegroundMinimal() {
        val channelId = "fpslite_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(channelId, "FPS Overlay", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("FPS Lite")
            .setContentText("Overlay active (tap FPS to record)")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlayView() {
        val density = resources.displayMetrics.density
        val padH = (8 * density).roundToInt()
        val padV = (3 * density).roundToInt()

        val bg = GradientDrawable().apply {
            setColor(0x99000000.toInt())
            cornerRadius = 8 * density
        }

        val tv = TextView(this).apply {
            text = "--"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            setPadding(padH, padV, padH, padV)
            background = bg
            includeFontPadding = false
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = store.getOverlayX((16 * density).roundToInt())
            y = store.getOverlayY((48 * density).roundToInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val touchSlop = (10 * density)
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false

        tv.setOnTouchListener { _: View, event: MotionEvent ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        params.x = startX + dx.roundToInt()
                        params.y = startY + dy.roundToInt()
                        try {
                            windowManager.updateViewLayout(tv, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        store.saveOverlayPosition(params.x, params.y)
                    } else {
                        toggleRecording()
                    }
                    true
                }
                else -> false
            }
        }

        overlayView = tv
        layoutParams = params
        windowManager.addView(tv, params)
    }

    private fun toggleRecording() {
        if (!recorder.isRecording) {
            recorder.start()
            Toast.makeText(this, "FPS recording started", Toast.LENGTH_SHORT).show()
        } else {
            val summary = recorder.stop()
            if (summary != null) {
                store.appendSession(summary)
                Toast.makeText(this, summary.toCompactLine(), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Recording stopped (no samples)", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startPollingThread() {
        running = true
        pollThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            while (running) {
                if (!screenOn) {
                    try {
                        Thread.sleep(1000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val fps = reader.readFps()
                if (!running) break

                if (fps != null && recorder.isRecording) {
                    recorder.addSample(fps)
                }

                val recordingNow = recorder.isRecording
                mainHandler.post {
                    if (running) {
                        updateOverlayText(fps, recordingNow)
                    }
                }

                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "fpslite-poll").apply {
            isDaemon = true
            start()
        }
    }

    private fun updateOverlayText(fps: Float?, recording: Boolean) {
        val tv = overlayView ?: return
        val prefix = if (recording) "● " else ""
        if (fps == null) {
            tv.text = "${prefix}--"
            tv.setTextColor(Color.LTGRAY)
            return
        }
        tv.text = String.format("%s%.0f", prefix, fps)
        val color = when {
            fps >= 55f -> 0xFF4CAF50.toInt() // Green
            fps >= 30f -> 0xFFFFC107.toInt() // Yellow
            else -> 0xFFF44336.toInt()       // Red
        }
        tv.setTextColor(color)
    }

    override fun onDestroy() {
        running = false
        isRunning = false

        // Remove UI first so stopping feels instant and never ANRs
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null

        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }

        if (recorder.isRecording) {
            recorder.stop()?.let { store.appendSession(it) }
        }

        // Non-blocking teardown of active su process + poll thread
        reader.close()
        pollThread?.interrupt()
        pollThread = null

        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 1013
        const val ACTION_RELOAD_SOURCE = "com.omarea.fpslite.RELOAD_SOURCE"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
