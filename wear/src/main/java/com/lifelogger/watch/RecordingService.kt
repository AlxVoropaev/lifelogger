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
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.Executors

class RecordingService : Service() {
    private var recorder: MediaRecorder? = null
    private var temporary: File? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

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
            val file = File(WatchRecording.directory(this), "${UUID.randomUUID()}_${System.currentTimeMillis()}.partial")
            temporary = file
            @Suppress("DEPRECATION")
            val audio = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            recorder = audio
            audio.setAudioSource(MediaRecorder.AudioSource.MIC)
            audio.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            audio.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            audio.setAudioChannels(1)
            audio.setAudioSamplingRate(44100)
            audio.setAudioEncodingBitRate(64000)
            audio.setMaxFileSize(120L * 1024 * 1024)
            audio.setOutputFile(file.absolutePath)
            audio.setOnErrorListener { _, _, _ -> main.post { finishRecording("Микрофон прервал запись") } }
            audio.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                    main.post { finishRecording("Достигнут предел размера. Запись сохранена.") }
                }
            }
            audio.prepare()
            audio.start()
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lifelogger:watch-recording").apply { acquire() }
            state = State(Phase.RECORDING, SystemClock.elapsedRealtime())
        } catch (error: Exception) {
            releaseRecorder()
            temporary?.delete()
            temporary = null
            state = State(message = "Не удалось начать запись. Проверьте микрофон и свободное место.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun finishRecording(interruption: String? = null) {
        val audio = recorder ?: return
        val file = temporary ?: return
        val duration = (SystemClock.elapsedRealtime() - state.startedAt) / 1000
        state = state.copy(phase = Phase.SAVING, message = "Сохраняем аудио…", durationSeconds = duration)
        var failure: Exception? = null
        try {
            audio.stop()
            RandomAccessFile(file, "rw").use { it.fd.sync() }
        } catch (error: Exception) {
            failure = error
        } finally {
            releaseRecorder()
            temporary = null
        }
        if (failure != null) {
            file.delete()
            state = State(message = "Запись не сохранилась. Попробуйте записать ещё раз.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        worker.execute {
            val ready = File(file.parentFile, file.name.removeSuffix(".partial") + ".ready")
            val result = runCatching {
                check(file.renameTo(ready)) { "Не удалось завершить запись" }
                WatchRecording.save(this, ready)
            }
            val recoverable = ready.exists()
            val queuedName = result.getOrNull()?.name
                ?: if (recoverable) ready.nameWithoutExtension + ".m4a" else null
            val message = when {
                result.isSuccess -> interruption ?: "Сохранено на часах"
                recoverable -> "Передача будет повторена"
                else -> "Не удалось сохранить запись"
            }
            WatchSync.schedule(this)
            main.post {
                state = State(
                    message = message,
                    durationSeconds = if (queuedName != null) duration else 0,
                    queuedName = queuedName
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun releaseRecorder() {
        recorder?.let { runCatching { it.release() } }
        recorder = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        if (recorder != null) finishRecording("Запись остановлена")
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
