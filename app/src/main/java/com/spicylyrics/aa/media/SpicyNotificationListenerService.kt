package com.spicylyrics.aa.media

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.spicylyrics.aa.SpicyLyricsApp

/**
 * System-bound NotificationListenerService required by Android to access
 * MediaSessionManager.getActiveSessions() for Spotify, YouTube Music, Apple Music, etc.
 *
 * v1.5 Active-UI Gating:
 *  Does ZERO work in the background when neither Android Auto nor the phone app is open!
 */
class SpicyNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "SpicyNotifListener"
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val app = applicationContext as? SpicyLyricsApp ?: return
        if (app.hasActiveUiClient) {
            Log.i(TAG, "NotificationListener connected with active UI client -> starting tracker")
            app.mediaTracker.start()
        } else {
            Log.d(TAG, "NotificationListener connected (idle - no active UI client)")
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.d(TAG, "NotificationListener disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val app = applicationContext as? SpicyLyricsApp ?: return
        // Strictly no-op when not in Android Auto and phone app is closed (saves 100% bg CPU/network!)
        if (!app.hasActiveUiClient) return
        if (!app.mediaTracker.nowPlaying.value.hasTrack) {
            app.mediaTracker.refreshActiveSessions()
        }
    }
}
