package com.spicylyrics.aa.lyrics

/**
 * Validates parsed lyric timestamps across ALL providers so malformed, unsynced (all-zero),
 * or seconds-scaled payloads can NEVER be treated as LINE/SYLLABLE synced (which otherwise causes
 * findActiveLineIndex() to jump straight to the last line at 0:01 of the song!).
 */
object LyricsSyncValidator {

    fun validateAndNormalize(
        lyrics: SyncedLyrics,
        expectedDurationMs: Long = 0L
    ): SyncedLyrics {
        if (lyrics.precision == SyncPrecision.STATIC || lyrics.lines.isEmpty()) {
            return lyrics
        }

        val lines = lyrics.lines
        val maxTs = lines.maxOfOrNull { maxOf(it.startTimeMs, it.endTimeMs) } ?: 0L
        val positiveDistinctStarts = lines.map { it.startTimeMs }.filter { it > 0L }.distinct().size

        // 1. If virtually all lines have startTimeMs == 0 (e.g. unsynced/plain payload mislabeled as synced),
        // downgrade strictly to STATIC so the pipeline tries other synced providers or shows clean sharp art!
        val minDistinctNeeded = minOf(3, lines.size)
        if (positiveDistinctStarts < minDistinctNeeded) {
            return lyrics.copy(
                precision = SyncPrecision.STATIC,
                lines = lines.map { it.copy(syllables = emptyList()) }
            )
        }

        // 2. If timestamps look like seconds instead of milliseconds (e.g. maxTs in 10..900 on a >30s song),
        // normalize x1000 cleanly!
        val looksLikeSeconds = maxTs in 10L..900L &&
            (expectedDurationMs == 0L || (expectedDurationMs > 30_000L && maxTs * 1000L <= (expectedDurationMs * 1.4f).toLong()))
        if (looksLikeSeconds) {
            val scaledLines = lines.map { line ->
                line.copy(
                    startTimeMs = line.startTimeMs * 1000L,
                    endTimeMs = line.endTimeMs * 1000L,
                    syllables = line.syllables.map { s ->
                        s.copy(
                            startTimeMs = s.startTimeMs * 1000L,
                            endTimeMs = s.endTimeMs * 1000L
                        )
                    }
                )
            }
            return validateAndNormalize(lyrics.copy(lines = scaledLines), expectedDurationMs)
        }

        // 3. Sanity check: multi-line synced lyrics for a real song should span beyond the first 3 seconds
        // (or at least 12% of the track duration when duration is known)
        if (lines.size >= 3 || expectedDurationMs > 30_000L) {
            val minSpanMs = if (expectedDurationMs > 30_000L) {
                minOf(15_000L, (expectedDurationMs * 0.12f).toLong())
            } else {
                3_000L
            }
            val actualMaxTs = lines.maxOfOrNull { maxOf(it.startTimeMs, it.endTimeMs) } ?: 0L
            if (actualMaxTs < minSpanMs) {
                return lyrics.copy(
                    precision = SyncPrecision.STATIC,
                    lines = lines.map { it.copy(syllables = emptyList()) }
                )
            }
        }

        // 4. Validate syllable timestamps if SYLLABLE precision claimed
        if (lyrics.precision == SyncPrecision.SYLLABLE) {
            val hasValidSyllables = lines.any { line ->
                line.syllables.size >= 2 &&
                    line.syllables.map { it.startTimeMs }.distinct().size >= 2
            }
            if (!hasValidSyllables) {
                return lyrics.copy(
                    precision = SyncPrecision.LINE,
                    lines = lines.map { it.copy(syllables = emptyList()) }
                )
            }
        }

        return lyrics
    }
}
