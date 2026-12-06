package com.nannan.echo.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.nannan.echo.MainActivity
import com.nannan.echo.R
import com.nannan.echo.audio.EchoAudioEngine
import com.nannan.echo.media.LocalMediaController
import com.nannan.echo.protocol.EchoPacket
import com.nannan.echo.protocol.MediaCommand
import com.nannan.echo.protocol.MediaMetadata
import com.nannan.echo.protocol.PacketType
import com.nannan.echo.transport.BluetoothTransport
import com.nannan.echo.transport.EchoTransport
import com.nannan.echo.transport.MobileDataTransport
import com.nannan.echo.transport.TcpLanTransport
import com.nannan.echo.transport.TransportCallbacks
import com.nannan.echo.transport.TransportKind
import com.nannan.echo.transport.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

data class EchoUiState(
    val transportState: TransportState = TransportState.Disconnected,
    val micMuted: Boolean = false,
    val useBtHeadsetMic: Boolean = false,
    val voiceVolume: Float = 1.0f,
    val noiseGateRms: Int = EchoAudioEngine.DEFAULT_NOISE_GATE_RMS.toInt(),
    val localSpeaking: Boolean = false,
    val peerSpeaking: Boolean = false,
    val localLevel: Int = 0,
    val peerLevel: Int = 0,
    val loopbackActive: Boolean = false,
    val pingMs: Long? = null,
    val connectedAtMs: Long = 0L,
    val myMedia: MediaMetadata = MediaMetadata(),
    val peerMedia: MediaMetadata = MediaMetadata()
)

class EchoService : Service(), TransportCallbacks {

    inner class LocalBinder : Binder() {
        fun getService(): EchoService = this@EchoService
    }

    private val binder = LocalBinder()
    private val _uiState = MutableStateFlow(EchoUiState())
    val uiState: StateFlow<EchoUiState> = _uiState.asStateFlow()

    private val _incomingLinks = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val incomingLinks: SharedFlow<String> = _incomingLinks.asSharedFlow()

    @Volatile private var transport: EchoTransport? = null
    private val transportGen = AtomicLong(0L)
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var lastReconnectAction: (() -> Unit)? = null
    private var lastReconnectKind: TransportKind = TransportKind.NONE
    @Volatile private var userDisconnected: Boolean = false
    private var reconnectAttempts: Int = 0
    @Volatile private var lastPingNotifUpdateMs: Long = 0L
    @Volatile private var lastSentShareUrl: String? = null
    @Volatile private var lastSentShareTimeMs: Long = 0L

    private lateinit var audioEngine: EchoAudioEngine
    lateinit var localMediaController: LocalMediaController
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        audioEngine = EchoAudioEngine(
            context = this,
            onVoiceEncoded = { isOpus, bytes ->
                val type = if (isOpus) PacketType.VOICE_OPUS else PacketType.VOICE_AUDIO
                transport?.send(type, bytes)
            },
            onLocalLevelChanged = { speaking, level ->
                _uiState.update { it.copy(localSpeaking = speaking, localLevel = level) }
            },
            onPeerLevelChanged = { speaking, level ->
                _uiState.update { it.copy(peerSpeaking = speaking, peerLevel = level) }
            },
            onMicInitFailed = {
                _uiState.update { it.copy(loopbackActive = false, localSpeaking = false, localLevel = 0) }
            }
        )

