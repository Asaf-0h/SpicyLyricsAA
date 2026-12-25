package com.spicylyrics.aa.lyrics

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

class LyricsParsersTest {

    // --- 1. TrackQueryNormalizer tests (including real failed track from car video: VOGUE) ---

    @Test
    fun normalizeCollaborativeTrackTitleAndArtistsLikeVogue() {
        val variants = TrackQueryNormalizer.buildVariants(
            title = "VOGUE (feat. Tame Impala & FKA Twigs)",
            artist = "Don Toliver, Tame Impala, FKA Twigs",
            album = "OCTANE (Deluxe)"
        )

        assertTrue(variants.size == 2)
        // Variant 0 prioritizes cleaned+primary FIRST for fast 1-shot lookup!
        assertEquals("VOGUE", variants[0].title)
        assertEquals("Don Toliver", variants[0].artist)
        assertEquals("OCTANE", variants[0].album)
        // Variant 1 keeps exact metadata as secondary fallback
        assertEquals("VOGUE (feat. Tame Impala & FKA Twigs)", variants[1].title)
        assertEquals("Don Toliver, Tame Impala, FKA Twigs", variants[1].artist)
    }

    @Test
    fun stripSpotifyLosslessAndAlbumBulletSuffixesFromArtist() {
        assertEquals("אתניקס", TrackQueryNormalizer.cleanArtist("אתניקס • Lossless"))
        assertEquals("Sunny", TrackQueryNormalizer.cleanArtist("Sunny • Lossless"))
        assertEquals("Rels B", TrackQueryNormalizer.extractPrimaryArtist("Rels B, Junior H • Lossless"))
        assertEquals("Kota the Friend", TrackQueryNormalizer.extractPrimaryArtist("Kota the Friend • From S..."))

        val variants = TrackQueryNormalizer.buildVariants("נווה מדבר", "אתניקס • Lossless")
        assertEquals(1, variants.size)
        assertEquals("נווה מדבר", variants[0].title)
        assertEquals("אתניקס", variants[0].artist)
    }

    @Test
    fun normalizeRemasteredAndHebrewTitles() {
        assertEquals("Bohemian Rhapsody", TrackQueryNormalizer.cleanTitle("Bohemian Rhapsody - Remastered 2011"))
        assertEquals("סע לאט", TrackQueryNormalizer.cleanTitle("סע לאט (Official Audio)"))
        assertEquals("אריק איינשטיין", TrackQueryNormalizer.extractPrimaryArtist("אריק איינשטיין, מיקי גבריאלוב"))
    }

    // --- 2. SpicyLyricsApiProvider real /v1/tracks/search & /v1/lyrics/{id} tests ---

