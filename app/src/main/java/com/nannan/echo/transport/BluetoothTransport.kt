package com.nannan.echo.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import com.nannan.echo.crypto.EchoCrypto
import com.nannan.echo.crypto.SessionCipher
import com.nannan.echo.protocol.EchoPacket
import com.nannan.echo.protocol.PacketType
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothTransport(
    private val context: Context,
    private val callbacks: TransportCallbacks
) : EchoTransport {

    override val kind: TransportKind = TransportKind.BLUETOOTH

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        mgr?.adapter
    }

    private val running = AtomicBoolean(false)
    private val sendExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(32)
    )

    private var serverSocket: BluetoothServerSocket? = null
    private var socket: BluetoothSocket? = null
    private var outStream: DataOutputStream? = null
    @Volatile private var sessionCipher: SessionCipher? = null

    @SuppressLint("MissingPermission")
    fun startHost(silentWait: Boolean = false) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            if (!silentWait) {
                callbacks.onStateChanged(TransportState.Error("Bluetooth is disabled or unavailable"))
            }
            return
        }
        running.set(true)
        if (!silentWait) {
            callbacks.onStateChanged(TransportState.Waiting("Waiting for Bluetooth peer...", kind))
        }

        Thread({
            try {
                // Require paired/authenticated Bluetooth RFCOMM + app-layer E2EE
                val srv = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, ECHO_UUID)
                serverSocket = srv
                val client = srv.accept()
                srv.close()
                serverSocket = null
                if (running.get()) {
                    handleConnectedSocket(client, client.remoteDevice?.name ?: "BT Peer")
                } else {
                    client.close()
                }
            } catch (e: Exception) {
                if (running.get() && !silentWait) {
                    callbacks.onStateChanged(TransportState.Error("BT Host failed: ${e.message}"))
                }
            }
        }, "Echo-BT-Accept").start()
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            callbacks.onStateChanged(TransportState.Error("Bluetooth is disabled"))
            return
        }
        running.set(true)
        val label = device.name ?: device.address
        callbacks.onStateChanged(TransportState.Connecting("Connecting to $label...", kind))

        Thread({
            var lastErr: Exception? = null
            for (attempt in 1..3) {
                if (!running.get()) break
                try {
                    try {
                        adapter.cancelDiscovery()
                    } catch (_: SecurityException) {
                    }
                    val sock = try {
                        device.createRfcommSocketToServiceRecord(ECHO_UUID).also { s ->
                            try {
                                s.connect()
                            } catch (e: Exception) {
                                try { s.close() } catch (_: Exception) {}
                                throw e
                            }
                        }
                    } catch (_: Exception) {
                        device.createInsecureRfcommSocketToServiceRecord(ECHO_UUID).also { s ->
                            try {
                                s.connect()
                            } catch (e: Exception) {
                                try { s.close() } catch (_: Exception) {}
                                throw e
                            }
                        }
                    }
                    if (running.get()) {
                        handleConnectedSocket(sock, label)
                        return@Thread
                    } else {
                        sock.close()
                        return@Thread
                    }
                } catch (e: Exception) {
                    lastErr = e
                    if (attempt < 3 && running.get()) {
                        try { Thread.sleep(700) } catch (_: InterruptedException) { break }
                    }
                }
            }
            if (running.get()) {
                callbacks.onStateChanged(
                    TransportState.Error("BT Connect failed (open Echo on other device): ${lastErr?.message}")
                )
            }
        }, "Echo-BT-Connect").start()
    }

    private fun handleConnectedSocket(sock: BluetoothSocket, peerName: String) {
        socket = sock
        val out = DataOutputStream(BufferedOutputStream(sock.outputStream, 16384))
        val inStream = DataInputStream(BufferedInputStream(sock.inputStream, 16384))

        try {
            // Ephemeral ECDH P-256 handshake for E2EE over Bluetooth RFCOMM
            val ecKeyPair = EchoCrypto.generateEcKeyPair()
            val myPub = ecKeyPair.public.encoded
            out.writeInt(myPub.size)
            out.write(myPub)
            out.flush()

            val peerPubLen = inStream.readInt()
            if (peerPubLen <= 0 || peerPubLen > 1024) {
                close()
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
                callbacks.onStateChanged(TransportState.Error("BT disconnected"))
            }
        } finally {
            close()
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
        private const val SERVICE_NAME = "EchoAudioLink"
        val ECHO_UUID: UUID = UUID.fromString("8a4f2c10-6b2e-4f9a-9c3d-1e7b5a0d3f88")

        @SuppressLint("MissingPermission")
        fun getPairedDevices(context: Context): List<BluetoothDevice> {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = mgr?.adapter ?: return emptyList()
            if (!adapter.isEnabled) return emptyList()
            return adapter.bondedDevices?.toList().orEmpty()
        }
    }
}
