package com.spicylyrics.aa.media

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.spicylyrics.aa.lyrics.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Observes active Android MediaSessions via NotificationListenerService.
 * Works across Spotify, YouTube Music, Apple Music, Samsung Music, Tidal, etc.
 *
 * Performance optimizations:
 *  - Metadata & album art bitmap extraction runs ONLY on metadata/session changes.
 *  - Shares base OkHttpClient ConnectionPool/Dispatcher with LyricsRepository.
 *  - Cancels in-flight artwork downloads on rapid track skips.
 *  - Decodes URI artwork via inJustDecodeBounds + inSampleSize so 16MB full-res covers are never allocated.
 */
class MediaSessionTracker(
    private val context: Context,
    baseHttpClient: OkHttpClient = OkHttpClient()
) {

    companion object {
        private const val TAG = "MediaSessionTracker"

        private val BULLET_SUFFIX_REGEX = Regex("""\s*[•·]\s*.*$""")
        private val SPOTIFY_TRACK_ID_REGEX = Regex("(?:spotify:track:)([A-Za-z0-9]{22})")

        private val PREFERRED_MUSIC_PACKAGES = listOf(
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.apple.android.music",
            "com.sec.android.app.music",
            "com.aspiro.tidal",
            "deezer.android.app",
            "com.amazon.mp3",
            "com.maxmpz.audioplayer",
            "com.soundcloud.android"
        )

        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui",
            "com.google.android.googlequicksearchbox",
            "com.whatsapp",
            "org.telegram.messenger"
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val artHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val mediaSessionManager: MediaSessionManager? =
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager

    private val listenerComponent = ComponentName(context, SpicyNotificationListenerService::class.java)

    private var activeController: MediaController? = null
    private var isListening = false
    private var artworkLoadJob: Job? = null
    private var lastLoadedArtUri: String? = null
    private var cachedUriBitmap: Bitmap? = null
    private val appNameCache = HashMap<String, String>()

    private val _nowPlaying = MutableStateFlow(NowPlayingState())
    val nowPlaying: StateFlow<NowPlayingState> = _nowPlaying.asStateFlow()

    private val _hasNotificationPermission = MutableStateFlow(false)
    val hasNotificationPermission: StateFlow<Boolean> = _hasNotificationPermission.asStateFlow()

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            selectBestController(controllers.orEmpty())
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            activeController?.let { pushFullStateFromController(it, includeArtwork = true) }
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            activeController?.let { pushPlaybackOnlyUpdate(it, state) }
        }

        override fun onSessionDestroyed() {
            refreshActiveSessions()
        }
    }

    fun checkNotificationPermission(): Boolean {
        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        val granted = enabledListeners.contains(context.packageName)
        _hasNotificationPermission.value = granted
        return granted
    }

    fun start() {
        val granted = checkNotificationPermission()
        if (!granted) {
            Log.w(TAG, "Notification access not granted yet")
            return
        }
        if (isListening) {
            refreshActiveSessions()
            return
        }
        try {
            mediaSessionManager?.addOnActiveSessionsChangedListener(
                sessionsChangedListener,
                listenerComponent,
                mainHandler
            )
            isListening = true
            refreshActiveSessions()
        } catch (se: SecurityException) {
            Log.e(TAG, "SecurityException starting MediaSessionTracker", se)
            _hasNotificationPermission.value = false
            isListening = false
        }
    }

    fun stop() {
        if (!isListening) return
        artworkLoadJob?.cancel()
        artworkLoadJob = null
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Exception) {
        }
        detachController()
        isListening = false
    }

    fun refreshActiveSessions() {
        if (!checkNotificationPermission()) return
        try {
            val controllers = mediaSessionManager?.getActiveSessions(listenerComponent).orEmpty()
            selectBestController(controllers)
        } catch (se: SecurityException) {
            Log.w(TAG, "Cannot query active sessions: ${se.message}")
            _hasNotificationPermission.value = false
        }
    }

    private fun selectBestController(controllers: List<MediaController>) {
        val valid = controllers.filter { it.packageName !in IGNORED_PACKAGES }
        if (valid.isEmpty()) {
            detachController()
            _nowPlaying.value = NowPlayingState()
            return
        }

        val best = valid.maxByOrNull { controller ->
            var score = 0
            val state = controller.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING) score += 100
            else if (state == PlaybackState.STATE_BUFFERING) score += 60
            else if (state == PlaybackState.STATE_PAUSED) score += 30

            val title = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (!title.isNullOrBlank()) score += 25

            val pkgIndex = PREFERRED_MUSIC_PACKAGES.indexOf(controller.packageName)
            if (pkgIndex >= 0) score += (20 - pkgIndex.coerceAtMost(19))
            score
        }

        if (best == null) {
            detachController()
            return
        }

        val controllerChanged = activeController?.sessionToken != best.sessionToken
        if (controllerChanged) {
            detachController()
            activeController = best
            try {
                best.registerCallback(controllerCallback, mainHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register MediaController callback", e)
            }
        }
        pushFullStateFromController(best, includeArtwork = controllerChanged || !_nowPlaying.value.hasTrack)
    }

    private fun detachController() {
        try {
            activeController?.unregisterCallback(controllerCallback)
        } catch (_: Exception) {
        }
        activeController = null
    }

    /**
     * Lightweight fast-path for playback position/state updates without touching MediaMetadata bitmaps.
     * Avoids micro-jitter snaps when Spotify's periodic tick is within ±140ms of our interpolated clock.
     */
    private fun pushPlaybackOnlyUpdate(controller: MediaController, playbackState: PlaybackState?) {
        val current = _nowPlaying.value
        if (!current.hasTrack || current.packageName != controller.packageName) {
            pushFullStateFromController(controller, includeArtwork = true)
            return
        }

        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val speed = (playbackState?.playbackSpeed ?: 1.0f).let { if (it <= 0f) 1.0f else it }
        val basePos = playbackState?.position?.coerceAtLeast(0L) ?: current.basePositionMs
        val nowRealtime = SystemClock.elapsedRealtime()
        val lastUpdate = playbackState?.lastPositionUpdateTime?.takeIf { it > 0L } ?: nowRealtime

        if (current.isPlaying == isPlaying && current.playbackSpeed == speed) {
            val currentInterp = current.interpolatedPositionMs(nowRealtime)
            val incomingInterp = if (isPlaying) {
                basePos + ((nowRealtime - lastUpdate).coerceAtLeast(0L) * speed).toLong()
            } else {
                basePos
            }
            if (kotlin.math.abs(currentInterp - incomingInterp) < 140L) {
                return
            }
        }

        _nowPlaying.value = current.copy(
            basePositionMs = basePos,
            lastPositionUpdateRealtimeMs = lastUpdate,
            playbackSpeed = speed,
            isPlaying = isPlaying
        )
    }

    private fun pushFullStateFromController(controller: MediaController, includeArtwork: Boolean) {
        val metadata = controller.metadata
        val playbackState = controller.playbackState

        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val rawArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        // Strip streaming quality/album suffixes glued to artist (e.g. "אתניקס • Lossless", "Kota the Friend • From S...")
        val artist = rawArtist
            .replace(BULLET_SUFFIX_REGEX, "")
            .trim()
            .ifEmpty { rawArtist.trim() }
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L

        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val spotifyId = extractSpotifyTrackId(mediaId)

        val trackKey = buildTrackKey(title, artist, durationMs)
        val current = _nowPlaying.value
        val trackChanged = trackKey != current.trackKey

        var resolvedBitmap: Bitmap? = if (!trackChanged) current.albumArt else null
        var artUri: String? = null

        if (includeArtwork || trackChanged || resolvedBitmap == null) {
            val directBitmap = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

            artUri = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)

            resolvedBitmap = directBitmap
                ?: if (artUri != null && artUri == lastLoadedArtUri) cachedUriBitmap
                else if (!trackChanged) current.albumArt
                else null
        }

        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val speed = (playbackState?.playbackSpeed ?: 1.0f).let { if (it <= 0f) 1.0f else it }
        val basePos = playbackState?.position?.coerceAtLeast(0L) ?: 0L
        val lastUpdate = playbackState?.lastPositionUpdateTime?.takeIf { it > 0L }
            ?: SystemClock.elapsedRealtime()

        val artHash = if (!trackChanged && resolvedBitmap === current.albumArt && current.albumArtHash != 0) {
            current.albumArtHash
        } else {
            resolvedBitmap?.let { computeBitmapSignature(it, trackKey) } ?: 0
        }

        val newState = NowPlayingState(
            trackKey = trackKey,
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
            basePositionMs = basePos,
            lastPositionUpdateRealtimeMs = lastUpdate,
            playbackSpeed = speed,
            isPlaying = isPlaying,
            shuffleEnabled = current.shuffleEnabled,
            repeatMode = current.repeatMode,
            packageName = controller.packageName,
            playerDisplayName = resolveAppName(controller.packageName),
            albumArt = resolvedBitmap,
            albumArtHash = artHash,
            spotifyTrackId = spotifyId,
            isDemo = false
        )

        _nowPlaying.value = newState

        if (resolvedBitmap == null && !artUri.isNullOrBlank() && artUri != lastLoadedArtUri) {
            loadArtworkFromUriAsync(artUri, trackKey)
        } else if (trackChanged) {
            artworkLoadJob?.cancel()
            artworkLoadJob = null
        }
    }

    private fun loadArtworkFromUriAsync(uriString: String, expectedTrackKey: String) {
        artworkLoadJob?.cancel()
        artworkLoadJob = scope.launch {
            val bitmap = try {
                when {
                    uriString.startsWith("http://") || uriString.startsWith("https://") -> {
                        val req = Request.Builder().url(uriString).build()
                        artHttpClient.newCall(req).await().use { resp ->
                            if (resp.isSuccessful) {
                                resp.body?.bytes()?.let { decodeScaledBitmap(it) }
                            } else null
                        }
                    }
                    else -> {
                        context.contentResolver.openInputStream(Uri.parse(uriString))?.use { stream ->
                            decodeScaledBitmap(stream)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Unable to load album art from URI $uriString: ${e.message}")
                null
            }

            if (bitmap != null) {
                lastLoadedArtUri = uriString
                cachedUriBitmap = bitmap
                val current = _nowPlaying.value
                if (current.trackKey == expectedTrackKey) {
                    _nowPlaying.value = current.copy(
                        albumArt = bitmap,
                        albumArtHash = computeBitmapSignature(bitmap, expectedTrackKey)
                    )
                }
            }
        }
    }

    private fun decodeScaledBitmap(stream: InputStream): Bitmap? =
        decodeScaledBitmap(stream.readBytes())

    /**
     * Decodes artwork using inJustDecodeBounds + power-of-two inSampleSize so multi-megapixel
     * covers (e.g. 2000x2000 = 16MB ARGB) are NEVER allocated uncompressed in RAM.
     */
    internal fun decodeScaledBitmap(bytes: ByteArray, maxDim: Int = 512): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var sampleSize = 1
        while (rawW / (sampleSize * 2) >= maxDim || rawH / (sampleSize * 2) >= maxDim) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sampled = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        if (sampled.width <= maxDim && sampled.height <= maxDim) return sampled

        val scale = maxDim.toFloat() / maxOf(sampled.width, sampled.height)
        val scaled = Bitmap.createScaledBitmap(
            sampled,
            (sampled.width * scale).toInt().coerceAtLeast(1),
            (sampled.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (scaled !== sampled) {
            sampled.recycle()
        }
        return scaled
    }

    private fun computeBitmapSignature(bitmap: Bitmap, trackKey: String): Int {
        val cx = (bitmap.width / 2).coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
        val cy = (bitmap.height / 2).coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
        val centerPixel = if (bitmap.width > 0 && bitmap.height > 0) bitmap.getPixel(cx, cy) else 0
        return 31 * trackKey.hashCode() + centerPixel + bitmap.width * 7 + bitmap.height
    }

    private fun extractSpotifyTrackId(mediaId: String?): String? {
        if (mediaId.isNullOrBlank()) return null
        return SPOTIFY_TRACK_ID_REGEX.find(mediaId)?.groupValues?.getOrNull(1)
    }

    private fun buildTrackKey(title: String, artist: String, durationMs: Long): String {
        val bucketSec = (durationMs / 2000L) * 2L
        return "${title.trim().lowercase()}|${artist.trim().lowercase()}|$bucketSec"
    }

    private fun resolveAppName(pkg: String): String {
        appNameCache[pkg]?.let { return it }
        val resolved = try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(pkg, 0)
            }
            context.packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
        appNameCache[pkg] = resolved
        return resolved
    }

    // --- Transport Controls ---

    fun togglePlayPause() {
        val controller = activeController ?: return
        val controls = controller.transportControls
        if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) {
            controls.pause()
        } else {
            controls.play()
        }
    }

    fun skipToNext() {
        activeController?.transportControls?.skipToNext()
    }

    fun skipToPrevious() {
        activeController?.transportControls?.skipToPrevious()
    }

    fun seekTo(positionMs: Long) {
        val controller = activeController ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        controller.transportControls.seekTo(clamped)
        val current = _nowPlaying.value
        _nowPlaying.value = current.copy(
            basePositionMs = clamped,
            lastPositionUpdateRealtimeMs = SystemClock.elapsedRealtime()
        )
    }

    fun toggleShuffleVisualOrAction() {
        val controller = activeController
        val customActions = controller?.playbackState?.customActions.orEmpty()
        val shuffleAction = customActions.firstOrNull {
            it.action.contains("shuffle", ignoreCase = true) ||
                it.name.toString().contains("shuffle", ignoreCase = true)
        }
        if (shuffleAction != null) {
            controller?.transportControls?.sendCustomAction(shuffleAction, shuffleAction.extras)
        }
        _nowPlaying.value = _nowPlaying.value.copy(shuffleEnabled = !_nowPlaying.value.shuffleEnabled)
    }

    fun cycleRepeatVisualOrAction() {
        val controller = activeController
        val customActions = controller?.playbackState?.customActions.orEmpty()
        val repeatAction = customActions.firstOrNull {
            it.action.contains("repeat", ignoreCase = true) ||
                it.name.toString().contains("repeat", ignoreCase = true)
        }
        if (repeatAction != null) {
            controller?.transportControls?.sendCustomAction(repeatAction, repeatAction.extras)
        }
        _nowPlaying.value = _nowPlaying.value.copy(repeatMode = (_nowPlaying.value.repeatMode + 1) % 3)
    }
}
