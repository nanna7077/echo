package com.nannan.echo.audio

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class OpusCodecTest {

    @Test
    fun encodeAndDecodePreservesVoiceSignal() {
        val codec = OpusCodec()
        val sampleRate = EchoAudioEngine.VOICE_SAMPLE_RATE
        val samples = EchoAudioEngine.VOICE_FRAME_BYTES / 2
        val pcm = ByteArray(samples * 2)

        var decodedRms = 0.0
        for (frame in 0 until 6) {
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until samples) {
                val t = (frame * samples + i).toDouble() / sampleRate
                val s = (sin(2.0 * PI * 440.0 * t) * 8000.0).toInt().toShort()
                bb.putShort(i * 2, s)
            }
            val encoded = codec.encode(pcm, pcm.size)
            assertNotNull("Opus encode returned null", encoded)
            assertTrue("Opus packet too large: ${encoded!!.size}", encoded.size < 256)

            val decoded = codec.decode(encoded)
            assertNotNull("Opus decode returned null", decoded)

            val decBb = ByteBuffer.wrap(decoded!!).order(ByteOrder.LITTLE_ENDIAN)
            var sumSq = 0.0
            for (i in 0 until samples) {
                val v = decBb.getShort(i * 2).toDouble()
                sumSq += v * v
            }
            decodedRms = sqrt(sumSq / samples)
        }
        assertTrue("Decoded RMS too low: $decodedRms", decodedRms > 4000.0)
    }
}
