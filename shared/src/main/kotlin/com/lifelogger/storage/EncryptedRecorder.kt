package com.lifelogger.storage

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.system.Os
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Encodes microphone samples directly into a private encrypted MP3 spool. */
internal class EncryptedRecorder(private val context: Context) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var capture: Capture? = null
    val isRecording get() = capture != null

    private class Capture(val recorder: AudioRecord, val partial: File, val result: File) {
        @Volatile var running = true
        lateinit var finished: Future<File>
    }

    fun start(file: File, maxBytes: Int, onCaptureEnded: () -> Unit) {
        check(capture == null && active == null) { "Остановите текущую запись аудио." }
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Разрешите доступ к микрофону"
        }
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Микрофон не поддерживает запись 16 кГц" }
        val recorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, 8192)).build()
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Не удалось открыть микрофон" }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Микрофон занят" }
        } catch (error: Throwable) {
            recorder.release()
            throw error
        }
        val partial = File(file.parentFile, file.nameWithoutExtension + ".mp3-part")
        val recording = Capture(recorder, partial, file)
        capture = recording
        active = recording
        recording.finished = worker.submit<File> {
            try {
                EncryptedSpool.write(partial) { output ->
                    val samples = ShortArray(4096)
                    try {
                        Mp3Encoder(SAMPLE_RATE, 1, output).use { encoder ->
                            var remaining = maxBytes / Short.SIZE_BYTES
                            while (recording.running && remaining > 0) {
                                val count = recorder.read(samples, 0, minOf(samples.size, remaining))
                                if (count < 0 && recording.running) error("Ошибка микрофона ($count)")
                                if (count <= 0) break
                                encoder.write(ShortBuffer.wrap(samples, 0, count))
                                remaining -= count
                            }
                            encoder.finish()
                        }
                    } finally {
                        samples.fill(0)
                    }
                }
                Os.rename(partial.path, file.path)
                syncDirectory(checkNotNull(file.parentFile))
                file
            } finally {
                recording.running = false
                runCatching { recorder.stop() }
                recorder.release()
                main.post {
                    if (active === recording) active = null
                    if (capture === recording) onCaptureEnded()
                }
            }
        }
    }

    fun finish(): Future<File> {
        val recording = checkNotNull(capture) { "Нет активной записи" }
        capture = null
        recording.running = false
        runCatching { recording.recorder.stop() }
        return recording.finished
    }

    override fun close() {
        if (isRecording) {
            val recording = checkNotNull(capture)
            val finished = finish()
            worker.execute {
                runCatching { finished.get().delete() }
                recording.partial.delete()
            }
        }
        worker.shutdown()
    }

    companion object {
        @Volatile private var active: Capture? = null
        private const val SAMPLE_RATE = 16_000
        private const val WAV_HEADER = 44

        /** Retry publishing fully encrypted captures after a failed rename or process exit. */
        @Synchronized
        fun recover(directory: File): Int {
            var failed = 0
            directory.listFiles { file -> file.isFile && file.extension in partialExtensions }?.forEach { partial ->
                if (partial != active?.partial) {
                    val completed = File(directory, partial.nameWithoutExtension + "." + partial.extension.removeSuffix("-part"))
                    if (runCatching {
                            verify(partial)
                            RandomAccessFile(partial, "rw").use { it.fd.sync() }
                            check(!completed.exists()) { "Запись уже существует" }
                            Os.rename(partial.path, completed.path)
                            syncDirectory(directory)
                        }.isFailure) failed++
                }
            }
            return failed
        }

        private fun verify(file: File) {
            EncryptedSpool.open(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                try {
                    while (input.read(buffer) != -1) { /* Verify the final authenticated frame. */ }
                } finally { buffer.fill(0) }
            }
        }

        private val partialExtensions = setOf("pcm-part", "mp3-part")
        private val captureExtensions = setOf("pcm", "mp3")
        fun isCapture(file: File) = file.isFile && file.extension in captureExtensions

        fun size(file: File): Long = if (file.extension == "pcm") WAV_HEADER + payloadSize(file)
            else payloadSize(file)

        fun open(file: File): InputStream = if (file.extension == "pcm") openLegacyWav(file)
            else EncryptedSpool.open(file)

        private fun payloadSize(file: File): Long = EncryptedSpool.size(file).also {
            check(it in 1..Int.MAX_VALUE - WAV_HEADER.toLong()) { "Недопустимый размер записи" }
        }

        private fun openLegacyWav(file: File): InputStream {
            val size = payloadSize(file).toInt()
            val header = ByteBuffer.allocate(WAV_HEADER).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(size + 36)
                put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1)
                putShort(1)
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * 2)
                putShort(2)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(size)
            }
            return SequenceInputStream(ByteArrayInputStream(header.array()), EncryptedSpool.open(file))
        }
    }
}
