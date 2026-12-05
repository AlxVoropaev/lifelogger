package com.lifelogger.watch

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.lifelogger.sync.WatchAudioProtocol
import com.lifelogger.storage.EncryptedRecorder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Each 64 KiB block is authenticated separately, keeping Keystore GCM memory bounded. */
object WatchRecording {
    private const val MAGIC = 0x4c575232
    private const val HEADER_SIZE = 12L
    private const val BLOCK_SIZE = 64 * 1024
    private const val BLOCK_OVERHEAD = 28L
    private const val KEY_ALIAS = "lifelogger-watch-audio-v1"

    fun directory(context: Context) = File(context.noBackupFilesDir, "watch-recordings").apply {
        check(mkdirs() || isDirectory) { "Не удалось открыть хранилище записей" }
    }

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private fun authenticate(cipher: Cipher, header: ByteArray, name: String, index: Long) {
        cipher.updateAAD(header)
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        cipher.updateAAD(ByteBuffer.allocate(8).putLong(index).array())
    }

    @Synchronized
    fun save(context: Context, ready: File): File {
        require(ready.name.endsWith(".ready"))
        val destination = File(directory(context), ready.name.removeSuffix(".ready") + ".m4a")
        if (destination.exists()) {
            ready.delete()
            return destination
        }
        val temporary = File(destination.path + ".encrypting")
        val size = ready.length()
        require(size > 0) { "Пустая запись" }
        val header = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(MAGIC)
                output.writeLong(size)
            }
        }.toByteArray()
        val secret = key()
        try {
            FileOutputStream(temporary).use { output ->
                output.write(header)
                DataInputStream(FileInputStream(ready)).use { input ->
                    var remaining = size
                    var index = 0L
                    while (remaining > 0) {
                        val block = ByteArray(minOf(BLOCK_SIZE.toLong(), remaining).toInt())
                        input.readFully(block)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                            init(Cipher.ENCRYPT_MODE, secret)
                        }
                        authenticate(cipher, header, destination.name, index++)
                        output.write(cipher.iv)
                        output.write(cipher.doFinal(block))
                        remaining -= block.size
                    }
                    check(input.read() == -1) { "Размер записи изменился" }
                }
                output.fd.sync()
            }
            check(temporary.renameTo(destination)) { "Не удалось сохранить запись" }
            ready.delete()
            return destination
        } finally {
            temporary.delete()
        }
    }

    fun clearSize(file: File): Long = DataInputStream(FileInputStream(file)).use { input ->
        check(input.readInt() == MAGIC) { "Неверный формат записи" }
        input.readLong().also { size ->
            check(size in 1..WatchAudioProtocol.MAX_BYTES) { "Неверный размер записи" }
            val blocks = (size + BLOCK_SIZE - 1) / BLOCK_SIZE
            check(file.length() == HEADER_SIZE + size + blocks * BLOCK_OVERHEAD) { "Запись повреждена" }
        }
    }

    fun open(context: Context, file: File): InputStream {
        require(file.parentFile?.canonicalFile == directory(context).canonicalFile)
        val size = clearSize(file)
        val input = DataInputStream(FileInputStream(file))
        try {
            val header = ByteArray(HEADER_SIZE.toInt())
            input.readFully(header)
            val secret = key()
            return object : InputStream() {
                private var remaining = size
                private var index = 0L
                private var block = ByteArray(0)
                private var offset = 0
                private var closed = false

                private fun nextBlock(): Boolean {
                    check(!closed) { "Поток закрыт" }
                    if (offset < block.size) return true
                    if (remaining == 0L) return false
                    val count = minOf(BLOCK_SIZE.toLong(), remaining).toInt()
                    val iv = ByteArray(12)
                    val encrypted = ByteArray(count + 16)
                    input.readFully(iv)
                    input.readFully(encrypted)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                        init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, iv))
                    }
                    authenticate(cipher, header, file.name, index++)
                    block = cipher.doFinal(encrypted)
                    offset = 0
                    remaining -= count
                    if (remaining == 0L) check(input.read() == -1) { "Лишние данные в записи" }
                    return true
                }

                override fun read(): Int {
                    if (!nextBlock()) return -1
                    return block[offset++].toInt() and 0xff
                }

                override fun read(bytes: ByteArray, start: Int, length: Int): Int {
                    require(start >= 0 && length >= 0 && start <= bytes.size - length)
                    if (length == 0) return 0
                    if (!nextBlock()) return -1
                    val count = minOf(length, block.size - offset)
                    block.copyInto(bytes, start, offset, offset + count)
                    offset += count
                    return count
                }

                override fun close() {
                    closed = true
                    block.fill(0)
                    input.close()
                }
            }
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }

    /** Finalized files remain available for retry if encryption fails. */
    @Synchronized
    fun recover(context: Context) {
        val directory = directory(context)
        EncryptedRecorder.recover(directory)
        directory.listFiles()?.forEach { file ->
            when (file.extension) {
                "partial" -> if (RecordingService.state.phase == RecordingService.Phase.IDLE) file.delete()
                "encrypting" -> file.delete()
                "ready" -> try {
                    save(context, file)
                } catch (error: Exception) {
                    Log.w("WatchRecording", "Recording encryption will retry: ${error.javaClass.simpleName}")
                }
            }
        }
    }
}
