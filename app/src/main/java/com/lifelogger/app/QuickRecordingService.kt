package com.lifelogger.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.ResultReceiver
import android.widget.Toast
import java.io.File
import java.util.UUID
import com.lifelogger.storage.EncryptedRecorder
import java.util.concurrent.Executors

class QuickRecordingService : Service() {
    private lateinit var audio: JournalAudio
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var startedAt = 0L
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        audio = JournalAudio(applicationContext, recordingDirectory(this))
        worker.execute { File(cacheDir, "widget-recordings").deleteRecursively() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_TOGGLE -> when (phase) {
                Phase.IDLE -> startRecording()
                Phase.RECORDING -> finishRecording()
                Phase.SAVING -> Unit
            }
            ACTION_START -> if (phase == Phase.IDLE) startRecording()
            ACTION_STOP -> if (phase == Phase.RECORDING) finishRecording() else if (phase == Phase.IDLE) stopSelfResult(startId)
            else -> if (phase == Phase.IDLE) stopSelfResult(startId)
        }
        @Suppress("DEPRECATION")
        intent?.getParcelableExtra<ResultReceiver>(EXTRA_REPLY)?.send(0, null)
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            complete(R.string.widget_recording_permission)
            return
        }
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lifelogger:quick-recording")
                .apply { acquire(20 * 60 * 1000L) }
            startedAt = System.currentTimeMillis()
            audio.startRecording("${UUID.randomUUID()}_$startedAt", ::finishRecording)
            setPhase(Phase.RECORDING)
        } catch (_: Exception) {
            complete(R.string.widget_recording_start_failed)
        }
    }

    private fun finishRecording() {
        if (phase != Phase.RECORDING) return
        setPhase(Phase.SAVING)
        val recording = audio.finishRecording()
        worker.execute {
            val result = runCatching {
                val file = recording.get()
                stageRecording(this, file)
            }
            main.post {
                if (phase == Phase.SAVING) complete(
                    if (result.isSuccess) R.string.widget_recording_saved else R.string.widget_recording_save_failed
                )
            }
        }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.widget_recording_name), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(this, 0,
            Intent(this, QuickRecordingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.lifelogger_notification_icon)
            .setContentTitle(getString(R.string.widget_recording_in_progress))
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.widget_recording_stop), stop).build())
            .build()
    }

    private fun setPhase(value: Phase) {
        phase = value
        CompactRecordingWidget.refresh(this)
    }

    private fun complete(message: Int) {
        releaseWakeLock()
        setPhase(Phase.IDLE)
        stopForeground(STOP_FOREGROUND_REMOVE)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        stopSelfResult(latestStartId)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        if (phase == Phase.RECORDING) finishRecording()
        audio.close()
        worker.shutdown()
        releaseWakeLock()
        setPhase(Phase.IDLE)
        super.onDestroy()
    }

    enum class Phase { IDLE, RECORDING, SAVING }

    companion object {
        private const val ACTION_START = "com.lifelogger.app.widget.START"
        private const val ACTION_STOP = "com.lifelogger.app.widget.STOP"
        private const val ACTION_TOGGLE = "com.lifelogger.app.widget.TOGGLE"
        private const val EXTRA_REPLY = "reply"
        private const val CHANNEL_ID = "quick-recording"
        private const val NOTIFICATION_ID = 2
        var phase = Phase.IDLE
            private set

        fun toggleIntent(context: Context) = Intent(context, QuickRecordingService::class.java).setAction(ACTION_TOGGLE)

        fun startIntent(context: Context, reply: ResultReceiver) =
            Intent(context, QuickRecordingService::class.java).setAction(ACTION_START).putExtra(EXTRA_REPLY, reply)

        fun recordingDirectory(context: Context) = File(context.noBackupFilesDir, "widget-recordings")

        @Synchronized
        private fun stageRecording(context: Context, file: File) {
            if (!file.isFile) return
            val (id, timestamp) = file.nameWithoutExtension.split('_', limit = 2)
            EncryptedRecorder.open(file).use { input ->
                AudioInbox.stage(context, UUID.fromString(id), timestamp.toLong(),
                    EncryptedRecorder.size(file), input, AudioInbox.Source.WIDGET, verifyEof = true)
            }
            check(file.delete() || !file.exists()) { "Не удалось очистить сохранённую запись." }
        }

        /** Called when the diary opens. A failed transfer remains encrypted for another retry. */
        fun retryRecordings(context: Context): Int {
            val directory = recordingDirectory(context)
            var failed = EncryptedRecorder.recover(directory)
            directory.listFiles { file -> EncryptedRecorder.isCapture(file) }?.forEach { file ->
                if (runCatching { stageRecording(context, file) }.isFailure) failed++
            }
            return failed
        }
    }
}
