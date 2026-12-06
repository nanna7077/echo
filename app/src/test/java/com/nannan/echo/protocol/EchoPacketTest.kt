package com.nannan.echo.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class EchoPacketTest {

    @Test
    fun datagramRoundTrip() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val bytes = EchoPacket(PacketType.VOICE_OPUS, payload).toDatagramBytes()
        val parsed = EchoPacket.fromDatagramBytes(bytes, bytes.size)
        assertNotNull(parsed)
        assertEquals(PacketType.VOICE_OPUS, parsed!!.type)
        assertArrayEquals(payload, parsed.payload)
    }

    @Test
    fun datagramRejectsTruncatedOrInvalidLength() {
        assertNull(EchoPacket.fromDatagramBytes(byteArrayOf(1, 0, 0), 3))
        val bad = byteArrayOf(1, 0, 0, 1, 0, 42) // claims 256 bytes, only 1 byte present
        assertNull(EchoPacket.fromDatagramBytes(bad, bad.size))
    }

    @Test
    fun mediaMetadataRoundTripSanitizesDelimiters() {
        val meta = MediaMetadata(
            title = "Song\tTitle",
            artist = "Artist\nName",
            appName = "spotify",
            isPlaying = true
        )
        val decoded = MediaMetadata.decode(meta.encode())
        assertEquals("Song Title", decoded.title)
        assertEquals("Artist Name", decoded.artist)
        assertEquals("spotify", decoded.appName)
        assertEquals(true, decoded.isPlaying)
    }
}
