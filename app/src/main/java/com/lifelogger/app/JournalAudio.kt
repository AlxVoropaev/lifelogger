package com.lifelogger.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Private plaintext drafts exist only until attachment import or close(). */
class JournalAudio(private val context: Context, private val recordingDirectory: File = context.cacheDir) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val drafts = mutableListOf<File>()
    private var session: Recording? = null
    private var recognizer: SpeechRecognizer? = null
    private var recognitionPipe: Array<ParcelFileDescriptor>? = null
    private var recognitionCallback: ((Result<String>) -> Unit)? = null
    private var upload: java.net.HttpURLConnection? = null
    private var recognitionTimeout: Runnable? = null
    private var closed = false

    val isRecording: Boolean get() = session != null
    val supportsTranscription: Boolean
        get() = Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    private class Recording(val recorder: AudioRecord, val file: File) {
        @Volatile var running = true
        var task: Future<*>? = null
        @Volatile var error: Throwable? = null
    }

    /** Requires RECORD_AUDIO permission. Records mono 16 kHz PCM in a WAV container. */
    fun startRecording(onCaptureEnded: () -> Unit = {}) {
        checkMainThread()
        check(!closed) { "Аудиозапись уже закрыта" }
        check(session == null) { "Запись уже идёт" }
        check(activeCapture == null) { "Остановите текущую запись аудио." }
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Разрешите доступ к микрофону"
        }
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Микрофон не поддерживает запись 16 кГц" }
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, 8192))
            .build()
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            error("Не удалось открыть микрофон")
        }
        val file = try {
            File.createTempFile("journal-recording-", ".wav", recordingDirectory)
        } catch (error: Throwable) {
            recorder.release()
            throw error
        }
        drafts.add(file)
        val recording = Recording(recorder, file)
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Микрофон занят" }
        } catch (error: Throwable) {
            recorder.release()
            drafts.remove(file)
            file.delete()
            throw error
        }
        session = recording
        activeCapture = recording
        recording.task = worker.submit {
            try {
                RandomAccessFile(file, "rw").use { output ->
                    output.write(wavHeader(0))
                    val buffer = ByteArray(8192)
                    var written = 0
                    while (recording.running && written < MAX_RECORDING_BYTES) {
                        val count = recorder.read(buffer, 0, minOf(buffer.size, MAX_RECORDING_BYTES - written))
                        if (count < 0 && recording.running) error("Ошибка микрофона ($count)")
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        written += count
                    }
                    check(written > 0) { "Аудиозапись пуста" }
                    output.seek(0)
                    output.write(wavHeader(written))
                    output.fd.sync()
                }
            } catch (error: Throwable) {
                recording.error = error
            } finally {
                recording.running = false
                runCatching { recorder.stop() }
                recorder.release()
                main.post {
                    if (activeCapture === recording) activeCapture = null
                    if (session === recording) onCaptureEnded()
                }
            }
        }
    }

    /** Transfers ownership of the WAV to the caller, including cleanup after encryption. */
    fun finishRecording(): Future<File> {
        checkMainThread()
        val recording = checkNotNull(session) { "Нет активной записи" }
        session = null
        drafts.remove(recording.file)
        recording.running = false
        runCatching { recording.recorder.stop() }
        return worker.submit<File> {
            recording.error?.let {
                recording.file.delete()
                throw it
            }
            recording.file
        }
    }

    /** Transcribes a WAV produced by this class using the device's offline recognition engine. */
    @SuppressLint("NewApi") // supportsTranscription guards the API 33 audio-source interface.
    fun transcribe(file: File, onResult: (Result<String>) -> Unit) {
        checkMainThread()
        check(!closed) { "Аудиозапись уже закрыта" }
        if (!supportsTranscription) {
            onResult(Result.failure(IllegalStateException("Локальное распознавание недоступно. Расшифровку можно ввести вручную.")))
            return
        }
        if (recognizer != null) {
            onResult(Result.failure(IllegalStateException("Распознавание уже идёт")))
            return
        }
        val valid = runCatching {
            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(44)
                input.readFully(header)
                val view = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                check(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(header, 8, 4, Charsets.US_ASCII) == "WAVE" &&
                    String(header, 36, 4, Charsets.US_ASCII) == "data" &&
                    view.getShort(20).toInt() == 1 && view.getShort(22).toInt() == 1 &&
                    view.getInt(24) == SAMPLE_RATE && view.getShort(34).toInt() == 16 &&
                    file.length() in 45..(MAX_RECORDING_BYTES + 44).toLong()) { "Неподдерживаемый формат записи" }
            }
        }
        if (valid.isFailure) {
            onResult(Result.failure(valid.exceptionOrNull()!!))
            return
        }
        recognitionCallback = onResult
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            recognitionPipe = pipe
            val speech = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            recognizer = speech
            val segments = mutableListOf<String>()
            speech.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onError(error: Int) {
                    finishRecognition(Result.failure(IllegalStateException("Локальное распознавание завершилось с кодом $error. Проверьте офлайн-модель языка или введите текст вручную.")))
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    finishRecognition(if (text.isBlank()) Result.failure(IllegalStateException("Речь не распознана")) else Result.success(text))
                }
                override fun onSegmentResults(segmentResults: Bundle) {
                    segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { segments.add(it) }
                }
                override fun onEndOfSegmentedSession() {
                    val text = segments.joinToString(" ").trim()
                    finishRecognition(if (text.isEmpty()) Result.failure(IllegalStateException("Речь не распознана")) else Result.success(text))
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            speech.startListening(intent)
            worker.execute {
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                        file.inputStream().use { input ->
                            check(input.skip(44) == 44L)
                            input.copyTo(output)
                        }
                    }
                }.onFailure { error -> main.post { if (recognitionPipe === pipe) finishRecognition(Result.failure(error)) } }
            }
            val timeout = Runnable { finishRecognition(Result.failure(IllegalStateException("Истекло время распознавания. Текст можно ввести вручную."))) }
            recognitionTimeout = timeout
            main.postDelayed(timeout, 10 * 60 * 1000L)
        } catch (error: Throwable) {
            finishRecognition(Result.failure(error))
        }
    }

    internal fun transcribeOnline(file: File, settings: PolzaSettings, attachment: Attachment, onResult: (Result<String>) -> Unit) {
        checkMainThread()
        val connection = polzaConnection()
        upload = connection
        recognitionCallback = onResult
        worker.execute {
            val result = runCatching { transcribeWithPolza(connection, settings.key(), file, attachment) }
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
        upload?.disconnect()
        upload = null
        val callback = recognitionCallback
        recognitionCallback = null
        recognitionTimeout?.let { main.removeCallbacks(it) }
        recognitionTimeout = null
        recognizer?.destroy()
        recognizer = null
        recognitionPipe?.forEach { runCatching { it.close() } }
        recognitionPipe = null
        if (!closed) callback?.invoke(result)
    }

    /** Stops microphone/recognizer and removes every recording draft owned by this instance. */
    override fun close() {
        checkMainThread()
        if (closed) return
        closed = true
        finishRecognition(Result.failure(IllegalStateException("Аудиозапись закрыта")))
        session?.let { recording ->
            recording.running = false
            runCatching { recording.recorder.stop() }
        }
        session = null
        worker.execute { drafts.forEach { it.delete() } }
        worker.shutdown()
    }

    private fun checkMainThread() = check(Looper.myLooper() == Looper.getMainLooper()) { "Вызов требуется в основном потоке" }

    private fun wavHeader(payloadLength: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray(Charsets.US_ASCII))
        putInt(payloadLength + 36)
        put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(SAMPLE_RATE)
        putInt(SAMPLE_RATE * 2)
        putShort(2)
        putShort(16)
        put("data".toByteArray(Charsets.US_ASCII))
        putInt(payloadLength)
    }.array()

    private companion object {
        var activeCapture: Recording? = null // Accessed only on the main thread.
        const val SAMPLE_RATE = 16_000
        // Keeps a recording below the vault's per-attachment memory budget (~17 minutes).
        const val MAX_RECORDING_BYTES = 32 * 1024 * 1024
    }
}
