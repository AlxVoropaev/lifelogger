package com.lifelogger.watch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.UUID
import com.lifelogger.storage.EncryptedRecorder
import java.util.concurrent.Executors

class RecordingService : Service() {
    private lateinit var recorder: EncryptedRecorder
    private var wakeLock: PowerManager.WakeLock? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        recorder = EncryptedRecorder(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finishRecording()
        } else if (state.phase == Phase.IDLE) {
            startRecording()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            state = State(message = "Разрешите доступ к микрофону")
            stopSelf()
            return
        }
        state = State(Phase.STARTING, message = "Открываю микрофон…")
        try {
            val notifications = getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Запись аудио", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 0, Intent(this, WatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.lifelogger_notification_icon)
                .setContentTitle("Идёт запись")
                .setContentText("Нажмите «Стоп», чтобы сохранить")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Стоп", stop).build())
                .build()
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            val file = File(WatchRecording.directory(this), "${UUID.randomUUID()}_${System.currentTimeMillis()}.pcm")
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lifelogger:watch-recording").apply { acquire(60 * 60 * 1000L) }
            recorder.start(file, 120 * 1024 * 1024) { finishRecording() }
            state = State(Phase.RECORDING, SystemClock.elapsedRealtime())
        } catch (error: Exception) {
            releaseWakeLock()
            state = State(message = "Не удалось начать запись. Проверьте микрофон и свободное место.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun finishRecording(interruption: String? = null) {
        if (!recorder.isRecording) return
        val duration = (SystemClock.elapsedRealtime() - state.startedAt) / 1000
        state = state.copy(phase = Phase.SAVING, message = "Сохраняем аудио…", durationSeconds = duration)
        val recording = recorder.finish()
        worker.execute {
            val file = runCatching { recording.get() }.getOrNull()
            WatchSync.schedule(this)
            main.post {
                releaseWakeLock()
                state = State(
                    message = if (file != null) interruption ?: "Сохранено на часах" else "Не удалось сохранить запись",
                    durationSeconds = if (file != null) duration else 0,
                    queuedName = file?.name
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        if (recorder.isRecording) finishRecording("Запись остановлена")
        recorder.close()
        releaseWakeLock()
        worker.shutdown()
        super.onDestroy()
    }

    enum class Phase { IDLE, STARTING, RECORDING, SAVING }
    data class State(
        val phase: Phase = Phase.IDLE,
        val startedAt: Long = 0,
        val message: String = "",
        val durationSeconds: Long = 0,
        val queuedName: String? = null
    )

    companion object {
        const val ACTION_START = "com.lifelogger.watch.START"
        const val ACTION_STOP = "com.lifelogger.watch.STOP"
        private const val CHANNEL_ID = "watch-recording"
        @Volatile var state = State()
            private set
    }
}
