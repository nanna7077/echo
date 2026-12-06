package com.nannan.echo.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.nannan.echo.crypto.EchoCrypto
import com.nannan.echo.crypto.SessionCipher
import com.nannan.echo.protocol.EchoPacket
import com.nannan.echo.protocol.PacketType
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TcpLanTransport(
    private val context: Context,
    private val callbacks: TransportCallbacks
) : EchoTransport {

    override val kind: TransportKind = TransportKind.WIFI_LAN

    private val running = AtomicBoolean(false)
    private val sendExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(32)
    )

    private var serverSocket: ServerSocket? = null
    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null
    @Volatile private var sessionCipher: SessionCipher? = null

    private val nsdManager by lazy {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun startHost(port: Int = DEFAULT_PORT) {
        running.set(true)
        val localIp = getLocalIpAddress() ?: "0.0.0.0"
        callbacks.onStateChanged(
            TransportState.Waiting("Hosting on $localIp:$port", kind)
        )

        Thread({
            try {
                val srv = ServerSocket(port)
                serverSocket = srv
                registerNsdService(srv.localPort)
                val client = srv.accept()
                unregisterNsd()
                srv.close()
                serverSocket = null
                if (running.get()) {
                    handleConnectedSocket(
                        client,
                        client.inetAddress.hostAddress ?: "LAN Peer"
                    )
                } else {
                    client.close()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    callbacks.onStateChanged(TransportState.Error("LAN Host failed: ${e.message}"))
                }
            }
        }, "Echo-LAN-Accept").start()
    }

    fun connect(host: String, port: Int = DEFAULT_PORT) {
        running.set(true)
        callbacks.onStateChanged(TransportState.Connecting("Connecting to $host:$port...", kind))

        Thread({
            try {
                val sock = Socket(host, port)
                sock.tcpNoDelay = true
                if (running.get()) {
                    handleConnectedSocket(sock, host)
                } else {
                    sock.close()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    callbacks.onStateChanged(TransportState.Error("LAN Connect failed: ${e.message}"))
                }
            }
        }, "Echo-LAN-Connect").start()
    }

    private fun handleConnectedSocket(sock: Socket, peerName: String) {
        socket = sock
        sock.tcpNoDelay = true
        val out = DataOutputStream(BufferedOutputStream(sock.outputStream, 16384))
        val inStream = DataInputStream(BufferedInputStream(sock.inputStream, 16384))

        try {
            // Ephemeral ECDH P-256 handshake for E2EE over Wi-Fi/LAN
            val ecKeyPair = EchoCrypto.generateEcKeyPair()
            val myPub = ecKeyPair.public.encoded
            out.writeInt(myPub.size)
            out.write(myPub)
            out.flush()

            val peerPubLen = inStream.readInt()
            if (peerPubLen <= 0 || peerPubLen > 1024) {
                return
            }
            val peerPub = ByteArray(peerPubLen)
            inStream.readFully(peerPub)
            val transcript = EchoCrypto.deriveTranscript(myPub, peerPub)
            val key = EchoCrypto.deriveSharedAesKey(ecKeyPair, peerPub, transcript)
            val cipher = SessionCipher(key)
            sessionCipher = cipher
            outStream = out

            val safetyCode = EchoCrypto.safetyFingerprint(key)
            callbacks.onStateChanged(TransportState.Connected(peerName, kind, safetyCode))
            send(PacketType.HELLO, Build.MODEL.toByteArray(Charsets.UTF_8))

            while (running.get()) {
                val len = inStream.readInt()
                if (len <= 0 || len > 65536) break
                val sealed = ByteArray(len)
                inStream.readFully(sealed)
                val plain = cipher.open(sealed) ?: continue
                val packet = EchoPacket.fromDatagramBytes(plain, plain.size) ?: continue
                callbacks.onPacketReceived(packet)
            }
        } catch (e: Exception) {
            if (running.get()) {
                callbacks.onStateChanged(TransportState.Error("LAN disconnected"))
            }
        } finally {
            close()
        }
    }

    private fun registerNsdService(port: Int) {
        val mgr = nsdManager ?: return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "Echo-${Build.MODEL}"
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        try {
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    private fun unregisterNsd() {
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            nsdManager?.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    override fun send(type: Byte, payload: ByteArray) {
        if (!running.get()) return
        val cipher = sessionCipher ?: return
        val isAudio = type == PacketType.VOICE_AUDIO || type == PacketType.VOICE_OPUS || type == PacketType.MEDIA_AUDIO
        if (isAudio && sendExecutor.queue.size >= 16) return
        try {
            sendExecutor.execute {
                val out = outStream ?: return@execute
                try {
                    val plain = EchoPacket(type, payload).toDatagramBytes()
                    val encrypted = cipher.seal(plain)
                    out.writeInt(encrypted.size)
                    out.write(encrypted)
                    out.flush()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun close() {
        running.set(false)
        sessionCipher = null
        unregisterNsd()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        socket = null
        outStream = null
        sendExecutor.shutdownNow()
    }

    companion object {
        const val DEFAULT_PORT = 47890
        const val SERVICE_TYPE = "_echo._tcp."

        fun getLocalIpAddress(): String? {
            return try {
                NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { iface ->
                    iface.inetAddresses.toList()
                }?.firstOrNull { addr ->
                    !addr.isLoopbackAddress && addr is Inet4Address
                }?.hostAddress
            } catch (_: Exception) {
                null
            }
        }
    }
}
