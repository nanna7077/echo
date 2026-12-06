package com.nannan.echo.transport

import com.nannan.echo.protocol.EchoPacket

enum class TransportKind {
    NONE,
    BLUETOOTH,
    WIFI_LAN,
    MOBILE_DATA
}

sealed class TransportState {
    data object Disconnected : TransportState()
    data class Waiting(val message: String, val kind: TransportKind) : TransportState()
    data class Connecting(val message: String, val kind: TransportKind) : TransportState()
    data class Connected(
        val peerName: String,
        val kind: TransportKind,
        val safetyCode: String = ""
    ) : TransportState()
    data class Error(val message: String) : TransportState()
}

interface EchoTransport {
    val kind: TransportKind
    fun send(type: Byte, payload: ByteArray)
    fun close()
}

interface TransportCallbacks {
    fun onStateChanged(state: TransportState)
    fun onPacketReceived(packet: EchoPacket)
}