        localMediaController = LocalMediaController(this) { meta ->
            _uiState.update { it.copy(myMedia = meta) }
            transport?.send(PacketType.MEDIA_META, meta.encode())
            if (_uiState.value.transportState is TransportState.Connected) {
                updateNotification()
            }
        }
        localMediaController.start()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                disconnect()
                stopSelf()
            }
            ACTION_TOGGLE_MIC -> toggleMicMute()
            ACTION_PEER_PLAY_PAUSE -> sendPeerMediaCommand(MediaCommand.PLAY_PAUSE)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopPingLoop()
        serviceScope.cancel()
        disconnect()
        localMediaController.stop()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val selfIntent = Intent(this, EchoService::class.java)
        startForegroundService(selfIntent)
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun callbacksFor(gen: Long): TransportCallbacks = object : TransportCallbacks {
        override fun onStateChanged(state: TransportState) {
            if (transportGen.get() == gen) {
                this@EchoService.onStateChanged(state)
            }
        }

        override fun onPacketReceived(packet: EchoPacket) {
            if (transportGen.get() == gen) {
                this@EchoService.onPacketReceived(packet)
            }
        }
    }

    fun startPassiveBluetoothIfIdle() {
        if (transport != null) return
        val gen = transportGen.incrementAndGet()
        val bt = BluetoothTransport(this, callbacksFor(gen))
        transport = bt
        bt.startHost(silentWait = true)
    }

    fun hostBluetooth() {
        prepareNewConnection(TransportKind.BLUETOOTH) { startBluetoothHostInternal() }
        startBluetoothHostInternal()
    }

    private fun startBluetoothHostInternal() {
        teardownTransport()
        startForegroundCompat()
        val gen = transportGen.incrementAndGet()
        val bt = BluetoothTransport(this, callbacksFor(gen))
        transport = bt
        bt.startHost()
    }

    fun connectBluetooth(device: BluetoothDevice) {
        prepareNewConnection(TransportKind.BLUETOOTH) { startBluetoothConnectInternal(device) }
        startBluetoothConnectInternal(device)
    }

    private fun startBluetoothConnectInternal(device: BluetoothDevice) {
        teardownTransport()
        startForegroundCompat()
        val gen = transportGen.incrementAndGet()
        val bt = BluetoothTransport(this, callbacksFor(gen))
        transport = bt
        bt.connectToDevice(device)
    }

    fun hostLan() {
        prepareNewConnection(TransportKind.WIFI_LAN) { startLanHostInternal() }
        startLanHostInternal()
    }

    private fun startLanHostInternal() {
        teardownTransport()
        startForegroundCompat()
        val gen = transportGen.incrementAndGet()
        val lan = TcpLanTransport(this, callbacksFor(gen))
        transport = lan
        lan.startHost()
    }

    fun connectLan(host: String, port: Int = TcpLanTransport.DEFAULT_PORT) {
        prepareNewConnection(TransportKind.WIFI_LAN) { startLanConnectInternal(host, port) }
        startLanConnectInternal(host, port)
    }

    private fun startLanConnectInternal(host: String, port: Int) {
        teardownTransport()
        startForegroundCompat()
        val gen = transportGen.incrementAndGet()
        val lan = TcpLanTransport(this, callbacksFor(gen))
        transport = lan
        lan.connect(host, port)
    }

    fun joinMobileRoom(roomCode: String) {
        prepareNewConnection(TransportKind.MOBILE_DATA) { startMobileRoomInternal(roomCode) }
        startMobileRoomInternal(roomCode)
    }

    private fun startMobileRoomInternal(roomCode: String) {
        teardownTransport()
        startForegroundCompat()
        val gen = transportGen.incrementAndGet()
        val mob = MobileDataTransport(callbacksFor(gen))
        transport = mob
        mob.joinRoom(roomCode)
    }

    private fun prepareNewConnection(kind: TransportKind, action: () -> Unit) {
        reconnectJob?.cancel()
        reconnectJob = null
        userDisconnected = false
        reconnectAttempts = 0
        lastReconnectKind = kind
        lastReconnectAction = action
    }

    private fun teardownTransport() {
        transportGen.incrementAndGet()
        stopPingLoop()
        audioEngine.stopAll()
        transport?.close()
        transport = null
        _uiState.update {
            it.copy(loopbackActive = false, localSpeaking = false, peerSpeaking = false, localLevel = 0, peerLevel = 0)
        }
    }

    fun disconnect() {
        userDisconnected = true
        lastReconnectAction = null
        reconnectAttempts = 0
        reconnectJob?.cancel()
        reconnectJob = null
        teardownTransport()
        _uiState.update {
            it.copy(
                transportState = TransportState.Disconnected,
                pingMs = null,
                connectedAtMs = 0L,
                peerMedia = MediaMetadata()
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    fun toggleLoopbackTest() {
        val state = _uiState.value.transportState
        if (state !is TransportState.Disconnected && state !is TransportState.Error) return
        if (_uiState.value.loopbackActive) {
            audioEngine.stopAll()
            _uiState.update { it.copy(loopbackActive = false, localSpeaking = false) }
        } else {
            audioEngine.startLoopbackTest()
            _uiState.update { it.copy(loopbackActive = true) }
        }
    }

    fun toggleMicMute() {
        val next = !_uiState.value.micMuted
        audioEngine.micMuted = next
        _uiState.update {
            it.copy(
                micMuted = next,
                localSpeaking = if (next) false else it.localSpeaking,
                localLevel = if (next) 0 else it.localLevel
            )
        }
        if (_uiState.value.transportState !is TransportState.Disconnected) {
            updateNotification()
        }
    }

    fun setUseBtHeadsetMic(enabled: Boolean) {
        audioEngine.setUseBluetoothHeadsetMic(enabled)
        _uiState.update { it.copy(useBtHeadsetMic = enabled) }
    }

    fun setVoiceVolume(vol: Float) {
        audioEngine.voiceVolume = vol
        _uiState.update { it.copy(voiceVolume = vol) }
    }

    fun setNoiseGateRms(rms: Int) {
        val clamped = rms.coerceIn(0, 500)
        audioEngine.noiseGateRms = clamped.toDouble()
        _uiState.update { it.copy(noiseGateRms = clamped) }
    }

    fun sendLocalMediaCommand(command: String) {
        localMediaController.executeCommand(command)
    }

    fun sendPeerMediaCommand(command: String) {
        transport?.send(PacketType.MEDIA_CMD, command.toByteArray(Charsets.UTF_8))
    }

    fun shareLink(url: String): Boolean {
        val st = _uiState.value.transportState
        if (st !is TransportState.Connected) {
            Log.w(TAG, "shareLink ignored, not connected: $st")
            return false
        }
        lastSentShareUrl = url
        lastSentShareTimeMs = System.currentTimeMillis()
        Log.i(TAG, "Sending SHARE_LINK: $url")
        transport?.send(PacketType.SHARE_LINK, url.toByteArray(Charsets.UTF_8))
        return true
    }

    override fun onStateChanged(state: TransportState) {
        _uiState.update { it.copy(transportState = state) }
        when (state) {
            is TransportState.Connected -> {
                reconnectAttempts = 0
                reconnectJob?.cancel()
                reconnectJob = null
                _uiState.update {
                    it.copy(
                        loopbackActive = false,
                        pingMs = null,
                        connectedAtMs = if (it.connectedAtMs == 0L) System.currentTimeMillis() else it.connectedAtMs
                    )
                }
                startForegroundCompat()
                audioEngine.startPlaybackAndMic()
                val meta = localMediaController.getCurrentMetadata()
                _uiState.update { it.copy(myMedia = meta) }
                transport?.send(PacketType.MEDIA_META, meta.encode())
                startPingLoop()
            }
            is TransportState.Error -> {
                stopPingLoop()
                audioEngine.stopAll()
                _uiState.update {
                    it.copy(pingMs = null, connectedAtMs = 0L, localSpeaking = false, peerSpeaking = false)
                }
                scheduleReconnectIfEligible()
            }
            is TransportState.Disconnected -> {
                stopPingLoop()
                _uiState.update { it.copy(pingMs = null, connectedAtMs = 0L, localSpeaking = false, peerSpeaking = false) }
                audioEngine.stopAll()
            }
            else -> {
                stopPingLoop()
            }
        }
        updateNotification()
    }

    private fun scheduleReconnectIfEligible() {
        val action = lastReconnectAction ?: return
        if (userDisconnected || reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) return
        reconnectAttempts++
        val attempt = reconnectAttempts
        val delayMs = 2000L * attempt
        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            _uiState.update {
                it.copy(
                    transportState = TransportState.Connecting(
                        "Reconnecting ($attempt/$MAX_RECONNECT_ATTEMPTS)...",
                        lastReconnectKind
                    )
                )
            }
            updateNotification()
            delay(delayMs)
            if (isActive && !userDisconnected) {
                action()
            }
        }
    }

    private fun startPingLoop() {
        stopPingLoop()
        lastPingNotifUpdateMs = 0L
        pingJob = serviceScope.launch {
            while (isActive && _uiState.value.transportState is TransportState.Connected) {
                val payload = ByteBuffer.allocate(8).putLong(System.nanoTime()).array()
                transport?.send(PacketType.PING, payload)
                delay(2000L)
            }
        }
    }

    private fun stopPingLoop() {
        pingJob?.cancel()
        pingJob = null
    }

    override fun onPacketReceived(packet: EchoPacket) {
        when (packet.type) {
            PacketType.VOICE_OPUS -> audioEngine.playIncomingOpus(packet.payload)
            PacketType.VOICE_AUDIO -> audioEngine.playIncomingVoice(packet.payload)
            PacketType.MEDIA_META -> {
                val meta = MediaMetadata.decode(packet.payload)
                _uiState.update { it.copy(peerMedia = meta) }
                if (_uiState.value.transportState is TransportState.Connected) {
                    updateNotification()
                }
            }
            PacketType.MEDIA_CMD -> {
                val cmd = String(packet.payload, Charsets.UTF_8)
                localMediaController.executeCommand(cmd)
            }
            PacketType.SHARE_LINK -> {
                val url = String(packet.payload, Charsets.UTF_8).trim()
                if (url.isNotEmpty()) {
                    openIncomingShareLink(url)
                }
            }
            PacketType.PING -> {
                transport?.send(PacketType.PONG, packet.payload)
            }
            PacketType.PONG -> {
                if (packet.payload.size == 8) {
                    val sentNano = ByteBuffer.wrap(packet.payload).long
                    val rttMs = ((System.nanoTime() - sentNano) / 1_000_000L).coerceAtLeast(0L)
                    val hadPing = _uiState.value.pingMs != null
                    _uiState.update { it.copy(pingMs = rttMs) }
                    val now = System.currentTimeMillis()
                    if (!hadPing || (now - lastPingNotifUpdateMs) >= 4000L) {
                        lastPingNotifUpdateMs = now
                        updateNotification()
                    }
                }
            }
            PacketType.HELLO -> {
                val peerName = String(packet.payload, Charsets.UTF_8)
                val current = _uiState.value.transportState
                if (current is TransportState.Connected && peerName.isNotBlank()) {
                    _uiState.update {
                        it.copy(transportState = current.copy(peerName = peerName))
                    }
                    updateNotification()
                }
            }
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.deleteNotificationChannel(LEGACY_CHANNEL_ID)

        // IMPORTANCE_DEFAULT (with sound/vibration disabled) is required for Android 16
        // Live Updates and Samsung One UI Live Notifications / Now Bar promotion.
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Echo Live Link",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Live voice link status, ping, and quick controls"
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        mgr.createNotificationChannel(channel)

        val shareChannel = NotificationChannel(
            SHARE_CHANNEL_ID,
            "Echo Shared Links",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Opens Spotify Jam / track links shared by peer"
        }
        mgr.createNotificationChannel(shareChannel)
    }

    private fun buildNotification(): Notification {
        val state = _uiState.value
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, EchoService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        val muteIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, EchoService::class.java).apply { action = ACTION_TOGGLE_MIC },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val peerPlayPauseIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, EchoService::class.java).apply { action = ACTION_PEER_PLAY_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_echo)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)

        when (val st = state.transportState) {
            is TransportState.Connected -> {
                val pingLabel = state.pingMs?.let { "${it}ms" } ?: "--ms"
                val micLabel = if (state.micMuted) "Mic Muted" else "Mic Live"
                val peerTrack = formatNotifTrack(state.peerMedia)
                val myTrack = formatNotifTrack(state.myMedia)

                val collapsedText = buildString {
                    append("$micLabel · $pingLabel")
                    if (peerTrack != null) append(" · $peerTrack")
                }
                val expandedText = buildString {
                    append("Link: ${st.kind.name} ($pingLabel)\n")
                    append("Voice: $micLabel")
                    if (peerTrack != null) append("\nPeer: $peerTrack")
                    if (myTrack != null) append("\nYou: $myTrack")
                }

                val shortChipText = when {
                    state.micMuted -> "MUTED"
                    state.pingMs != null -> "${state.pingMs}ms"
                    else -> "LIVE"
                }.take(7)

                builder
                    .setContentTitle("Echo · ${st.peerName}")
                    .setContentText(collapsedText)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
                    .addAction(0, if (state.micMuted) "Unmute" else "Mute", muteIntent)
                    .addAction(
                        0,
                        if (state.peerMedia.isPlaying) "Pause Peer" else "Play Peer",
                        peerPlayPauseIntent
                    )
                    .addAction(0, "Disconnect", stopIntent)

                if (state.connectedAtMs > 0L) {
                    builder
                        .setWhen(state.connectedAtMs)
                        .setShowWhen(true)
                        .setUsesChronometer(true)
                }

                // Android 16 Live Updates & Samsung One UI Live Notifications / Now Bar
                builder.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                builder.extras.putString(EXTRA_SHORT_CRITICAL_TEXT, shortChipText)
            }
            is TransportState.Waiting -> {
                builder
                    .setContentTitle("Echo · Waiting")
                    .setContentText(st.message)
                    .addAction(0, "Cancel", stopIntent)
                builder.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                builder.extras.putString(EXTRA_SHORT_CRITICAL_TEXT, "WAIT")
            }
            is TransportState.Connecting -> {
                builder
                    .setContentTitle("Echo · Connecting")
                    .setContentText(st.message)
                    .addAction(0, "Cancel", stopIntent)
                builder.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                builder.extras.putString(EXTRA_SHORT_CRITICAL_TEXT, "LINK")
            }
            is TransportState.Error -> {
                builder
                    .setContentTitle("Echo · Error")
                    .setContentText(st.message)
                    .addAction(0, "Dismiss", stopIntent)
            }
            TransportState.Disconnected -> {
                builder
                    .setContentTitle("Echo")
                    .setContentText("Echo ready")
                    .addAction(0, "Disconnect", stopIntent)
            }
        }

        return builder.build()
    }

    private fun formatNotifTrack(meta: MediaMetadata): String? {
        if (meta.title.isBlank()) return null
        val prefix = if (meta.isPlaying) "▶" else "⏸"
        return if (meta.artist.isBlank()) "$prefix ${meta.title}" else "$prefix ${meta.title} — ${meta.artist}"
    }

    private fun openIncomingShareLink(url: String) {
        val now = System.currentTimeMillis()
        if (url == lastSentShareUrl && (now - lastSentShareTimeMs) < 3000L) {
            Log.d(TAG, "Ignoring self-sent SHARE_LINK: $url")
            return
        }
        val parsed = parseSafeShareUri(url)
        if (parsed == null) {
            Log.w(TAG, "Rejected unsafe SHARE_LINK URI: $url")
            return
        }
        val (uri, isSpotify) = parsed
        Log.i(TAG, "Received SHARE_LINK: $url")
        _incomingLinks.tryEmit(url)

        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (isSpotify) setPackage("com.spotify.music")
        }

        val pendingOpen = PendingIntent.getActivity(
            this,
            2,
            viewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, SHARE_CHANNEL_ID)
            .setContentTitle("Join Peer's Spotify Jam / Track")
            .setContentText(url)
            .setSmallIcon(R.drawable.ic_echo)
            .setContentIntent(pendingOpen)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        getSystemService(NotificationManager::class.java).notify(SHARE_NOTIFICATION_ID, notif)

        // Only launch directly from the Service when MainActivity is not actively collecting
        if (_incomingLinks.subscriptionCount.value == 0) {
            try {
                startActivity(viewIntent)
            } catch (e: Exception) {
                Log.w(TAG, "Service startActivity blocked/failed: ${e.message}")
                if (isSpotify) {
                    try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun updateNotification() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        private const val TAG = "EchoShare"
        private const val LEGACY_CHANNEL_ID = "echo_link_channel"
        private const val CHANNEL_ID = "echo_live_channel"
        private const val SHARE_CHANNEL_ID = "echo_share_channel"
        private const val NOTIFICATION_ID = 1001
        private const val SHARE_NOTIFICATION_ID = 1002
        private const val ACTION_STOP = "com.nannan.echo.STOP"
        private const val ACTION_TOGGLE_MIC = "com.nannan.echo.TOGGLE_MIC"
        private const val ACTION_PEER_PLAY_PAUSE = "com.nannan.echo.PEER_PLAY_PAUSE"
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
        private const val MAX_RECONNECT_ATTEMPTS = 3

        fun parseSafeShareUri(url: String): Pair<Uri, Boolean>? {
            val uri = try {
                Uri.parse(url.trim())
            } catch (_: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            return when (scheme) {
                "spotify" -> uri to true
                "https", "http" -> {
                    val host = uri.host?.lowercase()
                    if (host.isNullOrBlank()) return null
                    val isSpotify = host == "open.spotify.com" || host == "spotify.link"
                    uri to isSpotify
                }
                else -> null
            }
        }
    }
}
