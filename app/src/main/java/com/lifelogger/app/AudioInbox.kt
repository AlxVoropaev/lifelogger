package com.lifelogger.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.lifelogger.storage.syncDirectory
import com.lifelogger.sync.WatchAudioProtocol
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Queues audio from the widget and watch while the diary is locked, without persisting plaintext or its vault key. */
object AudioInbox {
    const val MAX_AUDIO_BYTES = WatchAudioProtocol.MAX_BYTES
    private val random = SecureRandom()
    private val stageLocks = Source.entries.associateWith { Any() }
    private val keyLock = Any()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val magic = "LFLWATCH1".toByteArray(Charsets.US_ASCII)

    enum class Source(val directory: String, val filename: String, val mimeType: String) {
        WATCH("watch-inbox", "Запись с часов.m4a", "audio/mp4"),
        WIDGET("widget-inbox", "Быстрая запись.wav", "audio/wav"),
        EDITOR("editor-inbox", "Восстановленная запись.wav", "audio/wav")
    }

    data class DrainResult(val imported: Int, val failed: Int)

    internal data class Transcription(val source: Source, val entryId: String)

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    /** Consumes exactly the advertised length, including retries, and leaves [audio] open. */
    fun stage(
        context: Context, id: UUID, recordedAtMillis: Long, expectedSize: Long, audio: InputStream,
        source: Source = Source.WATCH, verifyEof: Boolean = false
    ) = synchronized(stageLocks.getValue(source)) {
        require(recordedAtMillis > 0) { "Некорректное время записи" }
        require(expectedSize in 1..MAX_AUDIO_BYTES) { "Недопустимый размер записи" }
        val root = root(context, source)
        val target = AtomicFile(File(root, "$id.pending"))
        if (hasReceipt(root, id) || target.baseFile.isFile ||
            File(target.baseFile.path + ".bak").isFile) {
            copyExactly(audio, null, expectedSize)
            if (verifyEof) require(audio.read() == -1) { "Лишние данные в аудиозаписи" }
            syncDirectory(root)
            notifyListeners()
            return@synchronized
        }
        val keyBytes = ByteArray(32).also(random::nextBytes)
        try {
            target.writeChecked { output ->
                val key = SecretKeySpec(keyBytes, "AES")
                val wrapper = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.ENCRYPT_MODE, inboxKey(context))
                    updateAAD(id.toString().toByteArray(Charsets.UTF_8))
                }
                val wrapped = wrapper.iv + wrapper.doFinal(keyBytes)
                val header = DataOutputStream(output)
                header.write(magic)
                header.writeInt(wrapped.size)
                header.write(wrapped)
                val encrypted = Vault.Companion.ChunkOutput(output, key, "watch-inbox:$id", random)
                DataOutputStream(encrypted).apply {
                    writeLong(recordedAtMillis)
                    writeLong(expectedSize)
                }
                copyExactly(audio, encrypted, expectedSize)
                if (verifyEof) require(audio.read() == -1) { "Лишние данные в аудиозаписи" }
                encrypted.finish()
            }
        } finally {
            keyBytes.fill(0)
        }
        notifyListeners()
    }

    /** Run on the diary's worker while unlocked. A broken recording does not hide other ones. */
    @Synchronized
    fun drain(context: Context, vault: Vault, autoTranscribe: Boolean = false): DrainResult {
        val results = Source.entries.map { drain(context, vault, it, autoTranscribe) }
        return DrainResult(results.sumOf { it.imported }, results.sumOf { it.failed })
    }

    private fun drain(context: Context, vault: Vault, source: Source, autoTranscribe: Boolean): DrainResult {
        val root = root(context, source)
        var imported = 0
        var failed = 0
        val ids = root.listFiles().orEmpty()
            .filter { it.name.endsWith(".pending") || it.name.endsWith(".pending.bak") }
            .map { it.name.removeSuffix(".bak").removeSuffix(".pending") }.distinct()
        for (name in ids) {
            try {
                val id = UUID.fromString(name)
                require(id.toString() == name)
                val pending = AtomicFile(File(root, "$id.pending"))
                val receipt = AtomicFile(File(root, "$id.done"))
                if (!hasReceipt(root, id)) {
                    // Authenticate every byte before changing the diary. Reopen for bounded-memory import.
                    open(context, id, pending).use { verified ->
                        val (_, size) = readMetadata(verified)
                        copyExactly(verified, null, size)
                        require(verified.read() == -1) { "Лишние данные в аудиозаписи" }
                    }
                    open(context, id, pending).use { input ->
                        val (timestamp, size) = readMetadata(input)
                        val media = java.io.PushbackInputStream(input, 12)
                        val header = ByteArray(minOf(size, 12).toInt()).also { DataInputStream(media).readFully(it) }
                        media.unread(header)
                        val wav = header.size == 12 && String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                            String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
                        val mime = if (wav) "audio/wav" else source.mimeType
                        val filename = if (wav) source.filename.removeSuffix(".m4a").removeSuffix(".wav") + ".wav"
                            else source.filename
                        vault.importQueuedRecording(id.toString(), timestamp, media, filename, mime)
                        // A prior attempt may already have saved the entry without consuming the stream.
                        if (media.read() != -1) {
                            val discard = ByteArray(64 * 1024)
                            try {
                                while (media.read(discard) != -1) { /* Already validated above. */ }
                            } finally { discard.fill(0) }
                        }
                        require(input.bytesRead == size) { "Лишние данные в аудиозаписи" }
                    }
                    if (autoTranscribe) transcriptionMarker(root, id.toString()).createNewFile()
                    receipt.writeChecked { it.write(1) }
                    imported++
                }
                pending.delete()
            } catch (_: Exception) {
                failed++
            }
        }
        return DrainResult(imported, failed)
    }

    internal fun nextTranscription(context: Context, exceptEntryId: String?): Transcription? {
        for (source in Source.entries) {
            val root = root(context, source)
            for (file in root.listFiles().orEmpty()) {
                if (!file.name.endsWith(".transcribe")) continue
                val entryId = file.name.removeSuffix(".transcribe")
                if (entryId != exceptEntryId) return Transcription(source, entryId)
            }
        }
        return null
    }

    internal fun finishTranscription(context: Context, job: Transcription) {
        val marker = transcriptionMarker(root(context, job.source), job.entryId)
        check(marker.delete() || !marker.exists()) { "Не удалось очистить очередь распознавания." }
    }

    private fun transcriptionMarker(root: File, entryId: String) = File(root, "$entryId.transcribe")

    private fun root(context: Context, source: Source) = File(context.noBackupFilesDir, source.directory).apply {
        if (mkdirs()) syncDirectory(context.noBackupFilesDir)
        check(isDirectory) { "Не удалось создать папку для аудиозаписей" }
    }

    private fun hasReceipt(root: File, id: UUID): Boolean {
        val receipt = AtomicFile(File(root, "$id.done"))
        if (!receipt.baseFile.exists() && !File(receipt.baseFile.path + ".bak").exists()) return false
        receipt.openRead().use {
            require(it.read() == 1 && it.read() == -1) { "Повреждено подтверждение аудиозаписи" }
        }
        return true
    }

    private fun notifyListeners() { main.post { listeners.forEach { it() } } }

    private fun inboxKey(context: Context): SecretKey = synchronized(keyLock) {
        val alias = "${context.packageName}.watch-inbox.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    private class CountedInput(private val source: InputStream) : InputStream() {
        var bytesRead = 0L
            private set
        fun resetCount() { bytesRead = 0 }
        override fun read(): Int = source.read().also { if (it >= 0) bytesRead++ }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            source.read(buffer, offset, length).also { if (it > 0) bytesRead += it }
        override fun close() = source.close()
    }

    private fun open(context: Context, id: UUID, file: AtomicFile): CountedInput {
        val raw = file.openRead()
        try {
            val header = DataInputStream(raw)
            val signature = ByteArray(magic.size).also(header::readFully)
            require(signature.contentEquals(magic)) { "Неизвестный формат аудиозаписи" }
            val wrappedSize = header.readInt()
            require(wrappedSize == 60) { "Повреждён ключ аудиозаписи" }
            val wrapped = ByteArray(wrappedSize).also(header::readFully)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, inboxKey(context), GCMParameterSpec(128, wrapped.copyOfRange(0, 12)))
                updateAAD(id.toString().toByteArray(Charsets.UTF_8))
            }
            val bytes = cipher.doFinal(wrapped, 12, wrapped.size - 12)
            val key = try { SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
            val chunks = Vault.Companion.ChunkInput(raw, key, "watch-inbox:$id")
            return CountedInput(object : InputStream() {
                override fun read(): Int = chunks.read()
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = chunks.read(buffer, offset, length)
                override fun close() = raw.close()
            })
        } catch (error: Exception) {
            raw.close()
            throw error
        }
    }

    private fun readMetadata(input: CountedInput): Pair<Long, Long> {
        val data = DataInputStream(input)
        val timestamp = data.readLong()
        val size = data.readLong()
        require(timestamp > 0 && size in 1..MAX_AUDIO_BYTES) { "Повреждено описание аудиозаписи" }
        input.resetCount()
        return timestamp to size
    }

    private fun copyExactly(input: InputStream, output: java.io.OutputStream?, size: Long) {
        require(size >= 0)
        val buffer = ByteArray(64 * 1024)
        var remaining = size
        try {
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw EOFException("Запись с часов передана не полностью")
                if (count == 0) continue
                output?.write(buffer, 0, count)
                remaining -= count
            }
        } finally { buffer.fill(0) }
    }
}