    @Test
    fun parseSpicyLyricsV1SearchBodyResultsWithNestedIdAndVariants() {
        val realSearchResponse = """
            {
              "Status": 200,
              "Type": "object",
              "Body": {
                "results": [
                  {
                    "title": "VOGUE (Live Version)",
                    "artist": "Don Toliver",
                    "durationMs": 295000,
                    "tier": "close",
                    "id": {
                      "spotify": "WRONG_LIVE_ID_11111111"
                    }
                  },
                  {
                    "title": "VOGUE",
                    "artist": "Don Toliver",
                    "album": "OCTANE",
                    "durationMs": 187000,
                    "tier": "exact",
                    "isrc": "USAT22500123",
                    "id": {
                      "spotify": "4PTG3Z6ehGkBFwjybzWkR8",
                      "appleMusic": "1789012345"
                    },
                    "variants": [
                      {
                        "id": {
                          "spotify": "7ALT999999999999999999"
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val provider = SpicyLyricsApiProvider(OkHttpClient())
        val ids = provider.extractCandidateTrackIdsFromSearchJson(realSearchResponse, expectedDurationMs = 187_000L)

        assertTrue(ids.isNotEmpty())
        // Duration + exact tier match MUST rank first!
        assertEquals("4PTG3Z6ehGkBFwjybzWkR8", ids[0])
        assertTrue(ids.contains("1789012345"))
        assertTrue(ids.contains("USAT22500123"))
        assertTrue(ids.contains("7ALT999999999999999999"))
    }

    @Test
    fun parseSpicyLyricsApiV1SyllableSecondsPayloadWithCommunityAttribution() {
        val sampleJson = """
            {
              "Status": 200,
              "id": "1QV6tiMFM6fSOKOGLMHYYg",
              "source": "spicy_lyrics",
              "UploadAttribution": {
                "displayName": "CommunitySyncer"
              },
              "Body": {
                "Type": "Syllable",
                "Content": [
                  {
                    "Type": "Vocal",
                    "OppositeAligned": false,
                    "Lead": {
                      "StartTime": 15.6,
                      "EndTime": 18.0,
                      "Syllables": [
                        { "Text": "Open", "StartTime": 15.6, "EndTime": 16.5, "IsPartOfWord": false },
                        { "Text": "arms", "StartTime": 16.5, "EndTime": 18.0, "IsPartOfWord": false }
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val provider = SpicyLyricsApiProvider(OkHttpClient())
        val parsed = provider.parseSpicyLyricsJson(sampleJson, "sza|open_arms", 247_000L)
        assertNotNull(parsed)
        parsed!!

        assertEquals(LyricsSource.SPICY_API, parsed.source)
        assertEquals(SyncPrecision.SYLLABLE, parsed.precision)
        assertEquals("spicy_lyrics (community: CommunitySyncer)", parsed.sourceDetail)
        assertEquals(1, parsed.lines.size)
        assertEquals("Open arms", parsed.lines[0].text)
        assertEquals(15_600L, parsed.lines[0].startTimeMs)
        assertEquals(18_000L, parsed.lines[0].endTimeMs)
        assertEquals(2, parsed.lines[0].syllables.size)
        assertEquals(16_500L, parsed.lines[0].syllables[1].startTimeMs)
    }

    // --- 3. BetterLyricsProvider & TtmlParser tests (Plain XML, Base64, Base64+Gzip) ---

    @Test
    fun parseBetterLyricsTtmlWithSyllablesAndBackgroundVocals() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:15.600" end="00:18.000" ttm:agent="v1">
                    <span begin="00:15.600" end="00:16.500">Open</span> <span begin="00:16.500" end="00:18.000">arms</span>
                    <span ttm:role="x-bg"><span begin="00:17.200" end="00:18.000">(open)</span></span>
                  </p>
                  <p begin="00:18.400" end="00:21.000" ttm:agent="v2">
                    <span begin="00:18.400" end="00:19.000">Devot</span><span begin="00:19.000" end="00:20.100">ed</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        // Test Gzip + Base64 wrapped inside BetterLyrics JSON response
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(rawTtml.toByteArray(Charsets.UTF_8)) }
        val encoded = Base64.getEncoder().encodeToString(baos.toByteArray())
        val responseJson = """{"ttml": "$encoded", "source": "apple-music"}"""

        val provider = BetterLyricsProvider(OkHttpClient())
        val parsed = provider.parseResponseJson(responseJson, "sza|open_arms", 247_000L)
        assertNotNull(parsed)
        parsed!!

        assertEquals(LyricsSource.BETTER_LYRICS, parsed.source)
        assertEquals(SyncPrecision.SYLLABLE, parsed.precision)
        assertEquals("apple-music-ttml", parsed.sourceDetail)
        assertEquals(3, parsed.lines.size)
        assertEquals("Open arms", parsed.lines[0].text)
        assertEquals(15_600L, parsed.lines[0].startTimeMs)
        assertEquals(2, parsed.lines[0].syllables.size)
        // Background vocal extracted
        assertTrue(parsed.lines[1].isBackground)
        assertEquals("(open)", parsed.lines[1].text)
        // Duet v2 opposite aligned + syllable part-of-word preserved ("Devot" + "ed" = "Devoted")
        assertTrue(parsed.lines[2].isOppositeAligned)
        assertEquals("Devoted", parsed.lines[2].text)
    }

    // --- 4. LRC / Enhanced LRC & LyricsPlus tests ---

    @Test
    fun parseStandardAndEnhancedLrc() {
        val raw = """
            [ti:Open Arms]
            [ar:SZA]
            [00:13.00]<00:13.00>Open <00:13.90>arms
            [00:15.60]<00:15.60>Open <00:16.55>arms
            [00:18.40]You keep me open, I'm so devoted
        """.trimIndent()

        val parsed = LrcParser.parse(raw, "open_arms|sza", LyricsSource.LRCLIB, 247_000L)
        assertNotNull(parsed)
        parsed!!

        assertEquals(SyncPrecision.SYLLABLE, parsed.precision)
        assertEquals(3, parsed.lines.size)
        assertEquals("Open arms", parsed.lines[0].text)
        assertEquals(13_000L, parsed.lines[0].startTimeMs)
        assertEquals(2, parsed.lines[0].syllables.size)
        assertEquals(13_900L, parsed.lines[0].syllables[1].startTimeMs)
        assertEquals("You keep me open, I'm so devoted", parsed.lines[2].text)
    }

    @Test
    fun parseLyricsPlusV2JsonPayload() {
        val sampleJson = """
            {
              "type": "word",
              "provider": "apple",
              "lyrics": [
                {
                  "text": "When no one's around me",
                  "time": 2000,
                  "duration": 2600,
                  "syllabus": [
                    { "text": "When ", "time": 2000, "duration": 420 },
                    { "text": "no ", "time": 2420, "duration": 380 },
                    { "text": "one's ", "time": 2800, "duration": 450 },
                    { "text": "around ", "time": 3250, "duration": 650 },
                    { "text": "me", "time": 3900, "duration": 700 }
                  ]
                }
              ]
            }
        """.trimIndent()

        val provider = LyricsPlusProvider(OkHttpClient())
        val parsed = provider.parseLyricsPlusJson(sampleJson, "demo|key")
        assertNotNull(parsed)
        parsed!!

        assertEquals(LyricsSource.LYRICS_PLUS, parsed.source)
        assertEquals(SyncPrecision.SYLLABLE, parsed.precision)
        assertEquals("apple", parsed.sourceDetail)
        assertEquals(1, parsed.lines.size)
        assertEquals(5, parsed.lines[0].syllables.size)
        assertTrue(parsed.lines[0].syllables.last().text == "me")
    }

    @Test
    fun rejectLyricsPlusResultWithLargeDurationMismatch() {
        val wrongVersionJson = """
            {
              "type": "word",
              "provider": "apple",
              "duration": 140000,
              "lyrics": [
                { "text": "Short radio edit", "time": 2000, "duration": 2000 }
              ]
            }
        """.trimIndent()

        val provider = LyricsPlusProvider(OkHttpClient())
        // Playing track is 240s, returned track is 140s -> must be rejected to prevent bad sync!
        val rejected = provider.parseLyricsPlusJson(wrongVersionJson, "demo|mismatch", expectedDurationMs = 240_000L)
        assertEquals(null, rejected)
    }

    @Test
    fun downgradeAllZeroUnsyncedLyricsToStaticSoTheyNeverJumpToEnd() {
        val allZeroJson = """
            {
              "type": "Line",
              "provider": "lyricsplus",
              "lyrics": [
                { "text": "שורה ראשונה", "time": 0, "duration": 0 },
                { "text": "שורה שנייה", "time": 0, "duration": 0 },
                { "text": "אמרה שהיא לא טובה בלהשאר", "time": 0, "duration": 0 }
              ]
            }
        """.trimIndent()

        val provider = LyricsPlusProvider(OkHttpClient())
        val parsed = provider.parseLyricsPlusJson(allZeroJson, "he|taklit", expectedDurationMs = 142_000L)
        assertNotNull(parsed)
        assertEquals(SyncPrecision.STATIC, parsed!!.precision)
    }

    @Test
    fun normalizeSecondsScaledTimestampsToMilliseconds() {
        val secondsLyrics = SyncedLyrics(
            trackKey = "he|seconds",
            precision = SyncPrecision.LINE,
            source = LyricsSource.LYRICS_PLUS,
            lines = listOf(
                LyricLine("Line 1", 10L, 20L),
                LyricLine("Line 2", 25L, 40L),
                LyricLine("Line 3", 60L, 90L),
                LyricLine("Line 4", 120L, 140L)
            )
        )

        val normalized = LyricsSyncValidator.validateAndNormalize(secondsLyrics, expectedDurationMs = 145_000L)
        assertEquals(SyncPrecision.LINE, normalized.precision)
        assertEquals(10_000L, normalized.lines[0].startTimeMs)
        assertEquals(120_000L, normalized.lines[3].startTimeMs)
    }
}
