package com.spicylyrics.aa.lyrics

/**
 * Parses standard LRC ([mm:ss.xx]) and Enhanced LRC (<mm:ss.xx>word) formats.
 */
object LrcParser {

    private val LINE_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val META_TAG_REGEX = Regex("""^\[[a-zA-Z]+:.*]$""")

    fun parse(
        rawLrc: String,
        trackKey: String,
        source: LyricsSource,
        trackDurationMs: Long = 0L
    ): SyncedLyrics? {
        if (rawLrc.isBlank()) return null

        val rawEntries = mutableListOf<Pair<Long, String>>()
        for (rawLine in rawLrc.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || META_TAG_REGEX.matches(trimmed)) continue

            val matches = LINE_TAG_REGEX.findAll(trimmed).toList()
            if (matches.isEmpty()) continue

            val textAfterTags = trimmed.substring(matches.last().range.last + 1).trim()
            if (textAfterTags.isEmpty()) continue

            for (match in matches) {
                val timeMs = parseTimestampMs(
                    match.groupValues[1],
                    match.groupValues[2],
                    match.groupValues[3]
                )
                rawEntries += timeMs to textAfterTags
            }
        }

        if (rawEntries.isEmpty()) return null
        rawEntries.sortBy { it.first }

        var anyWordTimestamps = false
        val lines = rawEntries.mapIndexed { index, (startMs, rawText) ->
            val nextStartMs = rawEntries.getOrNull(index + 1)?.first
            val fallbackEndMs = when {
                nextStartMs != null && nextStartMs > startMs -> nextStartMs
                trackDurationMs > startMs -> minOf(trackDurationMs, startMs + 6000L)
                else -> startMs + 4500L
            }

            val wordMatches = WORD_TAG_REGEX.findAll(rawText).toList()
            if (wordMatches.isNotEmpty()) {
                anyWordTimestamps = true
                val syllables = buildEnhancedSyllables(rawText, wordMatches, startMs, fallbackEndMs)
                val cleanText = rawText.replace(WORD_TAG_REGEX, "").replace(Regex("\\s+"), " ").trim()
                val actualEnd = syllables.lastOrNull()?.endTimeMs?.coerceAtLeast(startMs + 250L)
                    ?: fallbackEndMs
                LyricLine(
                    text = cleanText,
                    startTimeMs = startMs,
                    endTimeMs = actualEnd,
                    syllables = syllables
                )
            } else {
                LyricLine(
                    text = rawText,
                    startTimeMs = startMs,
                    endTimeMs = fallbackEndMs
                )
            }
        }

        return SyncedLyrics(
            trackKey = trackKey,
            precision = if (anyWordTimestamps) SyncPrecision.SYLLABLE else SyncPrecision.LINE,
            source = source,
            lines = lines
        )
    }

    fun parsePlainText(rawPlain: String, trackKey: String, source: LyricsSource): SyncedLyrics? {
        val lines = rawPlain.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { idx, text ->
                LyricLine(
                    text = text,
                    startTimeMs = idx * 3500L,
                    endTimeMs = (idx + 1) * 3500L
                )
            }
            .toList()
        if (lines.isEmpty()) return null
        return SyncedLyrics(
            trackKey = trackKey,
            precision = SyncPrecision.STATIC,
            source = source,
            lines = lines
        )
    }

    private fun buildEnhancedSyllables(
        rawText: String,
        matches: List<MatchResult>,
        lineStartMs: Long,
        lineEndMs: Long
    ): List<LyricSyllable> {
        val result = mutableListOf<LyricSyllable>()
        for (i in matches.indices) {
            val m = matches[i]
            val startMs = parseTimestampMs(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                .coerceAtLeast(lineStartMs)
            val textStart = m.range.last + 1
            val textEnd = if (i + 1 < matches.size) matches[i + 1].range.first else rawText.length
            val segment = rawText.substring(textStart, textEnd)
            if (segment.isBlank()) continue

            val nextTime = if (i + 1 < matches.size) {
                val nm = matches[i + 1]
                parseTimestampMs(nm.groupValues[1], nm.groupValues[2], nm.groupValues[3])
            } else {
                lineEndMs
            }

            result += LyricSyllable(
                text = segment,
                startTimeMs = startMs,
                endTimeMs = nextTime.coerceAtLeast(startMs + 80L),
                isPartOfWord = !segment.endsWith(" ")
            )
        }
        return result
    }

    internal fun parseTimestampMs(minStr: String, secStr: String, fracStr: String): Long {
        val minutes = minStr.toLongOrNull() ?: 0L
        val seconds = secStr.toLongOrNull() ?: 0L
        val millis = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> (fracStr.take(3).toLongOrNull() ?: 0L)
        }
        return minutes * 60_000L + seconds * 1_000L + millis
    }
}
