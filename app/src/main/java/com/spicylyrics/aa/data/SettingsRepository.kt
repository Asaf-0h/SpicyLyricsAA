package com.spicylyrics.aa.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "spicy_lyrics_aa_prefs")

enum class AccentMode(val id: String, val labelHe: String) {
    DYNAMIC("dynamic", "דינאמי מצבע האלבום"),
    SPOTIFY_GREEN("spotify_green", "ירוק Spotify (#1ED760)"),
    APPLE_GLASS("apple_glass", "לבן/כסוף Apple Glass");

    companion object {
        fun fromId(id: String?): AccentMode = entries.firstOrNull { it.id == id } ?: DYNAMIC
    }
}

data class AppSettings(
    val spicyApiKey: String = "",
    val spicyApiBaseUrl: String = "https://api.spicylyrics.org/v1",
    val accentMode: AccentMode = AccentMode.DYNAMIC,
    val showCenterAlbumCard: Boolean = true,
    val enableDepthBlur: Boolean = true,
    val simulateWordSweepForLineSync: Boolean = true,
    val showCarActionStripControls: Boolean = false,
    val syncOffsetMs: Long = 0L,
    // Live calibration parameters (streamed to Android Auto Surface at 60fps!)
    val fontScale: Float = 1.15f,
    val lineSpacingScale: Float = 1.0f,
    val albumCardSize: Float = 0.72f,
    val albumCardBlur: Int = 10,
    val albumCardEdgeFade: Float = 0.35f,
    val albumCardOpacity: Float = 0.68f,
    val albumCardPosX: Float = 0.52f,
    val albumCardPosY: Float = 0.46f,
    val ambientDimAlpha: Float = 0.48f,
    val demoModeEnabled: Boolean = false,
    val enableSpicyApi: Boolean = true,
    val enableLyricsPlus: Boolean = true,
    val enableBetterLyrics: Boolean = true,
    val enableLrclib: Boolean = true
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val SPICY_API_KEY = stringPreferencesKey("spicy_api_key")
        val SPICY_API_BASE_URL = stringPreferencesKey("spicy_api_base_url")
        val ACCENT_MODE = stringPreferencesKey("accent_mode")
        val SHOW_CENTER_ALBUM_CARD = booleanPreferencesKey("show_center_album_card")
        val ENABLE_DEPTH_BLUR = booleanPreferencesKey("enable_depth_blur")
        val SIMULATE_WORD_SWEEP = booleanPreferencesKey("simulate_word_sweep")
        val SHOW_CAR_ACTION_STRIP_CONTROLS = booleanPreferencesKey("show_car_action_strip_controls")
        val SYNC_OFFSET_MS = longPreferencesKey("sync_offset_ms")
        val FONT_SCALE = floatPreferencesKey("font_scale")
        val LINE_SPACING_SCALE = floatPreferencesKey("line_spacing_scale")
        val ALBUM_CARD_SIZE = floatPreferencesKey("album_card_size")
        val ALBUM_CARD_BLUR = intPreferencesKey("album_card_blur")
        val ALBUM_CARD_EDGE_FADE = floatPreferencesKey("album_card_edge_fade")
        val ALBUM_CARD_OPACITY = floatPreferencesKey("album_card_opacity")
        val ALBUM_CARD_POS_X = floatPreferencesKey("album_card_pos_x")
        val ALBUM_CARD_POS_Y = floatPreferencesKey("album_card_pos_y")
        val AMBIENT_DIM_ALPHA = floatPreferencesKey("ambient_dim_alpha")
        val DEMO_MODE = booleanPreferencesKey("demo_mode")
        val ENABLE_SPICY_API = booleanPreferencesKey("enable_spicy_api")
        val ENABLE_LYRICS_PLUS = booleanPreferencesKey("enable_lyrics_plus")
        val ENABLE_BETTER_LYRICS = booleanPreferencesKey("enable_better_lyrics")
        val ENABLE_LRCLIB = booleanPreferencesKey("enable_lrclib")
    }

    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val liveCalibrationOverride = MutableStateFlow<AppSettings?>(null)
    private var debouncePersistJob: Job? = null

    private val persistedSettingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            spicyApiKey = prefs[Keys.SPICY_API_KEY] ?: "",
            spicyApiBaseUrl = prefs[Keys.SPICY_API_BASE_URL] ?: "https://api.spicylyrics.org/v1",
            accentMode = AccentMode.fromId(prefs[Keys.ACCENT_MODE]),
            showCenterAlbumCard = prefs[Keys.SHOW_CENTER_ALBUM_CARD] ?: true,
            enableDepthBlur = prefs[Keys.ENABLE_DEPTH_BLUR] ?: true,
            simulateWordSweepForLineSync = prefs[Keys.SIMULATE_WORD_SWEEP] ?: true,
            showCarActionStripControls = prefs[Keys.SHOW_CAR_ACTION_STRIP_CONTROLS] ?: false,
            syncOffsetMs = prefs[Keys.SYNC_OFFSET_MS] ?: 0L,
            fontScale = prefs[Keys.FONT_SCALE] ?: 1.15f,
            lineSpacingScale = prefs[Keys.LINE_SPACING_SCALE] ?: 1.0f,
            albumCardSize = prefs[Keys.ALBUM_CARD_SIZE] ?: 0.72f,
            albumCardBlur = prefs[Keys.ALBUM_CARD_BLUR] ?: 10,
            albumCardEdgeFade = prefs[Keys.ALBUM_CARD_EDGE_FADE] ?: 0.35f,
            albumCardOpacity = prefs[Keys.ALBUM_CARD_OPACITY] ?: 0.68f,
            albumCardPosX = prefs[Keys.ALBUM_CARD_POS_X] ?: 0.52f,
            albumCardPosY = prefs[Keys.ALBUM_CARD_POS_Y] ?: 0.46f,
            ambientDimAlpha = prefs[Keys.AMBIENT_DIM_ALPHA] ?: 0.48f,
            demoModeEnabled = prefs[Keys.DEMO_MODE] ?: false,
            enableSpicyApi = prefs[Keys.ENABLE_SPICY_API] ?: true,
            enableLyricsPlus = prefs[Keys.ENABLE_LYRICS_PLUS] ?: true,
            enableBetterLyrics = prefs[Keys.ENABLE_BETTER_LYRICS] ?: true,
            enableLrclib = prefs[Keys.ENABLE_LRCLIB] ?: true
        )
    }

    val settingsFlow: Flow<AppSettings> = combine(
        persistedSettingsFlow,
        liveCalibrationOverride
    ) { persisted, live ->
        if (live == null) {
            persisted
        } else {
            persisted.copy(
                syncOffsetMs = live.syncOffsetMs,
                fontScale = live.fontScale,
                lineSpacingScale = live.lineSpacingScale,
                albumCardSize = live.albumCardSize,
                albumCardBlur = live.albumCardBlur,
                albumCardEdgeFade = live.albumCardEdgeFade,
                albumCardOpacity = live.albumCardOpacity,
                albumCardPosX = live.albumCardPosX,
                albumCardPosY = live.albumCardPosY,
                ambientDimAlpha = live.ambientDimAlpha
            )
        }
    }

    /**
     * Instant in-memory calibration update for silky-smooth 60fps live preview while dragging sliders,
     * with automatic 350ms debounced DataStore persistence (and instant commit on finger lift).
     */
    fun previewCalibration(current: AppSettings, transform: AppSettings.() -> AppSettings) {
        val base = liveCalibrationOverride.value ?: current
        val updated = base.transform().let {
            it.copy(
                syncOffsetMs = it.syncOffsetMs.coerceIn(-2500L, 2500L),
                fontScale = it.fontScale.coerceIn(0.70f, 2.20f),
                lineSpacingScale = it.lineSpacingScale.coerceIn(0.65f, 1.60f),
                albumCardSize = it.albumCardSize.coerceIn(0.25f, 1.05f),
                albumCardBlur = it.albumCardBlur.coerceIn(0, 32),
                albumCardEdgeFade = it.albumCardEdgeFade.coerceIn(0f, 1f),
                albumCardOpacity = it.albumCardOpacity.coerceIn(0.0f, 1.0f),
                albumCardPosX = it.albumCardPosX.coerceIn(0.15f, 0.85f),
                albumCardPosY = it.albumCardPosY.coerceIn(0.18f, 0.75f),
                ambientDimAlpha = it.ambientDimAlpha.coerceIn(0.15f, 0.80f)
            )
        }
        liveCalibrationOverride.value = updated
        debouncePersistJob?.cancel()
        debouncePersistJob = persistScope.launch {
            delay(350L)
            flushLiveCalibrationToDisk()
        }
    }

    fun commitLiveCalibration() {
        debouncePersistJob?.cancel()
        debouncePersistJob = persistScope.launch {
            flushLiveCalibrationToDisk()
        }
    }

    private suspend fun flushLiveCalibrationToDisk() {
        val snapshot = liveCalibrationOverride.value ?: return
        context.dataStore.edit {
            it[Keys.SYNC_OFFSET_MS] = snapshot.syncOffsetMs
            it[Keys.FONT_SCALE] = snapshot.fontScale
            it[Keys.LINE_SPACING_SCALE] = snapshot.lineSpacingScale
            it[Keys.ALBUM_CARD_SIZE] = snapshot.albumCardSize
            it[Keys.ALBUM_CARD_BLUR] = snapshot.albumCardBlur
            it[Keys.ALBUM_CARD_EDGE_FADE] = snapshot.albumCardEdgeFade
            it[Keys.ALBUM_CARD_OPACITY] = snapshot.albumCardOpacity
            it[Keys.ALBUM_CARD_POS_X] = snapshot.albumCardPosX
            it[Keys.ALBUM_CARD_POS_Y] = snapshot.albumCardPosY
            it[Keys.AMBIENT_DIM_ALPHA] = snapshot.ambientDimAlpha
        }
        if (liveCalibrationOverride.value == snapshot) {
            liveCalibrationOverride.value = null
        }
    }

    suspend fun updateSpicyApiKey(key: String) {
        context.dataStore.edit { it[Keys.SPICY_API_KEY] = key.trim() }
    }

    suspend fun updateSpicyApiBaseUrl(url: String) {
        val cleaned = url.trim().trimEnd('/').ifEmpty { "https://api.spicylyrics.org/v1" }
        context.dataStore.edit { it[Keys.SPICY_API_BASE_URL] = cleaned }
    }

    suspend fun updateAccentMode(mode: AccentMode) {
        context.dataStore.edit { it[Keys.ACCENT_MODE] = mode.id }
    }

    suspend fun updateShowCenterAlbumCard(show: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_CENTER_ALBUM_CARD] = show }
    }

    suspend fun updateEnableDepthBlur(enable: Boolean) {
        context.dataStore.edit { it[Keys.ENABLE_DEPTH_BLUR] = enable }
    }

    suspend fun updateSimulateWordSweep(enable: Boolean) {
        context.dataStore.edit { it[Keys.SIMULATE_WORD_SWEEP] = enable }
    }

    suspend fun updateShowCarActionStripControls(show: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_CAR_ACTION_STRIP_CONTROLS] = show }
    }

    suspend fun updateSyncOffsetMs(offsetMs: Long) {
        context.dataStore.edit { it[Keys.SYNC_OFFSET_MS] = offsetMs.coerceIn(-2500L, 2500L) }
    }

    suspend fun updateFontScale(scale: Float) {
        context.dataStore.edit { it[Keys.FONT_SCALE] = scale.coerceIn(0.70f, 2.20f) }
    }

    suspend fun updateLineSpacingScale(scale: Float) {
        context.dataStore.edit { it[Keys.LINE_SPACING_SCALE] = scale.coerceIn(0.65f, 1.60f) }
    }

    suspend fun updateAlbumCardSize(size: Float) {
        context.dataStore.edit { it[Keys.ALBUM_CARD_SIZE] = size.coerceIn(0.25f, 1.05f) }
    }

    suspend fun updateAlbumCardBlur(blurRadius: Int) {
        context.dataStore.edit { it[Keys.ALBUM_CARD_BLUR] = blurRadius.coerceIn(0, 32) }
    }

    suspend fun updateAlbumCardEdgeFade(edgeFade: Float) {
        context.dataStore.edit { it[Keys.ALBUM_CARD_EDGE_FADE] = edgeFade.coerceIn(0f, 1f) }
    }

    suspend fun updateAlbumCardOpacity(opacity: Float) {
        context.dataStore.edit { it[Keys.ALBUM_CARD_OPACITY] = opacity.coerceIn(0.0f, 1.0f) }
    }

    suspend fun updateAlbumCardPosX(posX: Float) {
        context.dataStore.edit { it[Keys.ALBUM_CARD_POS_X] = posX.coerceIn(0.15f, 0.85f) }
    }

    suspend fun updateAlbumCardPosY(posY: Float) {
        context.dataStore.edit { it[Keys.ALBUM_CARD_POS_Y] = posY.coerceIn(0.18f, 0.75f) }
    }

    suspend fun updateAmbientDimAlpha(alpha: Float) {
        context.dataStore.edit { it[Keys.AMBIENT_DIM_ALPHA] = alpha.coerceIn(0.15f, 0.80f) }
    }

    suspend fun resetVisualCalibration() {
        debouncePersistJob?.cancel()
        liveCalibrationOverride.value = null
        val defaults = AppSettings()
        context.dataStore.edit {
            it[Keys.FONT_SCALE] = defaults.fontScale
            it[Keys.LINE_SPACING_SCALE] = defaults.lineSpacingScale
            it[Keys.ALBUM_CARD_SIZE] = defaults.albumCardSize
            it[Keys.ALBUM_CARD_BLUR] = defaults.albumCardBlur
            it[Keys.ALBUM_CARD_EDGE_FADE] = defaults.albumCardEdgeFade
            it[Keys.ALBUM_CARD_OPACITY] = defaults.albumCardOpacity
            it[Keys.ALBUM_CARD_POS_X] = defaults.albumCardPosX
            it[Keys.ALBUM_CARD_POS_Y] = defaults.albumCardPosY
            it[Keys.AMBIENT_DIM_ALPHA] = defaults.ambientDimAlpha
            it[Keys.SHOW_CENTER_ALBUM_CARD] = defaults.showCenterAlbumCard
            it[Keys.ENABLE_DEPTH_BLUR] = defaults.enableDepthBlur
        }
    }

    suspend fun updateDemoMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DEMO_MODE] = enabled }
    }

    suspend fun updateProviders(
        spicy: Boolean,
        lyricsPlus: Boolean,
        betterLyrics: Boolean,
        lrclib: Boolean
    ) {
        context.dataStore.edit {
            it[Keys.ENABLE_SPICY_API] = spicy
            it[Keys.ENABLE_LYRICS_PLUS] = lyricsPlus
            it[Keys.ENABLE_BETTER_LYRICS] = betterLyrics
            it[Keys.ENABLE_LRCLIB] = lrclib
        }
    }
}
