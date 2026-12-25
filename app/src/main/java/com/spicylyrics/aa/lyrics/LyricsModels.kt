package com.spicylyrics.aa.lyrics

import kotlinx.serialization.Serializable

@Serializable
enum class SyncPrecision {
    SYLLABLE,
    LINE,
    STATIC
}

@Serializable
enum class LyricsSource(val badgeLabel: String) {
    SPICY_API("Spicy Lyrics API"),
    LYRICS_PLUS("LyricsPlus Word-Sync"),
    BETTER_LYRICS("Better Lyrics TTML"),
    LRCLIB("LRCLIB"),
    DEMO("Demo Mode")
}

@Serializable
data class LyricSyllable(
    val text: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val isPartOfWord: Boolean = false
) {
    val durationMs: Long get() = (endTimeMs - startTimeMs).coerceAtLeast(1L)
}

@Serializable
data class LyricLine(
    val text: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val syllables: List<LyricSyllable> = emptyList(),
    val isBackground: Boolean = false,
    val isOppositeAligned: Boolean = false
) {
    val hasSyllables: Boolean get() = syllables.isNotEmpty()
    val durationMs: Long get() = (endTimeMs - startTimeMs).coerceAtLeast(1L)
}

@Serializable
data class SyncedLyrics(
    val trackKey: String,
    val precision: SyncPrecision,
    val source: LyricsSource,
    val lines: List<LyricLine>,
    val sourceDetail: String = "",
    val fetchedAtEpochMs: Long = System.currentTimeMillis()
)

data class ProviderAttempt(
    val provider: String,
    val query: String,
    val outcome: String,
    val elapsedMs: Long
)

data class LyricsFetchDiagnostics(
    val trackTitle: String,
    val trackArtist: String,
    val durationMs: Long,
    val fromCache: Boolean,
    val winningSource: String?,
    val sourceDetail: String?,
    val precision: SyncPrecision?,
    val attempts: List<ProviderAttempt>
)

sealed interface LyricsLoadState {
    data object Idle : LyricsLoadState
    data class Loading(val trackKey: String) : LyricsLoadState
    data class Ready(val lyrics: SyncedLyrics) : LyricsLoadState
    data class NotFound(val trackKey: String, val reason: String = "") : LyricsLoadState
}
