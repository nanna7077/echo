package com.nannan.echo

import android.Manifest
import android.annotation.SuppressLint
import android.app.SearchManager
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.nannan.echo.crypto.EchoCrypto
import com.nannan.echo.databinding.ActivityMainBinding
import com.nannan.echo.protocol.MediaCommand
import com.nannan.echo.service.EchoService
import com.nannan.echo.service.EchoUiState
import com.nannan.echo.transport.BluetoothTransport
import com.nannan.echo.transport.TcpLanTransport
import com.nannan.echo.transport.TransportState
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var echoService: EchoService? = null
    private var bound = false
    private var pendingAction: (() -> Unit)? = null
    private var pendingShareUrl: String? = null
    private var activeDialog: AlertDialog? = null

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents?.trim() ?: return@registerForActivityResult
        val roomCode = parseScannedRoomCode(raw)
        if (roomCode.isEmpty()) {
            Toast.makeText(this, "Invalid Echo QR code", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        Toast.makeText(this, "Room scanned — connecting...", Toast.LENGTH_SHORT).show()
        withPermissions { echoService?.joinMobileRoom(roomCode) }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            pendingAction?.invoke()
            pendingAction = null
        } else {
            Toast.makeText(this, "Mic & Bluetooth permissions are needed", Toast.LENGTH_SHORT).show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as EchoService.LocalBinder
            echoService = binder.getService()
            bound = true
            observeState()
            updateNotifAccessButton()
            if (hasBtPermission()) {
                echoService?.startPassiveBluetoothIfIdle()
            }
            pendingShareUrl?.let { url ->
                pendingShareUrl = null
                dispatchShareUrl(url)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            echoService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsControllerCompat(window, binding.root).isAppearanceLightStatusBars = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val intent = Intent(this, EchoService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)

        setupClicks()
        handleShareIntent(this.intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val match = Regex("""(https?://\S+|spotify:\S+)""").find(text)
        val url = match?.value?.trimEnd('.', ',', ')', '"', '\'') ?: text.trim()
        if (url.isEmpty()) return

        if (echoService != null) {
            dispatchShareUrl(url)
        } else {
            pendingShareUrl = url
        }
    }

    private fun dispatchShareUrl(url: String) {
        val sent = echoService?.shareLink(url) == true
        val msg = if (sent) {
            "Sent link to connected peer"
        } else {
            "Not connected — connect to a peer first"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        if (sent) {
            moveTaskToBack(true)
        }
    }

    override fun onResume() {
        super.onResume()
        updateNotifAccessButton()
        echoService?.localMediaController?.refreshSessions()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        super.onDestroy()
    }

    private fun setupClicks() {
        binding.toggleTransport.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            binding.paneBt.visibility = if (checkedId == R.id.tabBt) View.VISIBLE else View.GONE
            binding.paneWifi.visibility = if (checkedId == R.id.tabWifi) View.VISIBLE else View.GONE
            binding.paneData.visibility = if (checkedId == R.id.tabData) View.VISIBLE else View.GONE
        }

        binding.btnDisconnect.setOnClickListener { echoService?.disconnect() }
        binding.btnAbout.setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

        binding.btnHostBt.setOnClickListener {
            withPermissions(needsBt = true) { echoService?.hostBluetooth() }
        }
        binding.btnJoinBt.setOnClickListener {
            withPermissions(needsBt = true) { showBluetoothPicker() }
        }

        binding.btnHostLan.setOnClickListener {
            withPermissions { echoService?.hostLan() }
        }
        binding.btnJoinLan.setOnClickListener {
            withPermissions { showLanJoinDialog() }
        }

        binding.btnHostRoomQr.setOnClickListener {
            withPermissions {
                val room = EchoCrypto.generateRoomCode()
                echoService?.joinMobileRoom(room)
                showRoomQrDialog(room)
            }
        }

        binding.btnScanRoomQr.setOnClickListener {
            withPermissions {
                val opts = ScanOptions().apply {
                    setPrompt("Scan Peer's Echo Room QR")
                    setBeepEnabled(false)
                    setOrientationLocked(true)
                }
                qrScanLauncher.launch(opts)
            }
        }

        binding.btnJoinRoom.setOnClickListener {
            val room = binding.etRoomCode.text.toString().trim()
            if (room.isEmpty()) {
                Toast.makeText(this, "Enter or scan a room code", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            withPermissions { echoService?.joinMobileRoom(room) }
        }

        binding.btnTestMic.setOnClickListener {
            withPermissions { echoService?.toggleLoopbackTest() }
        }

        binding.btnMuteMic.setOnClickListener { echoService?.toggleMicMute() }
        binding.switchBtMic.setOnCheckedChangeListener { _, isChecked ->
            echoService?.setUseBtHeadsetMic(isChecked)
        }

        binding.seekVoiceVol.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) echoService?.setVoiceVolume(progress / 100f)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.seekNoiseGate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) echoService?.setNoiseGateRms(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnMyPrev.setOnClickListener { echoService?.sendLocalMediaCommand(MediaCommand.PREV) }
        binding.btnMyPlayPause.setOnClickListener { echoService?.sendLocalMediaCommand(MediaCommand.PLAY_PAUSE) }
        binding.btnMyNext.setOnClickListener { echoService?.sendLocalMediaCommand(MediaCommand.NEXT) }

        binding.btnPeerPrev.setOnClickListener { echoService?.sendPeerMediaCommand(MediaCommand.PREV) }
        binding.btnPeerPlayPause.setOnClickListener { echoService?.sendPeerMediaCommand(MediaCommand.PLAY_PAUSE) }
        binding.btnPeerNext.setOnClickListener { echoService?.sendPeerMediaCommand(MediaCommand.NEXT) }

        binding.btnPlayTheirsOnSpotify.setOnClickListener {
            val peer = echoService?.uiState?.value?.peerMedia ?: return@setOnClickListener
            playTrackOnSpotify(peer.title, peer.artist)
        }

        binding.btnSpotifyJam.setOnClickListener {
            openSpotifyListenTogether()
        }

        binding.btnNotifAccess.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Notification Access (Sideloaded App)")
                .setMessage(
                    "Needed only to display Spotify track titles and control specific players.\n\n" +
                        "If Android 13+ blocks it as a 'Restricted setting':\n" +
                        "1. Tap 'Open App Info'\n" +
                        "2. Tap ⋮ (top right) -> Allow restricted settings\n" +
                        "3. Come back and enable Echo in Notification Access."
                )
                .setPositiveButton("Notification Access") { _, _ ->
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                .setNeutralButton("Open App Info") { _, _ ->
                    val uri = Uri.fromParts("package", packageName, null)
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun openSpotifyListenTogether() {
        val jamUris = listOf(
            "https://open.spotify.com/jam",
            "https://open.spotify.com/socialsession",
            "spotify:"
        )
        for (uriStr in jamUris) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                    setPackage("com.spotify.music")
                }
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        val launch = packageManager.getLaunchIntentForPackage("com.spotify.music")
        if (launch != null) {
            startActivity(launch)
        } else {
            Toast.makeText(this, "Spotify is not installed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playTrackOnSpotify(title: String, artist: String) {
        val query = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ").trim()
        if (query.isEmpty()) return
        try {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage("com.spotify.music")
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
                putExtra(SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
                if (artist.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(query)}")))
            } catch (_: Exception) {
                openSpotifyListenTogether()
            }
        }
    }

    private fun observeState() {
        val svc = echoService ?: return
        lifecycleScope.launch {
            svc.uiState.collect { render(it) }
        }
        lifecycleScope.launch {
            svc.incomingLinks.collect { url ->
                openReceivedLink(url)
            }
        }
    }

    private fun openReceivedLink(url: String) {
        val (uri, isSpotify) = EchoService.parseSafeShareUri(url) ?: return
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            if (isSpotify) setPackage("com.spotify.music")
        }
        try {
            startActivity(viewIntent)
        } catch (_: Exception) {
            if (isSpotify) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun render(state: EchoUiState) {
        val isConnected = state.transportState is TransportState.Connected
        val isIdle = state.transportState is TransportState.Disconnected ||
            state.transportState is TransportState.Error

        binding.cardConnect.visibility = if (isIdle) View.VISIBLE else View.GONE
        binding.btnDisconnect.visibility = if (!isIdle) View.VISIBLE else View.GONE
        binding.tvPing.visibility = if (isConnected) View.VISIBLE else View.GONE
        binding.tvSafetyCode.visibility = if (isConnected) View.VISIBLE else View.GONE
        binding.cardAudio.visibility = if (isConnected) View.VISIBLE else View.GONE
        binding.layoutPeerMedia.visibility = if (isConnected) View.VISIBLE else View.GONE

        if (state.loopbackActive) {
            binding.btnTestMic.text = "STOP MIC CHECK // ${state.localLevel}%"
            binding.btnTestMic.setTextColor(
                getColor(if (state.localSpeaking) R.color.accent_live else R.color.accent_pink_soft)
            )
        } else {
            binding.btnTestMic.text = "MIC CHECK // OPUS LOOPBACK"
            binding.btnTestMic.setTextColor(getColor(R.color.text_secondary))
        }

        if (isConnected) {
            activeDialog?.dismiss()
            activeDialog = null
            val ping = state.pingMs
            binding.tvPing.text = if (ping != null) "${ping}ms" else "--ms"
            val pingColor = when {
                ping == null -> R.color.text_secondary
                ping < 80 -> R.color.accent_live
                ping < 180 -> R.color.accent_pink_soft
                else -> R.color.accent_danger
            }
            binding.tvPing.setTextColor(getColor(pingColor))

            val ts = state.transportState as TransportState.Connected
            binding.tvSafetyCode.text = if (ts.safetyCode.isNotBlank()) {
                "KEY // ${ts.safetyCode}"
            } else {
                "KEY // E2EE"
            }

            binding.tvLocalSpeaking.text = "YOU ${state.localLevel}%"
            binding.tvLocalSpeaking.setTextColor(
                getColor(if (state.localSpeaking) R.color.accent_live else R.color.text_secondary)
            )
            binding.pbLocalLevel.progress = state.localLevel

            binding.tvPeerSpeaking.text = "PEER ${state.peerLevel}%"
            binding.tvPeerSpeaking.setTextColor(
                getColor(if (state.peerSpeaking) R.color.accent_live else R.color.text_secondary)
            )
            binding.pbPeerLevel.progress = state.peerLevel
        }

        when (val ts = state.transportState) {
            TransportState.Disconnected -> {
                binding.tvStatusTitle.text = "OFFLINE"
                binding.tvStatusTitle.setTextColor(getColor(R.color.text_secondary))
                binding.tvStatusSub.text = "STANDBY :: NO LINK"
            }
            is TransportState.Waiting -> {
                binding.tvStatusTitle.text = "WAIT"
                binding.tvStatusTitle.setTextColor(getColor(R.color.accent_pink_soft))
                binding.tvStatusSub.text = ts.message
            }
            is TransportState.Connecting -> {
                binding.tvStatusTitle.text = "LINKING"
                binding.tvStatusTitle.setTextColor(getColor(R.color.accent_pink_soft))
                binding.tvStatusSub.text = ts.message
            }
            is TransportState.Connected -> {
                binding.tvStatusTitle.text = "LIVE · ${ts.kind.name}"
                binding.tvStatusTitle.setTextColor(getColor(R.color.accent_live))
                binding.tvStatusSub.text = "PEER :: ${ts.peerName}"
            }
            is TransportState.Error -> {
                binding.tvStatusTitle.text = "ERR"
                binding.tvStatusTitle.setTextColor(getColor(R.color.accent_danger))
                binding.tvStatusSub.text = ts.message
            }
        }

        binding.btnMuteMic.text = if (state.micMuted) "MIC // MUTED" else "MIC // LIVE"
        binding.btnMuteMic.setBackgroundColor(
            getColor(if (state.micMuted) R.color.bg_surface_elevated else R.color.accent_live)
        )
        binding.btnMuteMic.setTextColor(
            getColor(if (state.micMuted) R.color.accent_danger else R.color.bg_canvas)
        )
        if (binding.switchBtMic.isChecked != state.useBtHeadsetMic) {
            binding.switchBtMic.isChecked = state.useBtHeadsetMic
        }
        if (binding.seekNoiseGate.progress != state.noiseGateRms) {
            binding.seekNoiseGate.progress = state.noiseGateRms
        }
        binding.tvGateVal.text = if (state.noiseGateRms == 0) "OFF" else state.noiseGateRms.toString()

        binding.tvMyTrack.text = formatTrack(state.myMedia.title, state.myMedia.artist, state.myMedia.isPlaying)
        binding.tvPeerTrack.text = formatTrack(state.peerMedia.title, state.peerMedia.artist, state.peerMedia.isPlaying)
        binding.btnPlayTheirsOnSpotify.visibility =
            if (isConnected && state.peerMedia.title.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun formatTrack(title: String, artist: String, playing: Boolean): String {
        if (title.isBlank()) return "Nothing playing"
        val prefix = if (playing) "▶ " else "⏸ "
        return if (artist.isBlank()) "$prefix$title" else "$prefix$title — $artist"
    }

    private fun updateNotifAccessButton() {
        val hasAccess = echoService?.localMediaController?.hasNotificationAccess() == true
        binding.btnNotifAccess.visibility = if (hasAccess) View.GONE else View.VISIBLE
    }

    @SuppressLint("MissingPermission")
    private fun showBluetoothPicker() {
        val devices: List<BluetoothDevice> = BluetoothTransport.getPairedDevices(this)
        if (devices.isEmpty()) {
            Toast.makeText(this, "No paired Bluetooth devices found. Pair phones in BT settings first.", Toast.LENGTH_LONG).show()
            return
        }
        val names = devices.map { "${it.name ?: "Unknown"} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Paired Device")
            .setItems(names) { _, idx ->
                echoService?.connectBluetooth(devices[idx])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLanJoinDialog() {
        val input = EditText(this).apply {
            hint = "Host IP (e.g. 192.168.1.2)"
        }
        val nsdManager = getSystemService(NSD_SERVICE) as? NsdManager
        val discovered = mutableListOf<Pair<String, String>>()

        val dialog = AlertDialog.Builder(this)
            .setTitle("Join Wi-Fi / Hotspot Host")
            .setMessage("Enter Host IP or wait for auto-discovery...")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    echoService?.connectLan(ip)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsdManager?.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val ip = serviceInfo.host?.hostAddress ?: return
                        runOnUiThread {
                            if (discovered.none { it.second == ip }) {
                                discovered.add(serviceInfo.serviceName to ip)
                                input.setText(ip)
                                dialog.setMessage("Found: ${serviceInfo.serviceName} ($ip)")
                            }
                        }
                    }
                })
            }
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        try {
            nsdManager?.discoverServices(
                TcpLanTransport.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener
            )
        } catch (_: Exception) {
        }

        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            try {
                nsdManager?.stopServiceDiscovery(discoveryListener)
            } catch (_: Exception) {
            }
        }
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
    }

    private fun showRoomQrDialog(roomCode: String) {
        val qrContent = "echo://room/$roomCode"
        val sizePx = (240 * resources.displayMetrics.density).toInt()
        val bitmap = try {
            BarcodeEncoder().encodeBitmap(qrContent, BarcodeFormat.QR_CODE, sizePx, sizePx)
        } catch (_: Exception) {
            null
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad / 2)
        }
        if (bitmap != null) {
            val iv = ImageView(this).apply {
                setImageBitmap(bitmap)
                setBackgroundColor(Color.WHITE)
                val p = (8 * resources.displayMetrics.density).toInt()
                setPadding(p, p, p, p)
            }
            container.addView(iv)
        }
        val tv = TextView(this).apply {
            text = "Listening for peer…\n$roomCode"
            textSize = 12f
            gravity = Gravity.CENTER
            val top = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, top, 0, 0)
        }
        container.addView(tv)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Scan on Peer Device")
            .setView(container)
            .setPositiveButton("Copy Code") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("Echo Room", roomCode))
                Toast.makeText(this, "Room code copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel") { _, _ ->
                echoService?.disconnect()
            }
            .create()
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
    }

    private fun parseScannedRoomCode(raw: String): String {
        val uri = try {
            Uri.parse(raw)
        } catch (_: Exception) {
            return raw.trim()
        }
        return if (uri.scheme.equals("echo", true) && uri.host.equals("room", true)) {
            uri.lastPathSegment?.trim().orEmpty()
        } else {
            raw.trim()
        }
    }

    private fun hasBtPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun withPermissions(needsBt: Boolean = false, action: () -> Unit) {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (needsBt && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }
}
