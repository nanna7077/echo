package com.nannan.echo.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer

object PacketType {
    const val VOICE_AUDIO: Byte = 1
    const val MEDIA_AUDIO: Byte = 2
    const val MEDIA_META: Byte = 3
    const val MEDIA_CMD: Byte = 4
    const val HELLO: Byte = 5
    const val PING: Byte = 6
    const val PONG: Byte = 7
    const val MEDIA_CONFIG: Byte = 8
    const val SHARE_LINK: Byte = 9
    const val VOICE_OPUS: Byte = 10
}

object MediaCommand {
    const val PLAY_PAUSE = "PLAY_PAUSE"
    const val NEXT = "NEXT"
    const val PREV = "PREV"
}

data class MediaMetadata(
    val title: String = "",
    val artist: String = "",
    val appName: String = "",
    val isPlaying: Boolean = false
) {
    fun encode(): ByteArray {
        val joined = listOf(
            title.replace("\n", " ").replace("\t", " "),
            artist.replace("\n", " ").replace("\t", " "),
            appName.replace("\n", " ").replace("\t", " "),
            if (isPlaying) "1" else "0"
        ).joinToString("\t")
        return joined.toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun decode(bytes: ByteArray): MediaMetadata {
            val parts = String(bytes, Charsets.UTF_8).split("\t")
            return MediaMetadata(
                title = parts.getOrElse(0) { "" },
                artist = parts.getOrElse(1) { "" },
                appName = parts.getOrElse(2) { "" },
                isPlaying = parts.getOrElse(3) { "0" } == "1"
            )
        }
    }
}

data class EchoPacket(
    val type: Byte,
    val payload: ByteArray
) {
    fun toDatagramBytes(): ByteArray {
        val buf = ByteBuffer.allocate(5 + payload.size)
        buf.put(type)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    companion object {
        private const val MAX_PACKET_SIZE = 65536

        fun writeStream(out: DataOutputStream, type: Byte, payload: ByteArray) {
            out.writeByte(type.toInt())
            out.writeInt(payload.size)
            if (payload.isNotEmpty()) {
                out.write(payload)
            }
            out.flush()
        }

        fun readStream(input: DataInputStream): EchoPacket {
            val type = input.readByte()
            val len = input.readInt()
            if (len < 0 || len > MAX_PACKET_SIZE) {
                throw EOFException("Invalid packet length: $len")
            }
            val payload = ByteArray(len)
            if (len > 0) {
                input.readFully(payload)
            }
            return EchoPacket(type, payload)
        }

        fun fromDatagramBytes(data: ByteArray, length: Int): EchoPacket? {
            if (length < 5) return null
            val buf = ByteBuffer.wrap(data, 0, length)
            val type = buf.get()
            val len = buf.int
            if (len < 0 || len > length - 5) return null
            val payload = ByteArray(len)
            buf.get(payload)
            return EchoPacket(type, payload)
        }
    }
}
