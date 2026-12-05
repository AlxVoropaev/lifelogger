package com.lifelogger.watch

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.lifelogger.update.ReleaseUpdater
import java.util.Locale
import java.util.concurrent.Executors

class WatchActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var timer: TextView
    private lateinit var status: TextView
    private lateinit var button: Button
    private var resumed = false
    private val updater by lazy {
        ReleaseUpdater(this, watch = true) { resumed && RecordingService.state.phase == RecordingService.Phase.IDLE }
    }
    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(12), dp(26), dp(12))
            setBackgroundColor(Color.rgb(8, 12, 16))
        }
        timer = TextView(this).apply {
            textSize = 30f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        button = Button(this).apply {
            isAllCaps = false
            textSize = 19f
            setTextColor(Color.rgb(8, 12, 16))
            background = GradientDrawable().apply {
                cornerRadius = dp(32).toFloat()
                setColor(Color.rgb(140, 224, 188))
            }
            setOnClickListener { toggleRecording() }
        }
        status = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(8), 0, 0)
            minLines = 2
            maxLines = 3
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        container.addView(timer, LinearLayout.LayoutParams(-1, dp(48)))
        container.addView(button, LinearLayout.LayoutParams(-1, dp(58)))
        container.addView(status, LinearLayout.LayoutParams(-1, -2))
        render()
        setContentView(container)
        if (RecordingService.state.phase == RecordingService.Phase.IDLE) {
            val worker = Executors.newSingleThreadExecutor()
            worker.execute {
                runCatching { WatchRecording.recover(this) }
                WatchSync.schedule(this)
                worker.shutdown()
            }
        } else {
            WatchSync.schedule(this)
        }
    }

    private fun toggleRecording() {
        if (RecordingService.state.phase == RecordingService.Phase.RECORDING) {
            startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
            return
        }
        if (RecordingService.state.phase != RecordingService.Phase.IDLE) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_REQUEST)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
            return
        }
        beginRecording()
    }

    private fun beginRecording() {
        try {
            startForegroundService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_START))
        } catch (error: Exception) {
            status.text = "Не удалось открыть микрофон. Попробуйте ещё раз."
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MICROPHONE_REQUEST && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            toggleRecording()
        } else if (requestCode == NOTIFICATION_REQUEST) {
            beginRecording()
        }
    }

    private fun render() {
        val recording = RecordingService.state
        val seconds = if (recording.startedAt == 0L) 0 else (SystemClock.elapsedRealtime() - recording.startedAt) / 1000
        timer.text = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
        button.text = if (recording.phase == RecordingService.Phase.RECORDING) "Стоп" else "Записать"
        button.isEnabled = recording.phase == RecordingService.Phase.IDLE || recording.phase == RecordingService.Phase.RECORDING
        if (status.text.toString() != recording.message) status.text = recording.message
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        main.post(refresh)
        if (!BuildConfig.DEBUG && !updater.resumePendingInstall()) updater.checkForUpdates()
    }

    override fun onPause() {
        resumed = false
        main.removeCallbacks(refresh)
        super.onPause()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val MICROPHONE_REQUEST = 100
        private const val NOTIFICATION_REQUEST = 101
    }
}
