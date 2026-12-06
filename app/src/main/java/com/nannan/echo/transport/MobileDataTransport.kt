package com.nannan.echo.transport

import android.os.Build
import android.util.Base64
import com.nannan.echo.crypto.EchoCrypto
import com.nannan.echo.crypto.SessionCipher
import com.nannan.echo.protocol.EchoPacket
import com.nannan.echo.protocol.PacketType
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Connects two phones over Mobile Data / Internet with full E2EE:
 * 1. STUN (stun.l.google.com:19302) for public UDP endpoint discovery.
 * 2. TLS-encrypted MQTT (port 8883) with hashed room topic & AES-256-GCM encrypted signaling
 *    (no plaintext room code, device name, or IP addresses exposed to the broker).
 * 3. Ephemeral ECDH (P-256) key exchange + AES-256-GCM encrypted & authenticated UDP stream.
 */
class MobileDataTransport(
    private val callbacks: TransportCallbacks
) : EchoTransport {

    override val kind: TransportKind = TransportKind.MOBILE_DATA

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val sendExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(32)
    )

    private var udpSocket: DatagramSocket? = null
    private var peerAddress: InetSocketAddress? = null
    private var mqttSocket: Socket? = null
    @Volatile private var relayOut: DataOutputStream? = null
    @Volatile private var relayPublishTopic: String? = null
    @Volatile private var sessionCipher: SessionCipher? = null

    fun joinRoom(roomCode: String) {
        val cleanRoom = roomCode.trim().lowercase()
        if (cleanRoom.isEmpty()) {
            callbacks.onStateChanged(TransportState.Error("Enter a room code"))
            return
        }
        running.set(true)
        connected.set(false)
        callbacks.onStateChanged(TransportState.Waiting("Room $cleanRoom: discovering endpoint...", kind))

        Thread({
            try {
                val sock = DatagramSocket()
                sock.soTimeout = 500
                udpSocket = sock

                val ecKeyPair = EchoCrypto.generateEcKeyPair()
                val pubKeyB64 = Base64.encodeToString(ecKeyPair.public.encoded, Base64.NO_WRAP)
                val senderId = EchoCrypto.toHex(ByteArray(8).also { SecureRandom().nextBytes(it) })

                val publicEndpoint = queryStun(sock)
                val localIp = TcpLanTransport.getLocalIpAddress() ?: "0.0.0.0"
                val plainEndpoint = "$senderId|${publicEndpoint?.first ?: localIp}|${publicEndpoint?.second ?: sock.localPort}|$localIp|${sock.localPort}|$pubKeyB64"

                val sigKey = EchoCrypto.deriveAesKey("echo-sig-v1", cleanRoom.toByteArray(Charsets.UTF_8))
                val topicHash = EchoCrypto.toHex(
                    EchoCrypto.sha256("echo-topic-v1:".toByteArray(Charsets.UTF_8), cleanRoom.toByteArray(Charsets.UTF_8)),
                    16
                )

                callbacks.onStateChanged(
                    TransportState.Waiting("Room $cleanRoom: waiting for peer...", kind)
                )

                val peerInfo = exchangeViaTlsMqtt(topicHash, sigKey, senderId, plainEndpoint)
                if (!running.get()) return@Thread

                if (peerInfo == null || peerInfo.candidates.isEmpty()) {
                    callbacks.onStateChanged(TransportState.Error("Room $cleanRoom timed out"))
                    close()
                    return@Thread
                }

                val roomSalt = cleanRoom.toByteArray(Charsets.UTF_8)
                val transcript = EchoCrypto.deriveTranscript(
                    ecKeyPair.public.encoded,
                    peerInfo.peerPubKey,
                    roomSalt
                )
                val derivedKey = EchoCrypto.deriveSharedAesKey(ecKeyPair, peerInfo.peerPubKey, transcript)
                val cipher = SessionCipher(derivedKey)
                sessionCipher = cipher
                val safetyCode = EchoCrypto.safetyFingerprint(derivedKey)

                callbacks.onStateChanged(
                    TransportState.Connecting("Room: punching encrypted UDP...", kind)
                )

                val punched = punchEncryptedUdp(sock, peerInfo.candidates, cipher)
                if (!running.get()) return@Thread

                if (punched != null) {
                    peerAddress = punched
                    connected.set(true)
                    callbacks.onStateChanged(TransportState.Connected("Encrypted Peer", kind, safetyCode))
                    send(PacketType.HELLO, Build.MODEL.toByteArray(Charsets.UTF_8))

                    receiveLoop(sock, cipher)
                } else {
                    try { sock.close() } catch (_: Exception) {}
                    udpSocket = null
                    callbacks.onStateChanged(
                        TransportState.Connecting("NAT strict — switching to E2EE relay...", kind)
                    )
                    runEncryptedRelay(derivedKey, cipher, senderId, peerInfo.peerSenderId, safetyCode)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    callbacks.onStateChanged(TransportState.Error("Room error: ${e.message}"))
                    close()
                }
            }
        }, "Echo-MobileData").start()
    }

    private data class PeerSignalingInfo(
        val peerSenderId: String,
        val candidates: List<InetSocketAddress>,
        val peerPubKey: ByteArray
    )

    private fun queryStun(sock: DatagramSocket): Pair<String, Int>? {
        return try {
            val stunAddr = InetAddress.getAllByName("stun.l.google.com")
                .firstOrNull { it is Inet4Address } ?: InetAddress.getByName("stun.l.google.com")
            val txId = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val req = ByteBuffer.allocate(20).apply {
                putShort(0x0001)
                putShort(0x0000)
                putInt(0x2112A442)
                put(txId)
            }.array()

            sock.send(DatagramPacket(req, req.size, stunAddr, 19302))
            val respBuf = ByteArray(512)
            val resp = DatagramPacket(respBuf, respBuf.size)
            sock.receive(resp)

            parseStunXorMappedAddress(respBuf, resp.length)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseStunXorMappedAddress(buf: ByteArray, len: Int): Pair<String, Int>? {
        if (len < 20) return null
        val bb = ByteBuffer.wrap(buf, 0, len)
        bb.position(20)
        while (bb.remaining() >= 4) {
            val attrType = bb.short.toInt() and 0xFFFF
            val attrLen = bb.short.toInt() and 0xFFFF
            if (bb.remaining() < attrLen) break
            if (attrType == 0x0020 && attrLen >= 8) {
                bb.get()
                val family = bb.get().toInt() and 0xFF
                val xPort = bb.short.toInt() and 0xFFFF
                val port = xPort xor 0x2112
                if (family == 0x01) {
                    val xIp = bb.int
                    val ipInt = xIp xor 0x2112A442
                    val ip = "${(ipInt ushr 24) and 0xFF}.${(ipInt ushr 16) and 0xFF}.${(ipInt ushr 8) and 0xFF}.${ipInt and 0xFF}"
                    return ip to port
                }
            } else {
                bb.position(bb.position() + attrLen)
            }
            val pad = (4 - (attrLen % 4)) % 4
            if (bb.remaining() >= pad) bb.position(bb.position() + pad)
        }
        return null
    }

    private fun connectTlsMqttBroker(): Socket {
        val brokers = listOf("broker.hivemq.com", "broker.emqx.io")
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var lastErr: Exception? = null

        for (host in brokers) {
            val addrs = try {
                InetAddress.getAllByName(host).sortedBy { if (it is Inet4Address) 0 else 1 }
            } catch (e: Exception) {
                lastErr = e
                continue
            }
            for (addr in addrs) {
                val raw = Socket()
                try {
                    raw.connect(InetSocketAddress(addr, 8883), 4000)
                    val tls = sslFactory.createSocket(raw, host, 8883, true) as SSLSocket
                    tls.sslParameters = SSLParameters().apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                    }
                    tls.startHandshake()
                    return tls
                } catch (e: Exception) {
                    lastErr = e
                    try { raw.close() } catch (_: Exception) {}
                }
            }
        }
        throw lastErr ?: IllegalStateException("No TLS MQTT broker reachable")
    }

    private fun exchangeViaTlsMqtt(
        topicHash: String,
        sigKey: SecretKey,
        mySenderId: String,
        plainEndpoint: String
    ): PeerSignalingInfo? {
        val topic = "echo/v1/$topicHash"
        val clientId = "e-${EchoCrypto.toHex(ByteArray(6).also { SecureRandom().nextBytes(it) })}"
        val sock = connectTlsMqttBroker()
        sock.soTimeout = 6000
        mqttSocket = sock

        val out = DataOutputStream(sock.outputStream)
        val input = DataInputStream(sock.inputStream)

        out.write(buildMqttConnect(clientId))
        out.flush()
        readMqttPacket(input) // CONNACK

        sock.soTimeout = 1000
        out.write(buildMqttSubscribe(1, topic))
        out.flush()

        var result: PeerSignalingInfo? = null
        val start = System.currentTimeMillis()
        var lastPublish = 0L

        while (running.get() && System.currentTimeMillis() - start < 120_000) {
            val now = System.currentTimeMillis()
            if (now - lastPublish > 2000) {
                val sealed = Base64.encodeToString(
                    EchoCrypto.encryptAesGcm(sigKey, plainEndpoint.toByteArray(Charsets.UTF_8)),
                    Base64.NO_WRAP
                )
                out.write(buildMqttPublish(topic, sealed))
                out.flush()
                lastPublish = now
            }

            try {
                val b64 = readMqttPublishPayload(input) ?: continue
                val cipherBytes = try {
                    Base64.decode(b64, Base64.NO_WRAP)
                } catch (_: Exception) {
                    continue
                }
                val plainBytes = EchoCrypto.decryptAesGcm(sigKey, cipherBytes) ?: continue
                val msg = String(plainBytes, Charsets.UTF_8)
                val parts = msg.split("|")
                if (parts.size >= 6) {
                    val senderId = parts[0]
                    if (senderId == mySenderId) continue
                    val pubIp = parts[1]
                    val pubPort = parts[2].toIntOrNull() ?: 0
                    val locIp = parts[3]
                    val locPort = parts[4].toIntOrNull() ?: 0
                    val peerPubKey = try {
                        Base64.decode(parts[5], Base64.NO_WRAP)
                    } catch (_: Exception) {
                        continue
                    }

                    val candidates = mutableListOf<InetSocketAddress>()
                    if (pubPort > 0) candidates.add(InetSocketAddress(pubIp, pubPort))
                    if (locPort > 0 && locIp != pubIp) {
                        candidates.add(InetSocketAddress(locIp, locPort))
                    }
                    if (candidates.isNotEmpty()) {
                        val sealed = Base64.encodeToString(
                            EchoCrypto.encryptAesGcm(sigKey, plainEndpoint.toByteArray(Charsets.UTF_8)),
                            Base64.NO_WRAP
                        )
                        out.write(buildMqttPublish(topic, sealed))
                        out.flush()
                        result = PeerSignalingInfo(senderId, candidates, peerPubKey)
                        break
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
            }
        }

        try { sock.close() } catch (_: Exception) {}
        mqttSocket = null
        return result
    }

    private fun punchEncryptedUdp(
        sock: DatagramSocket,
        candidates: List<InetSocketAddress>,
        cipher: SessionCipher
    ): InetSocketAddress? {
        val pingEncrypted = cipher.seal(
            EchoPacket(PacketType.PING, ByteArray(0)).toDatagramBytes()
        )
        val buf = ByteArray(2048)
        val start = System.currentTimeMillis()
        var confirmedRemote: InetSocketAddress? = null
        var sawPeerPing = false

        while (running.get() && System.currentTimeMillis() - start < 8000) {
            for (addr in candidates) {
                try {
                    sock.send(DatagramPacket(pingEncrypted, pingEncrypted.size, addr))
                } catch (_: Exception) {
                }
            }
            try {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val sealed = pkt.data.copyOf(pkt.length)
                val plain = cipher.open(sealed) ?: continue
                val parsed = EchoPacket.fromDatagramBytes(plain, plain.size) ?: continue
                val remote = InetSocketAddress(pkt.address, pkt.port)
                if (parsed.type == PacketType.PING) {
                    sawPeerPing = true
                    confirmedRemote = remote
                    repeat(3) {
                        val pongEncrypted = cipher.seal(
                            EchoPacket(PacketType.PONG, ByteArray(0)).toDatagramBytes()
                        )
                        sock.send(DatagramPacket(pongEncrypted, pongEncrypted.size, remote))
                    }
                } else if (parsed.type == PacketType.PONG) {
                    val pongEncrypted = cipher.seal(
                        EchoPacket(PacketType.PONG, ByteArray(0)).toDatagramBytes()
                    )
                    sock.send(DatagramPacket(pongEncrypted, pongEncrypted.size, remote))
                    return remote
                }
            } catch (_: java.net.SocketTimeoutException) {
                if (sawPeerPing && confirmedRemote != null) {
                    return confirmedRemote
                }
            }
        }
        return confirmedRemote
    }

    private fun receiveLoop(sock: DatagramSocket, cipher: SessionCipher) {
        val buf = ByteArray(65536)
        sock.soTimeout = 0
        while (running.get()) {
            val pkt = DatagramPacket(buf, buf.size)
            sock.receive(pkt)
            val sealed = pkt.data.copyOf(pkt.length)
            val plain = cipher.open(sealed) ?: continue
            val parsed = EchoPacket.fromDatagramBytes(plain, plain.size) ?: continue
            callbacks.onPacketReceived(parsed)
        }
    }

    private fun runEncryptedRelay(
        key: SecretKey,
        cipher: SessionCipher,
        mySenderId: String,
        peerSenderId: String,
        safetyCode: String
    ) {
        val relayId = EchoCrypto.toHex(
            EchoCrypto.sha256("echo-relay-v1".toByteArray(Charsets.UTF_8), key.encoded),
            16
        )
        val pubTopic = "echo/v1/r/$relayId/$mySenderId"
        val subTopic = "echo/v1/r/$relayId/$peerSenderId"

        val sock = connectTlsMqttBroker()
        sock.soTimeout = 6000
        mqttSocket = sock

        val out = DataOutputStream(sock.outputStream)
        val input = DataInputStream(sock.inputStream)
        val clientId = "er-${EchoCrypto.toHex(ByteArray(6).also { SecureRandom().nextBytes(it) })}"

        out.write(buildMqttConnect(clientId))
        out.flush()
        readMqttPacket(input) // CONNACK

        sock.soTimeout = 25000
        out.write(buildMqttSubscribe(1, subTopic))
        out.flush()

        relayOut = out
        relayPublishTopic = pubTopic
        connected.set(true)
        callbacks.onStateChanged(TransportState.Connected("Encrypted Relay", kind, safetyCode))
        send(PacketType.HELLO, Build.MODEL.toByteArray(Charsets.UTF_8))

        while (running.get()) {
            try {
                val (header, body) = readMqttPacket(input)
                if ((header and 0xF0) == 0x30 && body.size >= 2) {
                    val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                    val offset = 2 + topicLen
                    if (offset < body.size) {
                        val sealed = body.copyOfRange(offset, body.size)
                        val plain = cipher.open(sealed) ?: continue
                        val parsed = EchoPacket.fromDatagramBytes(plain, plain.size) ?: continue
                        callbacks.onPacketReceived(parsed)
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                // Keep TLS MQTT connection alive during silence
                try {
                    sendExecutor.execute {
                        try {
                            out.write(byteArrayOf(0xC0.toByte(), 0x00)) // PINGREQ
                            out.flush()
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun send(type: Byte, payload: ByteArray) {
        if (!running.get() || !connected.get()) return
        val cipher = sessionCipher ?: return
        val isAudio = type == PacketType.VOICE_AUDIO || type == PacketType.VOICE_OPUS
        if (isAudio && sendExecutor.queue.size >= 16) return
        val addr = peerAddress
        val sock = udpSocket
        val rOut = relayOut
        val rTopic = relayPublishTopic
        if ((addr == null || sock == null) && (rOut == null || rTopic == null)) return

        try {
            sendExecutor.execute {
                try {
                    val plain = EchoPacket(type, payload).toDatagramBytes()
                    val encrypted = cipher.seal(plain)
                    if (addr != null && sock != null) {
                        sock.send(DatagramPacket(encrypted, encrypted.size, addr))
                    } else if (rOut != null && rTopic != null) {
                        rOut.write(buildMqttPublishBytes(rTopic, encrypted))
                        rOut.flush()
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun close() {
        running.set(false)
        connected.set(false)
        sessionCipher = null
        relayOut = null
        relayPublishTopic = null
        try { mqttSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        mqttSocket = null
        udpSocket = null
        sendExecutor.shutdownNow()
    }

    // --- Minimal MQTT 3.1.1 helpers ---

    private fun writeUtf8(out: DataOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        out.writeShort(b.size)
        out.write(b)
    }

    private fun wrapMqttPacket(headerByte: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(headerByte)
        var x = body.size
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun buildMqttConnect(clientId: String): ByteArray {
        val body = ByteArrayOutputStream()
        val d = DataOutputStream(body)
        writeUtf8(d, "MQTT")
        d.writeByte(4)
        d.writeByte(0x02)
        d.writeShort(60)
        writeUtf8(d, clientId)
        return wrapMqttPacket(0x10, body.toByteArray())
    }

    private fun buildMqttSubscribe(packetId: Int, topic: String): ByteArray {
        val body = ByteArrayOutputStream()
        val d = DataOutputStream(body)
        d.writeShort(packetId)
        writeUtf8(d, topic)
        d.writeByte(0)
        return wrapMqttPacket(0x82, body.toByteArray())
    }

    private fun buildMqttPublish(topic: String, message: String): ByteArray {
        return buildMqttPublishBytes(topic, message.toByteArray(Charsets.UTF_8))
    }

    private fun buildMqttPublishBytes(topic: String, payload: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        val d = DataOutputStream(body)
        writeUtf8(d, topic)
        d.write(payload)
        return wrapMqttPacket(0x30, body.toByteArray())
    }

    private fun readRemainingLength(input: DataInputStream): Int {
        var multiplier = 1
        var value = 0
        var count = 0
        var encodedByte: Int
        do {
            if (count >= 4) throw java.io.IOException("Malformed MQTT remaining length")
            encodedByte = input.readUnsignedByte()
            value += (encodedByte and 127) * multiplier
            multiplier *= 128
            count++
        } while ((encodedByte and 128) != 0)
        return value
    }

    private fun readMqttPacket(input: DataInputStream): Pair<Int, ByteArray> {
        val header = input.readUnsignedByte()
        val len = readRemainingLength(input)
        if (len < 0 || len > 131072) {
            throw java.io.IOException("MQTT packet too large: $len")
        }
        val payload = ByteArray(len)
        input.readFully(payload)
        return header to payload
    }

    private fun readMqttPublishPayload(input: DataInputStream): String? {
        val (header, body) = readMqttPacket(input)
        if ((header and 0xF0) != 0x30 || body.size < 2) return null
        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        if (2 + topicLen > body.size) return null
        return String(body, 2 + topicLen, body.size - 2 - topicLen, Charsets.UTF_8)
    }
}
