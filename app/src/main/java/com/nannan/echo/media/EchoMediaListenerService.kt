package com.nannan.echo.media

import android.service.notification.NotificationListenerService

/**
 * Required by Android's MediaSessionManager.getActiveSessions() to observe
 * active media players like Spotify, YouTube Music, etc.
 */
class EchoMediaListenerService : NotificationListenerService()
