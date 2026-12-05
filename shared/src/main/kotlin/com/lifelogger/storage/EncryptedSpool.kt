package com.lifelogger.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Private temporary data protected even if the process dies before cleanup. */
internal object EncryptedSpool {
    private const val BLOCK = 64 * 1024
    private const val ALIAS = "lifelogger-private-spool-v1"
    private const val HEADER_VERSION = 1L
    private val random = SecureRandom()

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
    }

    private fun Cipher.scope(file: File, index: Long, size: Long) {
        updateAAD(file.nameWithoutExtension.toByteArray(Charsets.UTF_8))
        updateAAD(ByteBuffer.allocate(16).putLong(index).putLong(size).array())
    }

    fun write(file: File, produce: (OutputStream) -> Unit): Long {
        val material = ByteArray(32).also(random::nextBytes)
        val secret = SecretKeySpec(material, "AES")
        val wrap = Cipher.getInstance("AES/GCM/NoPadding")
        val envelope = try {
            wrap.init(Cipher.ENCRYPT_MODE, key())
            wrap.scope(file, -1, HEADER_VERSION)
            wrap.iv.also { check(it.size == 12) } + wrap.doFinal(material)
        } finally { material.fill(0) }
        return RandomAccessFile(file, "rw").use { target ->
            target.setLength(0)
            target.writeLong(-1)
            target.write(envelope)
            var size = 0L
            var index = 0L
            fun frame(bytes: ByteArray, offset: Int, count: Int) {
                val cipher = frameCipher(Cipher.ENCRYPT_MODE, secret, file, index++,
                    if (count == 0) size else -1)
                target.writeInt(count)
                target.write(cipher.doFinal(bytes, offset, count))
                size += count
            }
            val buffered = BufferedOutputStream(object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    var written = 0
                    while (written < length) {
                        val count = minOf(BLOCK, length - written)
                        frame(bytes, offset + written, count)
                        written += count
                    }
                }
            }, BLOCK)
            produce(buffered)
            buffered.flush()
            frame(ByteArray(0), 0, 0)
            target.seek(0)
            target.writeLong(size)
            target.fd.sync()
            size
        }
    }

    fun size(file: File): Long = DataInputStream(FileInputStream(file)).use {
        val size = it.readLong()
        if (size < 0 || size > file.length()) {
            throw IOException("Неполный файл")
        }
        size
    }

    private fun frameCipher(mode: Int, key: SecretKey, file: File, index: Long, size: Long): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            check(index >= 0)
            init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putLong(index).array()))
            scope(file, index, size)
        }

    fun open(file: File): java.io.InputStream {
        val source = DataInputStream(BufferedInputStream(FileInputStream(file)))
        try {
            val size = source.readLong()
            if (size < 0 || size > file.length()) {
                throw IOException("Неполный файл")
            }
            val iv = ByteArray(12).also(source::readFully)
            val wrapped = ByteArray(48).also(source::readFully)
            val unwrap = Cipher.getInstance("AES/GCM/NoPadding")
            unwrap.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            unwrap.scope(file, -1, HEADER_VERSION)
            val material = unwrap.doFinal(wrapped)
            val secret = try { SecretKeySpec(material, "AES") } finally { material.fill(0) }
            return object : java.io.InputStream() {
                private var index = 0L
                private var remaining = size
                private var frame = ByteArray(0)
                private var offset = 0
                private var complete = false

                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
                }

                override fun read(bytes: ByteArray, start: Int, length: Int): Int {
                    if (length == 0) return 0
                    if (complete) return -1
                    if (offset == frame.size) {
                        frame.fill(0)
                        val count = source.readInt()
                        if (count !in 0..BLOCK || count > remaining || (count == 0 && remaining != 0L)) {
                            throw IOException("Некорректный зашифрованный блок")
                        }
                        val encoded = ByteArray(count + 16).also(source::readFully)
                        frame = frameCipher(Cipher.DECRYPT_MODE, secret, file, index++,
                            if (count == 0) size else -1).doFinal(encoded)
                        offset = 0
                        remaining -= count
                        if (count == 0) {
                            if (source.read() != -1) throw IOException("Лишние данные в зашифрованном файле")
                            complete = true
                            return -1
                        }
                    }
                    val count = minOf(length, frame.size - offset)
                    frame.copyInto(bytes, start, offset, offset + count)
                    offset += count
                    return count
                }

                override fun close() {
                    frame.fill(0)
                    source.close()
                }
            }
        } catch (error: Throwable) {
            source.close()
            throw error
        }
    }
}
