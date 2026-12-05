package com.lifelogger.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.lifelogger.storage.EncryptedRecorder
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class JournalAudio(
    private val context: Context,
    private val recordingDirectory: File = editorDirectory(context)
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val recorder = EncryptedRecorder(context)
    private var recognitionCallback: ((Result<String>) -> Unit)? = null
    @Volatile private var upload: java.net.HttpURLConnection? = null
    private var closed = false

    val isRecording get() = recorder.isRecording

    fun startRecording(id: String, onCaptureEnded: () -> Unit = {}) {
        checkMainThread()
        check(!closed)
        check(recordingDirectory.mkdirs() || recordingDirectory.isDirectory)
        recorder.start(File(recordingDirectory, "$id.mp3"), 32 * 1024 * 1024, onCaptureEnded)
    }

    fun finishRecording(): Future<File> {
        checkMainThread()
        return recorder.finish()
    }

    fun transcribeOnline(
        settings: PolzaSettings,
        attachment: Attachment,
        openAudio: () -> InputStream,
        onResult: (Result<String>) -> Unit
    ) {
        checkMainThread()
        val connection = polzaConnection()
        upload = connection
        recognitionCallback = onResult
        worker.execute {
            val result = runCatching {
                check(upload === connection) { "Распознавание отменено" }
                transcribeWithPolza(connection, settings.key(), attachment, openAudio)
            }
            connection.disconnect()
            main.post {
                if (upload === connection) {
                    upload = null
                    finishRecognition(result)
                }
            }
        }
    }

    fun cancelTranscription() {
        checkMainThread()
        finishRecognition(Result.failure(IllegalStateException("Распознавание отменено")))
    }

    private fun finishRecognition(result: Result<String>) {
        val connection = upload
        upload = null
        connection?.disconnect()
        val callback = recognitionCallback
        recognitionCallback = null
        if (!closed) callback?.invoke(result)
    }

    /** Stops microphone and cloud upload and removes every recording draft owned by this instance. */
    override fun close() {
        checkMainThread()
        if (closed) return
        closed = true
        finishRecognition(Result.failure(IllegalStateException("Аудиозапись закрыта")))
        recorder.close()
        worker.shutdown()
    }

    companion object {
        private fun editorDirectory(context: Context) = File(context.noBackupFilesDir, "editor-recordings")

        /** Recover recordings whose draft was interrupted before the capture could be attached. */
        fun retryEditorRecordings(context: Context, vault: Vault): Int {
            val directory = editorDirectory(context)
            var failed = EncryptedRecorder.recover(directory)
            directory.listFiles { file -> EncryptedRecorder.isCapture(file) }?.forEach { file ->
                if (runCatching {
                    val (id, timestamp, entryId) = file.nameWithoutExtension.split('_', limit = 3)
                    val draft = runCatching { vault.readDraft()?.entry }.getOrNull()
                    val attachment = draft?.takeIf { it.id == entryId }?.attachments?.firstOrNull { it.id == id }
                        ?: vault.readEntry(entryId)?.attachments?.firstOrNull { it.id == id }
                    if (attachment == null) {
                        EncryptedRecorder.open(file).use { input ->
                            AudioInbox.stage(context, UUID.fromString(id), timestamp.toLong(),
                                EncryptedRecorder.size(file), input, AudioInbox.Source.EDITOR, verifyEof = true)
                        }
                    }
                    check(file.delete() || !file.exists())
                }.isFailure) failed++
            }
            return failed
        }
    }

    private fun checkMainThread() = check(Looper.myLooper() == Looper.getMainLooper())
}
