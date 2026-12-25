package com.spicylyrics.aa

import android.app.Application
import android.os.SystemClock
import android.util.Log
import com.spicylyrics.aa.data.AppSettings
import com.spicylyrics.aa.data.SettingsRepository
import com.spicylyrics.aa.lyrics.DemoContentProvider
import com.spicylyrics.aa.lyrics.LyricsFetchDiagnostics
import com.spicylyrics.aa.lyrics.LyricsLoadState
import com.spicylyrics.aa.lyrics.LyricsRepository
import com.spicylyrics.aa.media.MediaSessionTracker
import com.spicylyrics.aa.media.NowPlayingState
import com.spicylyrics.aa.renderer.BarInteraction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Central Application singleton with Active-UI Gating (v1.5):
 *  - MediaSession tracking & lyrics network requests run ONLY while an active UI client
 *    (Android Auto CarScreen, MainActivity, or FullscreenPreviewActivity) is visible!
 *  - When disconnected from the car and the phone app is closed, MediaSessionTracker stops
 *    completely and ZERO background network/CPU work occurs.
 */
class SpicyLyricsApp : Application() {

    companion object {
        private const val TAG = "SpicyLyricsApp"
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var baseHttpClient: OkHttpClient
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var mediaTracker: MediaSessionTracker
        private set
    lateinit var lyricsRepository: LyricsRepository
        private set

    private val demoTrackState = MutableStateFlow(DemoContentProvider.createDemoTrack())

    // Idempotent set of active UI client IDs ("car_screen", "main_activity", "fullscreen_preview")
    private val activeUiClients = LinkedHashSet<String>()
    private val activeClientsLock = Any()

    @Volatile
    private var lyricsFetchJob: Job? = null

    val hasActiveUiClient: Boolean
        get() = synchronized(activeClientsLock) { activeUiClients.isNotEmpty() }

    lateinit var settings: StateFlow<AppSettings>
        private set

    lateinit var effectiveTrack: StateFlow<NowPlayingState>
        private set

    val lyricsState: StateFlow<LyricsLoadState>
        get() = lyricsRepository.lyricsState

    val lyricsDiagnostics: StateFlow<LyricsFetchDiagnostics?>
        get() = lyricsRepository.lastDiagnostics

    override fun onCreate() {
        super.onCreate()
        baseHttpClient = OkHttpClient.Builder().build()
        settingsRepository = SettingsRepository(this)
        mediaTracker = MediaSessionTracker(this, baseHttpClient)
        lyricsRepository = LyricsRepository(this, baseHttpClient)

        settings = settingsRepository.settingsFlow.stateIn(
            scope = appScope,
            started = SharingStarted.Eagerly,
            initialValue = AppSettings()
        )

        effectiveTrack = combine(
            mediaTracker.nowPlaying,
            settings,
            demoTrackState
        ) { realTrack, appSettings, demoTrack ->
            if (appSettings.demoModeEnabled) {
                demoTrack
            } else {
                realTrack
            }
        }.stateIn(
            scope = appScope,
            started = SharingStarted.Eagerly,
            initialValue = NowPlayingState()
        )

        // Do NOT start MediaSessionTracker or fetch lyrics until an active UI client connects!
        appScope.launch {
            effectiveTrack
                .distinctUntilChangedBy { "${it.trackKey}|${it.isDemo}" }
                .collect { track ->
                    if (!hasActiveUiClient) return@collect
                    triggerLyricsLoad(track, forceRefresh = false)
                }
        }
    }

    fun acquireUiClient(clientId: String) {
        val becameActive = synchronized(activeClientsLock) {
            val wasEmpty = activeUiClients.isEmpty()
            activeUiClients.add(clientId)
            wasEmpty && activeUiClients.isNotEmpty()
        }
        if (becameActive) {
            Log.i(TAG, "UI client '$clientId' active -> starting MediaSessionTracker")
            mediaTracker.start()
            val track = effectiveTrack.value
            if (track.hasTrack) {
                triggerLyricsLoad(track, forceRefresh = false)
            }
        } else {
            mediaTracker.refreshActiveSessions()
        }
    }

    fun releaseUiClient(clientId: String) {
        val becameIdle = synchronized(activeClientsLock) {
            activeUiClients.remove(clientId)
            activeUiClients.isEmpty()
        }
        if (becameIdle) {
            Log.i(TAG, "Last UI client '$clientId' released -> stopping MediaSessionTracker (0 background work)")
            lyricsFetchJob?.cancel()
            lyricsFetchJob = null
            mediaTracker.stop()
        }
    }

    private fun triggerLyricsLoad(track: NowPlayingState, forceRefresh: Boolean) {
        lyricsFetchJob?.cancel()
        lyricsFetchJob = appScope.launch {
            lyricsRepository.loadLyricsForTrack(track, settings.value, forceRefresh = forceRefresh)
        }
    }

    fun handleBarInteraction(interaction: BarInteraction) {
        val inDemo = settings.value.demoModeEnabled
        when (interaction) {
            BarInteraction.None -> Unit
            BarInteraction.TogglePlayPause -> {
                if (inDemo) toggleDemoPlayPause() else mediaTracker.togglePlayPause()
            }
            BarInteraction.SkipNext -> {
                if (inDemo) seekDemoTo(0L) else mediaTracker.skipToNext()
            }
            BarInteraction.SkipPrevious -> {
                if (inDemo) seekDemoTo(0L) else mediaTracker.skipToPrevious()
            }
            BarInteraction.ToggleShuffle -> {
                if (inDemo) {
                    demoTrackState.value = demoTrackState.value.copy(
                        shuffleEnabled = !demoTrackState.value.shuffleEnabled
                    )
                } else {
                    mediaTracker.toggleShuffleVisualOrAction()
                }
            }
            BarInteraction.CycleRepeat -> {
                if (inDemo) {
                    demoTrackState.value = demoTrackState.value.copy(
                        repeatMode = (demoTrackState.value.repeatMode + 1) % 3
                    )
                } else {
                    mediaTracker.cycleRepeatVisualOrAction()
                }
            }
            is BarInteraction.SeekTo -> {
                if (inDemo) seekDemoTo(interaction.positionMs) else mediaTracker.seekTo(interaction.positionMs)
            }
        }
    }

    fun resetDemoToMockupMoment() {
        demoTrackState.value = DemoContentProvider.createDemoTrack(SystemClock.elapsedRealtime())
    }

    fun forceReloadLyrics() {
        if (!hasActiveUiClient) return
        triggerLyricsLoad(effectiveTrack.value, forceRefresh = true)
    }

    private fun toggleDemoPlayPause() {
        val current = demoTrackState.value
        val now = SystemClock.elapsedRealtime()
        val currentPos = current.interpolatedPositionMs(now)
        demoTrackState.value = current.copy(
            basePositionMs = currentPos,
            lastPositionUpdateRealtimeMs = now,
            isPlaying = !current.isPlaying
        )
    }

    private fun seekDemoTo(positionMs: Long) {
        val current = demoTrackState.value
        demoTrackState.value = current.copy(
            basePositionMs = positionMs.coerceIn(0L, current.durationMs),
            lastPositionUpdateRealtimeMs = SystemClock.elapsedRealtime()
        )
    }
}
