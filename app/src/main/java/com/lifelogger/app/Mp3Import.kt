package com.lifelogger.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.lifelogger.storage.Mp3Encoder
import java.io.OutputStream
import java.nio.ByteOrder

/** Reads authenticated media by range. The decoded samples exist only in memory. */
internal class Mp3Import(source: MediaDataSource) : AutoCloseable {
    private val extractor = MediaExtractor()
    private val format: MediaFormat

    init {
        try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Аудиодорожка не найдена")
            extractor.selectTrack(track)
            format = extractor.getTrackFormat(track)
        } catch (error: Throwable) {
            extractor.release()
            throw error
        }
    }

    private val mime get() = checkNotNull(format.getString(MediaFormat.KEY_MIME))
    val isMp3 get() = mime == Mp3Encoder.MIME && extractor.sampleSize > 0

    fun encode(output: OutputStream, checkActive: () -> Unit) {
        val codec = MediaCodec.createDecoderByType(mime)
        var encoder: Mp3Encoder? = null
        try {
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (true) {
                checkActive()
                if (!inputEnded) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val input = checkNotNull(codec.getInputBuffer(index))
                        val size = extractor.readSampleData(input, 0)
                        inputEnded = size < 0
                        codec.queueInputBuffer(index, 0, size.coerceAtLeast(0),
                            if (inputEnded) 0 else extractor.sampleTime,
                            if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        if (!inputEnded) extractor.advance()
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if (encoder == null) {
                                val pcm = codec.getOutputFormat(index)
                                require(pcm.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) ==
                                    AudioFormat.ENCODING_PCM_16BIT) { "Формат декодированного аудио не поддерживается" }
                                encoder = Mp3Encoder(pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                    pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT), output)
                            }
                            val buffer = checkNotNull(codec.getOutputBuffer(index))
                            buffer.limit(info.offset + info.size).position(info.offset)
                            encoder.write(buffer.order(ByteOrder.nativeOrder()).asShortBuffer())
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    lastProgress = SystemClock.elapsedRealtime()
                }
                check(SystemClock.elapsedRealtime() - lastProgress < 10_000) { "Не удалось декодировать аудио" }
            }
            checkNotNull(encoder) { "Аудиозапись пуста" }.finish()
        } finally {
            try {
                codec.release()
            } finally {
                encoder?.close()
            }
        }
    }

    override fun close() = extractor.release()
}
