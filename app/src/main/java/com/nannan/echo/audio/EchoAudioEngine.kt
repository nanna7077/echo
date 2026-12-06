package com.nannan.echo.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.sqrt

class EchoAudioEngine(
    private val context: Context,
    private val onVoiceEncoded: (isOpus: Boolean, data: ByteArray) -> Unit,
    private val onLocalLevelChanged: (speaking: Boolean, level: Int) -> Unit = { _, _ -> },
    private val onPeerLevelChanged: (speaking: Boolean, level: Int) -> Unit = { _, _ -> },
    private val onMicInitFailed: () -> Unit = {}
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val opusCodec = OpusCodec()

    private val voiceRunning = AtomicBoolean(false)
    private val playbackRunning = AtomicBoolean(false)
    @Volatile var loopbackEnabled: Boolean = false
        private set

    @Volatile var micMuted: Boolean = false
    @Volatile var useBtHeadsetMic: Boolean = false
        private set
    @Volatile var voiceVolume: Float = 1.0f
    @Volatile var noiseGateRms: Double = DEFAULT_NOISE_GATE_RMS

    @Volatile private var lastPeerVoiceActiveMs: Long = 0L
    @Volatile private var localSpeakingState: Boolean = false
    @Volatile private var peerSpeakingState: Boolean = false
    @Volatile private var lastLocalLevelEmitMs: Long = 0L
    @Volatile private var lastPeerLevelEmitMs: Long = 0L
    @Volatile private var lastLocalLevel: Int = 0
    @Volatile private var lastPeerLevel: Int = 0

    @Volatile private var voiceTrack: AudioTrack? = null
    @Volatile private var micRecord: AudioRecord? = null
    @Volatile private var micThread: Thread? = null
    @Volatile private var playThread: Thread? = null

    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var autoGainControl: AutomaticGainControl? = null

    private val voicePlayQueue = ArrayBlockingQueue<ByteArray>(32)

    fun startPlaybackAndMic() {
        loopbackEnabled = false
        playbackRunning.set(true)
        startVoiceTrack()
        startPlaybackThread()
        startMicLoop()
    }

    fun startLoopbackTest() {
        stopAll()
        loopbackEnabled = true
        playbackRunning.set(true)
        startVoiceTrack()
        startPlaybackThread()
        startMicLoop()
    }

    fun stopAll() {
        loopbackEnabled = false
        voiceRunning.set(false)
        playbackRunning.set(false)

        try { micRecord?.stop() } catch (_: Exception) {}
        try { micThread?.join(300) } catch (_: InterruptedException) {}
        micThread = null

        try { playThread?.join(300) } catch (_: InterruptedException) {}
        playThread = null

        voicePlayQueue.clear()
        opusCodec.reset()
        updateLocalLevel(false, 0, force = true)
        updatePeerLevel(false, 0, force = true)
        restoreAudioMode()

        try { voiceTrack?.stop() } catch (_: Exception) {}
        try { voiceTrack?.release() } catch (_: Exception) {}
        voiceTrack = null
    }

    fun setUseBluetoothHeadsetMic(enabled: Boolean) {
        if (useBtHeadsetMic == enabled) return
        useBtHeadsetMic = enabled
        if (voiceRunning.get()) {
            voiceRunning.set(false)
            try { micRecord?.stop() } catch (_: Exception) {}
            try { micThread?.join(300) } catch (_: InterruptedException) {}
            micThread = null
            if (!enabled) restoreAudioMode()
            startMicLoop()
        }
    }

    private fun restoreAudioMode() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }

    private fun isHeadsetConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    private fun startVoiceTrack() {
        if (voiceTrack != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            VOICE_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VOICE_FRAME_BYTES * 4)

        // USAGE_MEDIA keeps Bluetooth headphones on high-quality A2DP stereo
        // and mixes cleanly with Spotify without triggering SCO or stealing focus.
        voiceTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(VOICE_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }
    }

    @SuppressLint("MissingPermission")
    private fun startMicLoop() {
        if (voiceRunning.getAndSet(true)) return

        micThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val minBuf = AudioRecord.getMinBufferSize(
                VOICE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(VOICE_FRAME_BYTES * 4)

            val source = if (useBtHeadsetMic) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }

            if (useBtHeadsetMic) {
                enableBtScoIfAvailable()
            } else {
                audioManager.mode = AudioManager.MODE_NORMAL
            }

            val record = try {
                AudioRecord(
                    source,
                    VOICE_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            } catch (_: Exception) {
                voiceRunning.set(false)
                onMicInitFailed()
                return@Thread
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                voiceRunning.set(false)
                onMicInitFailed()
                return@Thread
            }

            if (!useBtHeadsetMic) {
                val builtInMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                if (builtInMic != null) {
                    record.setPreferredDevice(builtInMic)
                }
            }

            attachAudioEffects(record.audioSessionId)
            micRecord = record

            val buf = ByteArray(VOICE_FRAME_BYTES)
            var hpPrevIn = 0f
            var hpPrevOut = 0f
            var gateOpenUntilMs = 0L

            try {
                record.startRecording()
                while (voiceRunning.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read <= 0 || micMuted) continue

                    // 1. High-pass filter (~150Hz) to remove rumble/hum/grating low frequencies
                    val hpState = applyHighPass(buf, read, hpPrevIn, hpPrevOut)
                    hpPrevIn = hpState.first
                    hpPrevOut = hpState.second

                    // 2. Speaker echo suppression when no headphones are connected (skip in loopback test)
                    val now = System.currentTimeMillis()
                    if (!loopbackEnabled && !isHeadsetConnected() && (now - lastPeerVoiceActiveMs) < 180L) {
                        updateLocalLevel(false, 0)
                        continue
                    }

                    // 3. Adaptive RMS noise gate with 200ms hangover
                    val rms = computeRms(buf, read)
                    val level = rmsToLevel(rms)
                    if (rms > noiseGateRms) {
                        gateOpenUntilMs = now + 200L
                    }
                    val speaking = now <= gateOpenUntilMs
                    updateLocalLevel(speaking, level)
                    if (speaking) {
                        val opus = opusCodec.encode(buf, read)
                        if (loopbackEnabled) {
                            if (opus != null) playIncomingOpus(opus) else playIncomingVoice(buf.copyOf(read))
                        } else {
                            if (opus != null) {
                                onVoiceEncoded(true, opus)
                            } else {
                                onVoiceEncoded(false, buf.copyOf(read))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                releaseAudioEffects()
                micRecord = null
                try { record.stop() } catch (_: Exception) {}
                try { record.release() } catch (_: Exception) {}
            }
        }, "Echo-Mic").also { it.start() }
    }

    private fun startPlaybackThread() {
        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (playbackRunning.get()) {
                val pcmBytes = try {
                    voicePlayQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (pcmBytes == null) {
                    if ((peerSpeakingState || lastPeerLevel > 0) && (System.currentTimeMillis() - lastPeerVoiceActiveMs) > 280L) {
                        updatePeerLevel(false, 0, force = true)
                    }
                    continue
                }
                val track = voiceTrack ?: continue
                val gain = voiceVolume
                if (gain == 1.0f) {
                    track.write(pcmBytes, 0, pcmBytes.size)
                } else {
                    val copy = pcmBytes.copyOf()
                    applyGainBytes(copy, copy.size, gain)
                    track.write(copy, 0, copy.size)
                }
            }
        }, "Echo-VoicePlay").also { it.start() }
    }

    fun playIncomingOpus(opusBytes: ByteArray) {
        val pcm = opusCodec.decode(opusBytes) ?: return
        playIncomingVoice(pcm)
    }

    fun playIncomingVoice(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        val rms = computeRms(pcmBytes, pcmBytes.size)
        val level = rmsToLevel(rms)
        val speaking = rms > noiseGateRms
        if (speaking) {
            lastPeerVoiceActiveMs = System.currentTimeMillis()
        }
        updatePeerLevel(speaking || (System.currentTimeMillis() - lastPeerVoiceActiveMs) <= 280L, level)
        if (voicePlayQueue.remainingCapacity() == 0) {
            voicePlayQueue.poll()
        }
        voicePlayQueue.offer(pcmBytes)
    }

    private fun rmsToLevel(rms: Double): Int {
        return (sqrt((rms / 4000.0).coerceIn(0.0, 1.0)) * 100.0).roundToInt().coerceIn(0, 100)
    }

    private fun updateLocalLevel(speaking: Boolean, level: Int, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val stateChanged = localSpeakingState != speaking
        if (!force && !stateChanged && (now - lastLocalLevelEmitMs) < 60L) return
        if (!force && !stateChanged && level == lastLocalLevel) return
        localSpeakingState = speaking
        lastLocalLevel = level
        lastLocalLevelEmitMs = now
        onLocalLevelChanged(speaking, level)
    }

    private fun updatePeerLevel(speaking: Boolean, level: Int, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val stateChanged = peerSpeakingState != speaking
        if (!force && !stateChanged && (now - lastPeerLevelEmitMs) < 60L) return
        if (!force && !stateChanged && level == lastPeerLevel) return
        peerSpeakingState = speaking
        lastPeerLevel = level
        lastPeerLevelEmitMs = now
        onPeerLevelChanged(speaking, level)
    }

    private fun applyHighPass(
        pcmBytes: ByteArray,
        length: Int,
        prevInInit: Float,
        prevOutInit: Float
    ): Pair<Float, Float> {
        val alpha = 0.96f
        var prevIn = prevInInit
        var prevOut = prevOutInit
        val bb = ByteBuffer.wrap(pcmBytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i + 1 < length) {
            val x = bb.getShort(i).toFloat()
            val y = alpha * (prevOut + x - prevIn)
            prevIn = x
            prevOut = y
            bb.putShort(i, y.roundToInt().coerceIn(-32768, 32767).toShort())
            i += 2
        }
        return prevIn to prevOut
    }

    private fun computeRms(pcmBytes: ByteArray, length: Int): Double {
        val bb = ByteBuffer.wrap(pcmBytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val s = bb.getShort(i).toDouble()
            sumSq += s * s
            count++
            i += 2
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }

    private fun attachAudioEffects(sessionId: Int) {
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                autoGainControl = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseAudioEffects() {
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { autoGainControl?.release() } catch (_: Exception) {}
        noiseSuppressor = null
        echoCanceler = null
        autoGainControl = null
    }

    private fun enableBtScoIfAvailable() {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scoDevice = audioManager.availableCommunicationDevices
                    .firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                if (scoDevice != null) {
                    audioManager.setCommunicationDevice(scoDevice)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }
        } catch (_: Exception) {
        }
    }

    private fun applyGainBytes(pcmBytes: ByteArray, length: Int, gain: Float) {
        val bb = ByteBuffer.wrap(pcmBytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i + 1 < length) {
            val sample = bb.getShort(i)
            val scaled = (sample * gain).roundToInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(i, scaled)
            i += 2
        }
    }

    companion object {
        const val DEFAULT_NOISE_GATE_RMS = 120.0
        const val VOICE_SAMPLE_RATE = 48000
        const val VOICE_FRAME_BYTES = 1920
    }
}
