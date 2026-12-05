package com.lifelogger.app

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import com.lifelogger.storage.EncryptedSpool
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** Provider I/O runs outside the vault worker. Cancellation can close a pending descriptor. */
internal class DocumentTransfer(private val resolver: ContentResolver) {
    private val signal = CancellationSignal()
    @Volatile private var descriptor: ParcelFileDescriptor? = null
    @Volatile private var cancelled = false
    @Volatile private var lastProgress = SystemClock.elapsedRealtime()

    fun expired(): Boolean = SystemClock.elapsedRealtime() - lastProgress > TimeUnit.MINUTES.toMillis(2)

    fun cancel(stopProvider: (() -> Unit) -> Unit) {
        cancelled = true
        stopProvider { runCatching { descriptor?.close() } }
        stopProvider { signal.cancel() }
    }

    private fun ensureActive() {
        if (cancelled) throw IOException("Операция с файлом отменена.")
    }

    private fun validate(uri: Uri) {
        ensureActive()
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Не удалось открыть выбранный документ." }
    }

    fun name(uri: Uri): String? {
        validate(uri)
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)
                ?.use { if (it.moveToFirst()) it.getString(0)?.take(160)?.takeIf(String::isNotBlank) else null }
        }.getOrNull()
    }

    fun mimeType(uri: Uri): String? {
        validate(uri)
        return resolver.getType(uri)
    }

    fun receive(uri: Uri, target: File, maxBytes: Long) =
        receive(uri) { input -> EncryptedSpool.write(target) { copy(input, it, maxBytes) } }

    fun receiveArchive(uri: Uri, target: File, maxBytes: Long) =
        receive(uri) { input -> target.outputStream().use { copy(input, it, maxBytes) } }

    private fun receive(uri: Uri, read: (InputStream) -> Unit) {
        validate(uri)
        val asset = requireNotNull(resolver.openAssetFileDescriptor(uri, "r", signal)) {
            "Не удалось открыть документ."
        }
        descriptor = asset.parcelFileDescriptor
        try {
            asset.use {
                ensureActive()
                it.createInputStream().use(read)
            }
        } finally { descriptor = null }
        ensureActive()
    }

    private fun copy(input: InputStream, output: OutputStream, maximum: Long) {
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        try {
            while (true) {
                ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                copied += count
                require(copied <= maximum) { "Файл превышает допустимый размер." }
                output.write(buffer, 0, count)
                lastProgress = SystemClock.elapsedRealtime()
            }
        } finally {
            buffer.fill(0)
        }
    }
}
