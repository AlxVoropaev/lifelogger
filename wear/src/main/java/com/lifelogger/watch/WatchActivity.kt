package com.lifelogger.watch

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lifelogger.update.ReleaseUpdater
import java.util.Locale
import java.util.concurrent.Executors

class WatchActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var brandIcon: ImageView
    private lateinit var timer: TextView
    private lateinit var status: TextView
    private lateinit var button: ImageButton
    private var renderedPhase: RecordingService.Phase? = null
    private var launchError: String? = null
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
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.rgb(16, 26, 21))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26), 0, dp(26), 0)
        }
        brandIcon = ImageView(this).apply {
            setImageResource(R.mipmap.lifelogger_icon)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        timer = TextView(this).apply {
            textSize = 30f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
            includeFontPadding = false
        }
        button = ImageButton(this).apply {
            setOnClickListener { toggleRecording() }
        }
        status = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(8), 0, 0)
            maxLines = 3
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        container.addView(brandIcon, LinearLayout.LayoutParams(dp(32), dp(32)).apply {
            bottomMargin = dp(2)
        })
        container.addView(timer, LinearLayout.LayoutParams(-1, -2))
        container.addView(status, LinearLayout.LayoutParams(-1, -2))
        container.addView(button, LinearLayout.LayoutParams(dp(64), dp(64)).apply {
            topMargin = dp(6)
        })
        val version = TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME}"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            contentDescription = "Версия ${BuildConfig.VERSION_NAME}. Проверить обновления"
            isFocusable = true
            setOnClickListener {
                if (RecordingService.state.phase == RecordingService.Phase.IDLE) {
                    updater.checkForUpdates(manual = true)
                } else {
                    Toast.makeText(this@WatchActivity, "Дождитесь окончания записи", Toast.LENGTH_SHORT).show()
                }
            }
        }
        screen.addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.addView(version, LinearLayout.LayoutParams(dp(88), dp(48)))
        render()
        setContentView(screen)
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
        launchError = null
        try {
            startForegroundService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_START))
        } catch (error: Exception) {
            launchError = "Не удалось открыть микрофон. Попробуйте ещё раз."
            render()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MICROPHONE_REQUEST) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) toggleRecording()
            else {
                launchError = "Разрешите доступ к микрофону"
                render()
            }
        } else if (requestCode == NOTIFICATION_REQUEST) {
            beginRecording()
        }
    }

    private fun render() {
        val recording = RecordingService.state
        val phase = recording.phase
        val live = phase == RecordingService.Phase.RECORDING
        val seconds = when {
            live -> (SystemClock.elapsedRealtime() - recording.startedAt) / 1000
            else -> recording.durationSeconds
        }
        val showBrand = phase == RecordingService.Phase.IDLE && seconds == 0L && recording.queuedName == null
        brandIcon.visibility = if (showBrand) View.VISIBLE else View.GONE
        val title = if (showBrand) {
            "Life log"
        } else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
        if (timer.text.toString() != title) timer.text = title
        timer.importantForAccessibility = if (live) View.IMPORTANT_FOR_ACCESSIBILITY_NO
            else View.IMPORTANT_FOR_ACCESSIBILITY_YES

        val confirmed = recording.queuedName?.let(WatchSync::wasDelivered) == true
        val message = when {
            launchError != null -> requireNotNull(launchError)
            live -> "Идёт запись"
            confirmed -> "Передано на телефон"
            recording.queuedName != null && recording.message == "Сохранено на часах" -> "На часах · ждёт телефон"
            else -> recording.message
        }
        if (status.text.toString() != message) status.text = message
        status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE

        if (renderedPhase != phase) {
            renderedPhase = phase
            button.isEnabled = phase == RecordingService.Phase.IDLE || live
            button.visibility = if (button.isEnabled) View.VISIBLE else View.INVISIBLE
            button.contentDescription = if (live) "Остановить запись" else "Начать запись"
            button.background = recordingButtonBackground(live)
            if (resumed && phase == RecordingService.Phase.IDLE) checkAutomaticUpdate()
        }
    }

    private fun recordingButtonBackground(stop: Boolean): RippleDrawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(36, 48, 42))
        }
        val mark = GradientDrawable().apply {
            shape = if (stop) GradientDrawable.RECTANGLE else GradientDrawable.OVAL
            if (stop) cornerRadius = dp(3).toFloat()
            setColor(Color.rgb(255, 107, 104))
        }
        val inset = dp(if (stop) 21 else 18)
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            LayerDrawable(arrayOf(base, InsetDrawable(mark, inset))), null)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        main.post(refresh)
        checkAutomaticUpdate()
    }

    private fun checkAutomaticUpdate() {
        if (!updater.resumePendingInstall() && !BuildConfig.DEBUG) updater.checkForUpdates()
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
