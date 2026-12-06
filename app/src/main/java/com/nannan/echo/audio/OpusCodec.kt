package com.nannan.echo.audio

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Concentus-based Opus encoder/decoder for 48 kHz mono 20 ms voice frames (960 samples).
 */
class OpusCodec(
    private val sampleRate: Int = EchoAudioEngine.VOICE_SAMPLE_RATE,
    private val channels: Int = 1,
    private val frameSamples: Int = EchoAudioEngine.VOICE_FRAME_BYTES / 2
) {
    private val encoderLock = Any()
    private val decoderLock = Any()

    private var encoder: OpusEncoder? = null
    private var decoder: OpusDecoder? = null

    private val encInShorts = ShortArray(frameSamples * channels)
    private val encOutBuf = ByteArray(MAX_OPUS_PACKET_BYTES)

    private val decOutShorts = ShortArray(frameSamples * channels)

    val isAvailable: Boolean
        get() = ensureInit()

    private fun ensureInit(): Boolean {
        if (encoder != null && decoder != null) return true
        return try {
            synchronized(encoderLock) {
                if (encoder == null) {
                    encoder = OpusEncoder(sampleRate, channels, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                        bitrate = 32000
                        complexity = 4
                        signalType = OpusSignal.OPUS_SIGNAL_VOICE
                    }
                }
            }
            synchronized(decoderLock) {
                if (decoder == null) {
                    decoder = OpusDecoder(sampleRate, channels)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun encode(pcmBytes: ByteArray, length: Int): ByteArray? {
        if (length != frameSamples * channels * 2) return null
        if (!ensureInit()) return null
        val enc = encoder ?: return null

        synchronized(encoderLock) {
            val bb = ByteBuffer.wrap(pcmBytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frameSamples * channels) {
                encInShorts[i] = bb.getShort(i * 2)
            }
            val encodedLen = enc.encode(encInShorts, 0, frameSamples, encOutBuf, 0, encOutBuf.size)
            if (encodedLen <= 0) return null
            return encOutBuf.copyOf(encodedLen)
        }
    }

    fun decode(opusBytes: ByteArray): ByteArray? {
        if (opusBytes.isEmpty()) return null
        if (!ensureInit()) return null
        val dec = decoder ?: return null

        synchronized(decoderLock) {
            val decodedSamples = dec.decode(opusBytes, 0, opusBytes.size, decOutShorts, 0, frameSamples, false)
            if (decodedSamples <= 0) return null
            val outBytes = ByteArray(decodedSamples * channels * 2)
            val bb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until decodedSamples * channels) {
                bb.putShort(i * 2, decOutShorts[i])
            }
            return outBytes
        }
    }

    fun reset() {
        synchronized(encoderLock) {
            try { encoder?.resetState() } catch (_: Exception) {}
        }
        synchronized(decoderLock) {
            try { decoder?.resetState() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val MAX_OPUS_PACKET_BYTES = 512
    }
}
