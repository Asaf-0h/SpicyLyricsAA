package com.spicylyrics.aa.lyrics

/**
 * Normalizes messy streaming metadata (e.g., "VOGUE (feat. Tame Impala & FKA Twigs)" /
 * "Don Toliver, Tame Impala, FKA Twigs" / "אתניקס • Lossless" / "Sunny • Lossless") into at most
 * 2 high-signal deduplicated query variants so lyrics lookups hit fast on the first try.
 */
object TrackQueryNormalizer {

    data class QueryVariant(
        val title: String,
        val artist: String,
        val album: String,
        val label: String
    )

    // Strips Spotify/Apple quality & subtitle suffixes appended to artist ("• Lossless", "• Dolby Atmos", "• Album")
    private val BULLET_SUFFIX_REGEX = Regex("""\s*[•·]\s*.*$""")

    private val PAREN_FEAT_REGEX = Regex(
        """\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring|with|prod\.?\s+by)[^\)\]]*[\)\]]""",
        RegexOption.IGNORE_CASE
    )

    private val TRAILING_FEAT_REGEX = Regex(
        """\s+(?:feat\.?|ft\.?|featuring)\s+.*$""",
        RegexOption.IGNORE_CASE
    )

    private val PAREN_VERSION_REGEX = Regex(
        """\s*[\(\[]\s*(?:official|remaster|radio edit|lyric|audio|video|hd|4k|explicit|clean|bonus|deluxe|version|live|single|mono|stereo|from\s+"?[^"\)\]]+"?|sped up|slowed)[^\)\]]*[\)\]]""",
        RegexOption.IGNORE_CASE
    )

    private val DASH_SUFFIX_REGEX = Regex(
        """\s*-\s*(?:remaster(?:ed)?|single version|radio edit|live|bonus track|deluxe|from\s+.*|mono|stereo|explicit|clean|acoustic|sped up|slowed).*$""",
        RegexOption.IGNORE_CASE
    )

    private val MULTI_ARTIST_SPLIT_REGEX = Regex(
        """\s*(?:,|;|/|feat\.?|ft\.?|featuring|\s+x\s+|\s+with\s+)\s*""",
        RegexOption.IGNORE_CASE
    )

    private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")

    fun cleanTitle(rawTitle: String): String {
        return rawTitle
            .replace(PAREN_FEAT_REGEX, "")
            .replace(PAREN_VERSION_REGEX, "")
            .replace(TRAILING_FEAT_REGEX, "")
            .replace(DASH_SUFFIX_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    fun cleanArtist(rawArtist: String): String {
        return rawArtist
            .replace(BULLET_SUFFIX_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    fun extractPrimaryArtist(rawArtist: String): String {
        val cleaned = cleanArtist(rawArtist)
        if (cleaned.isEmpty()) return ""
        val primary = MULTI_ARTIST_SPLIT_REGEX.split(cleaned).firstOrNull()?.trim().orEmpty()
        return primary.ifEmpty { cleaned }
    }

    fun cleanAlbum(rawAlbum: String): String {
        return rawAlbum
            .replace(BULLET_SUFFIX_REGEX, "")
            .replace(PAREN_VERSION_REGEX, "")
            .replace(DASH_SUFFIX_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    /**
     * Returns at most 2 sharp query variants:
     *  - When the track has noisy suffixes ("• Lossless", "(feat. ...)", multi-artists),
     *    puts cleaned+primary FIRST so lyrics match on the very first HTTP call!
     *  - Keeps raw/full variant as a secondary backup only if different.
     */
    fun buildVariants(title: String, artist: String, album: String = ""): List<QueryVariant> {
        val rawTitle = title.trim()
        val cleanedArtistFull = cleanArtist(artist)
        val rawAlbum = album.trim()
        if (rawTitle.isEmpty()) return emptyList()

        val cleanedTitle = cleanTitle(rawTitle).ifEmpty { rawTitle }
        val primaryArtist = extractPrimaryArtist(cleanedArtistFull)
        val cleanedAlbum = cleanAlbum(rawAlbum)

        val seen = LinkedHashSet<String>()
        val result = mutableListOf<QueryVariant>()

        fun addIfNew(t: String, a: String, al: String, label: String) {
            val key = "${t.lowercase()}|${a.lowercase()}"
            if (t.isNotBlank() && seen.add(key)) {
                result += QueryVariant(title = t, artist = a, album = al, label = label)
            }
        }

        val hadNoisyMetadata = (cleanedTitle != rawTitle) || (primaryArtist != cleanedArtistFull)
        if (hadNoisyMetadata) {
            // Cleaned title + primary artist FIRST (saves 1-2 full HTTP roundtrips on collaborative tracks!)
            addIfNew(cleanedTitle, primaryArtist, cleanedAlbum, "cleaned+primary")
            addIfNew(rawTitle, cleanedArtistFull, rawAlbum, "exact")
        } else {
            addIfNew(rawTitle, cleanedArtistFull, cleanedAlbum, "exact")
        }

        return result.take(2)
    }
}
