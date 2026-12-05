package com.lifelogger.storage

import de.sciss.jump3r.mp3.*
import java.io.OutputStream
import java.nio.ShortBuffer

/** The streaming LAME core works on Android without the Java Sound wrapper. */
internal class Mp3Encoder(sampleRate: Int, private val channels: Int, private val output: OutputStream) : AutoCloseable {
    private val lame = Lame()
    private val flags: LameGlobalFlags
    private val left = IntArray(4096)
    private val right = IntArray(left.size)
    private val encoded = ByteArray(16 * 1024)
    private var hasSamples = false

    init {
        require(channels in 1..2) { "Поддерживается моно и стерео" }
        val gain = GainAnalysis()
        val bits = BitStream()
        val presets = Presets()
        val quantizer = Quantize()
        val quantizeParameters = QuantizePVT()
        val tag = VBRTag()
        val version = Version()
        val id3 = ID3Tag()
        val reservoir = Reservoir()
        val takehiro = Takehiro()
        // MP3 decoding and replay gain analysis are disabled for this streaming encoder.
        lame.setModules(gain, bits, presets, quantizeParameters, quantizer, tag, version, id3, null)
        bits.setModules(gain, null, version, tag)
        id3.setModules(bits, version)
        presets.setModules(lame)
        quantizer.setModules(bits, reservoir, quantizeParameters, takehiro)
        quantizeParameters.setModules(takehiro, reservoir, lame.enc.psy)
        reservoir.setModules(bits)
        takehiro.setModules(quantizeParameters)
        tag.setModules(lame, bits, version)
        flags = lame.lame_init().apply {
            num_channels = channels
            in_samplerate = sampleRate
            mode = if (channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
            brate = if (channels == 1) 48 else 96
            quality = 3
            bWriteVbrTag = false
            write_id3tag_automatic = false
        }
        check(lame.lame_init_params(flags) == 0) { "Не удалось настроить MP3-кодировщик" }
    }

    fun write(samples: ShortBuffer) {
        require(samples.remaining() % channels == 0) { "Неполный аудиокадр" }
        while (samples.hasRemaining()) {
            val count = minOf(left.size, samples.remaining() / channels)
            repeat(count) { index ->
                left[index] = samples.get().toInt() shl 16
                if (channels == 2) right[index] = samples.get().toInt() shl 16
            }
            emit(lame.lame_encode_buffer_int(flags, left, right, count, encoded, 0, encoded.size))
            hasSamples = true
        }
    }

    fun finish() {
        check(hasSamples) { "Аудиозапись пуста" }
        emit(lame.lame_encode_flush(flags, encoded, 0, encoded.size))
    }

    private fun emit(count: Int) {
        check(count >= 0) { "Ошибка кодирования MP3 ($count)" }
        output.write(encoded, 0, count)
    }

    override fun close() {
        lame.lame_close(flags)
        left.fill(0)
        right.fill(0)
        encoded.fill(0)
    }

    companion object {
        const val MIME = "audio/mpeg"
        fun filename(name: String) = name.substringBeforeLast('.', name).take(251) + ".mp3"
    }
}
