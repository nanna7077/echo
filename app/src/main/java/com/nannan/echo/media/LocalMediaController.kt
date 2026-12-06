package com.nannan.echo.media

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata as AndroidMediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import com.nannan.echo.protocol.MediaCommand
import com.nannan.echo.protocol.MediaMetadata

class LocalMediaController(
    private val context: Context,
    private val onMetadataChanged: (MediaMetadata) -> Unit
) {
    private val sessionManager =
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val listenerComponent =
        ComponentName(context, EchoMediaListenerService::class.java)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var activeController: MediaController? = null
    private var started = false

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: AndroidMediaMetadata?) {
            emitCurrentMetadata()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            emitCurrentMetadata()
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        bindBestController(controllers.orEmpty())
    }

    fun hasNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabled.contains(listenerComponent.flattenToString())
    }

    fun start() {
        if (started) return
        started = true
        refreshSessions()
    }

    fun refreshSessions() {
        if (!hasNotificationAccess()) return
        try {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener)
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, handler)
            val controllers = sessionManager.getActiveSessions(listenerComponent)
            bindBestController(controllers)
        } catch (_: SecurityException) {
        }
    }

    fun stop() {
        started = false
        try {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        activeController?.unregisterCallback(controllerCallback)
        activeController = null
    }

    private fun bindBestController(controllers: List<MediaController>) {
        val chosen = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull()

        if (chosen?.sessionToken != activeController?.sessionToken) {
            activeController?.unregisterCallback(controllerCallback)
            activeController = chosen
            chosen?.registerCallback(controllerCallback, handler)
        }
        emitCurrentMetadata()
    }

    fun getCurrentMetadata(): MediaMetadata {
        val ctrl = activeController ?: return MediaMetadata()
        val meta = ctrl.metadata
        val title = meta?.getString(AndroidMediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(AndroidMediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val artist = meta?.getString(AndroidMediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(AndroidMediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        val isPlaying = ctrl.playbackState?.state == PlaybackState.STATE_PLAYING
        val appName = ctrl.packageName.substringAfterLast('.')
        return MediaMetadata(title = title, artist = artist, appName = appName, isPlaying = isPlaying)
    }

    private fun emitCurrentMetadata() {
        onMetadataChanged(getCurrentMetadata())
    }

    fun executeCommand(command: String) {
        val ctrl = activeController
        if (ctrl != null) {
            val controls = ctrl.transportControls
            when (command) {
                MediaCommand.PLAY_PAUSE -> {
                    val playing = ctrl.playbackState?.state == PlaybackState.STATE_PLAYING
                    if (playing) controls.pause() else controls.play()
                }
                MediaCommand.NEXT -> controls.skipToNext()
                MediaCommand.PREV -> controls.skipToPrevious()
            }
            return
        }

        // Fallback via system media key events (works even without Notification Access)
        val keyCode = when (command) {
            MediaCommand.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            MediaCommand.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaCommand.PREV -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return
        }
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }
}
