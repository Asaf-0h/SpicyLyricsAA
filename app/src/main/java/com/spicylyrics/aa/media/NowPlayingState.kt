package com.spicylyrics.aa.media

import android.graphics.Bitmap
import android.os.SystemClock

/**
 * Snapshot of the currently playing track from any Android MediaSession
 * (Spotify, YouTube Music, Apple Music, Samsung Music, Tidal, etc.).
 */
data class NowPlayingState(
    val trackKey: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val basePositionMs: Long = 0L,
    val lastPositionUpdateRealtimeMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isPlaying: Boolean = false,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = 0, // 0 = off, 1 = all, 2 = one
    val packageName: String = "",
    val playerDisplayName: String = "",
    val albumArt: Bitmap? = null,
    val albumArtHash: Int = 0,
    val spotifyTrackId: String? = null,
    val isDemo: Boolean = false
) {
    val hasTrack: Boolean get() = title.isNotBlank()

    /**
     * Smoothly interpolated playback position in milliseconds for 60fps lyrics rendering.
     */
    fun interpolatedPositionMs(
        nowRealtimeMs: Long = SystemClock.elapsedRealtime(),
        syncOffsetMs: Long = 0L
    ): Long {
        val raw = if (isPlaying && lastPositionUpdateRealtimeMs > 0L) {
            val elapsed = (nowRealtimeMs - lastPositionUpdateRealtimeMs).coerceAtLeast(0L)
            basePositionMs + (elapsed * playbackSpeed).toLong()
        } else {
            basePositionMs
        }
        val adjusted = raw + syncOffsetMs
        return if (durationMs > 0L) {
            adjusted.coerceIn(0L, durationMs)
        } else {
            adjusted.coerceAtLeast(0L)
        }
    }
}
