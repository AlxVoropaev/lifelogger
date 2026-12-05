package com.lifelogger.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.UUID

internal object WatchAudioProtocol {
    const val MP3_PATH = "/lifelogger/watch-audio/v2"
    const val MP3_PHONE_CAPABILITY = "lifelogger_phone_watch_audio_v2"
    const val PATH = "/lifelogger/watch-audio/v1"
    const val PHONE_CAPABILITY = "lifelogger_phone_watch_audio_v1"
    const val MAX_BYTES = 128L * 1024 * 1024
    const val READY = 2
    const val COMMITTED = 1
    private const val COMPLETE = 0x4c49464541554431L

    data class Header(val id: UUID, val recordedAt: Long, val size: Long) {
        init {
            require(recordedAt > 0 && size in 1..MAX_BYTES) { "Invalid recording metadata" }
        }
    }

    fun readHeader(input: DataInputStream): Header = Header(
        UUID(input.readLong(), input.readLong()), input.readLong(), input.readLong()
    )

    fun write(output: DataOutputStream, header: Header, audio: InputStream) {
        output.writeLong(header.id.mostSignificantBits)
        output.writeLong(header.id.leastSignificantBits)
        output.writeLong(header.recordedAt)
        output.writeLong(header.size)
        val buffer = ByteArray(64 * 1024)
        var remaining = header.size
        while (remaining > 0) {
            val count = audio.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("Incomplete recording")
            output.write(buffer, 0, count)
            remaining -= count
        }
        // Reading to EOF also makes the local decryptor verify the authentication tag.
        if (audio.read() != -1) throw IOException("Recording size changed")
        output.writeLong(COMPLETE)
        output.flush()
    }

    // Validate the trailer before returning the final block to the caller for durable staging.
    fun payload(input: DataInputStream, size: Long): InputStream = object : InputStream() {
        private var remaining = size

        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val count = input.read(buffer, offset, minOf(remaining, length.toLong()).toInt())
            if (count < 0) throw EOFException("Incomplete recording transfer")
            remaining -= count
            if (remaining == 0L && input.readLong() != COMPLETE) {
                throw IOException("Missing recording trailer")
            }
            return count
        }
    }
}
