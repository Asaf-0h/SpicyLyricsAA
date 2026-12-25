package com.spicylyrics.aa.lyrics

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.abs

/**
 * Official Spicy Lyrics Developer API v1 client (https://developers.spicylyrics.org/).
 *
 * Uses Bearer token authentication against:
 *  - GET {baseUrl}/tracks/search?title=...&artist=...&duration=...
 *  - GET {baseUrl}/lyrics/{trackId}
 *
 * Note on Spicy Lyrics Community Syncs:
 *  Spicy Lyrics resolves community syncs automatically server-side via its internal hierarchy
 *  on GET /v1/lyrics/{trackId} (returning source="spicy_lyrics" + UploadAttribution when a
 *  community sync exists).
 *
 * Phase 1 Fixes:
 *  - Properly parses the real { Status, Body: { results: [ { id: { spotify, appleMusic }, isrc, durationMs, variants } ] } }
 *    wrapper returned by /v1/tracks/search.
 *  - Scores candidates by duration match + exact tier and tries multiple IDs (spotify, appleMusic, isrc, variants).
 *  - Uses TrackQueryNormalizer so tracks like "VOGUE (feat. Tame Impala & FKA Twigs)" match reliably.
 *  - Records clear per-attempt diagnostics (HTTP code, matched ID, upstream source).
 */
class SpicyLyricsApiProvider(
    private val httpClient: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        private const val TAG = "SpicyLyricsApi"
    }

    suspend fun fetchLyrics(
        apiKey: String,
        baseUrl: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        spotifyTrackId: String?,
        trackKey: String,
        attempts: MutableList<ProviderAttempt> = mutableListOf()
    ): SyncedLyrics? {
        if (apiKey.isBlank()) {
            attempts += ProviderAttempt(
                provider = "SpicyLyricsAPI",
                query = "skipped",
                outcome = "no API key configured",
                elapsedMs = 0L
            )
            return null
        }

        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { "https://api.spicylyrics.org/v1" }
        val triedIds = LinkedHashSet<String>()

        // 1. Direct Spotify Track ID from MediaMetadata (fastest path when Spotify supplies it)
        if (!spotifyTrackId.isNullOrBlank() && triedIds.add(spotifyTrackId)) {
            currentCoroutineContext().ensureActive()
            val direct = fetchLyricsById(cleanBase, apiKey, spotifyTrackId, trackKey, durationMs, attempts)
            if (direct != null) return direct
        }

        // 2. Metadata search via /tracks/search across normalized title/artist variants
        val variants = TrackQueryNormalizer.buildVariants(title, artist, album)
        for (variant in variants) {
            currentCoroutineContext().ensureActive()
            val candidateIds = searchCandidateTrackIds(
                baseUrl = cleanBase,
                apiKey = apiKey,
                title = variant.title,
                artist = variant.artist,
                durationMs = durationMs,
                variantLabel = variant.label,
                attempts = attempts
            )
            for (candidateId in candidateIds) {
                currentCoroutineContext().ensureActive()
                if (!triedIds.add(candidateId)) continue
                val parsed = fetchLyricsById(cleanBase, apiKey, candidateId, trackKey, durationMs, attempts)
                if (parsed != null) return parsed
            }
        }

        return null
    }

    suspend fun testConnection(apiKey: String, baseUrl: String): Result<String> {
        if (apiKey.isBlank()) return Result.failure(IllegalArgumentException("API Key is empty"))
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { "https://api.spicylyrics.org/v1" }
        val url = "$cleanBase/tracks/search".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("title", "Open Arms")
            ?.addQueryParameter("artist", "SZA")
            ?.build()
            ?: return Result.failure(IllegalArgumentException("Invalid Base URL"))

        return try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(req).await().use { resp ->
                when (resp.code) {
                    in 200..299 -> {
                        val body = resp.body?.string().orEmpty()
                        val ids = extractCandidateTrackIdsFromSearchJson(body, expectedDurationMs = 247_000L)
                        Result.success("חיבור תקין (HTTP ${resp.code}, נמצאו ${ids.size} מזהים)")
                    }
                    401, 403 -> Result.failure(IllegalStateException("מפתח API לא תקין או חסר הרשאה (HTTP ${resp.code})"))
                    else -> Result.failure(IllegalStateException("שגיאת שרת (HTTP ${resp.code})"))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun searchCandidateTrackIds(
        baseUrl: String,
        apiKey: String,
        title: String,
        artist: String,
        durationMs: Long,
        variantLabel: String,
        attempts: MutableList<ProviderAttempt>
    ): List<String> {
        val urlBuilder = "$baseUrl/tracks/search".toHttpUrlOrNull()?.newBuilder() ?: return emptyList()
        urlBuilder.addQueryParameter("title", title)
        if (artist.isNotBlank()) urlBuilder.addQueryParameter("artist", artist)
        if (durationMs > 0L) {
            urlBuilder.addQueryParameter("duration", String.format(java.util.Locale.US, "%.3f", durationMs / 1000.0))
        }

        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .build()

        val startNs = System.nanoTime()
        val queryDesc = "search[$variantLabel]: '$title' - '$artist'"
        return try {
            httpClient.newCall(req).await().use { resp ->
                val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                if (!resp.isSuccessful) {
                    attempts += ProviderAttempt("SpicyLyricsAPI", queryDesc, "HTTP ${resp.code}", elapsed)
                    Log.d(TAG, "$queryDesc -> HTTP ${resp.code}")
                    return emptyList()
                }
                val body = resp.body?.string().orEmpty()
                val ids = extractCandidateTrackIdsFromSearchJson(body, durationMs)
                attempts += ProviderAttempt(
                    "SpicyLyricsAPI",
                    queryDesc,
                    if (ids.isNotEmpty()) "matched ${ids.size} id(s): ${ids.take(2).joinToString()}" else "0 results",
                    elapsed
                )
                ids
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            attempts += ProviderAttempt("SpicyLyricsAPI", queryDesc, "error: ${e.message}", elapsed)
            Log.w(TAG, "$queryDesc error: ${e.message}")
            emptyList()
        }
    }

    private suspend fun fetchLyricsById(
        baseUrl: String,
        apiKey: String,
        trackId: String,
        trackKey: String,
        trackDurationMs: Long,
        attempts: MutableList<ProviderAttempt>
    ): SyncedLyrics? {
        val req = Request.Builder()
            .url("$baseUrl/lyrics/$trackId")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .build()

        val startNs = System.nanoTime()
        val queryDesc = "lyrics/$trackId"
        return try {
            httpClient.newCall(req).await().use { resp ->
                val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                if (!resp.isSuccessful) {
                    attempts += ProviderAttempt("SpicyLyricsAPI", queryDesc, "HTTP ${resp.code}", elapsed)
                    Log.d(TAG, "Lyrics fetch HTTP ${resp.code} for id=$trackId")
                    return null
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) {
                    attempts += ProviderAttempt("SpicyLyricsAPI", queryDesc, "empty body", elapsed)
                    return null
                }
                val parsed = parseSpicyLyricsJson(body, trackKey, trackDurationMs)
                attempts += ProviderAttempt(
                    "SpicyLyricsAPI",
                    queryDesc,
                    if (parsed != null) "HIT ${parsed.precision} (${parsed.lines.size} lines, ${parsed.sourceDetail})"
                    else "unparseable payload",
                    elapsed
                )
                parsed
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            attempts += ProviderAttempt("SpicyLyricsAPI", queryDesc, "error: ${e.message}", elapsed)
            Log.w(TAG, "Lyrics fetch error for id=$trackId: ${e.message}")
            null
        }
    }

    /**
     * Extracts prioritized candidate track IDs from Spicy Lyrics /v1/tracks/search JSON.
     * Supports the official wrapper:
     *   { "Status": 200, "Type": "object", "Body": { "results": [ { "id": { "spotify": "...", "appleMusic": "..." }, "isrc": "...", "durationMs": ..., "tier": "exact", "variants": [...] } ] } }
     * as well as flat legacy shapes.
     */
    internal fun extractCandidateTrackIdsFromSearchJson(
        rawJson: String,
        expectedDurationMs: Long = 0L
    ): List<String> {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val containerObj: JsonObject? = when (root) {
            is JsonObject -> (root["Body"] as? JsonObject) ?: (root["body"] as? JsonObject) ?: root
            else -> null
        }

        val candidates: List<JsonObject> = when {
            root is JsonArray -> root.mapNotNull { it as? JsonObject }
            containerObj != null -> {
                val arr = containerObj["results"]
                    ?: containerObj["tracks"]
                    ?: containerObj["data"]
                    ?: containerObj["items"]
                when (arr) {
                    is JsonArray -> arr.mapNotNull { it as? JsonObject }
                    is JsonObject -> listOf(arr)
                    else -> listOf(containerObj)
                }
            }
            else -> emptyList()
        }

        if (candidates.isEmpty()) return emptyList()

        // Rank results: exact tier first, closest duration match next
        val ranked = candidates.sortedByDescending { item ->
            var score = 0.0
            val tier = (item.stringOrNull("tier") ?: "").lowercase()
            if (tier == "exact") score += 40.0
            else if (tier == "close" || tier == "good") score += 20.0

            val itemDurMs = item.longOrNull("durationMs")
                ?: item.doubleOrNull("duration")?.let { if (it < 3600.0) (it * 1000.0).toLong() else it.toLong() }
            if (itemDurMs != null && expectedDurationMs > 0L) {
                val diffSec = abs(itemDurMs - expectedDurationMs) / 1000.0
                score += (25.0 - diffSec * 2.0).coerceAtLeast(-40.0)
            }
            score
        }

        val ids = LinkedHashSet<String>()
        fun collectIdsFromTrackObj(obj: JsonObject) {
            val idObj = (obj["id"] as? JsonObject) ?: (obj["ids"] as? JsonObject)
            idObj?.stringOrNull("spotify")?.let { ids += it }
            idObj?.stringOrNull("appleMusic")?.let { ids += it }
            idObj?.stringOrNull("isrc")?.let { ids += it }
            obj.stringOrNull("isrc")?.let { ids += it }
            obj.stringOrNull("spotifyId")?.let { ids += it }
            // Only read string "id" if it's a primitive (not an object)
            (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it != "null" }?.let {
                ids += it
            }
        }

        for (item in ranked.take(3)) {
            collectIdsFromTrackObj(item)
            val variants = item["variants"] as? JsonArray
            variants?.forEach { v ->
                (v as? JsonObject)?.let { collectIdsFromTrackObj(it) }
            }
        }

        return ids.take(6)
    }

    internal fun extractBestTrackIdFromSearchJson(rawJson: String): String? =
        extractCandidateTrackIdsFromSearchJson(rawJson).firstOrNull()

    internal fun parseSpicyLyricsJson(
        rawJson: String,
        trackKey: String,
        trackDurationMs: Long = 0L
    ): SyncedLyrics? {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val bodyObj = (root["Body"] ?: root["body"] ?: root["lyrics"] ?: root) as? JsonObject ?: return null

        val typeStr = (bodyObj.stringOrNull("Type") ?: bodyObj.stringOrNull("type") ?: "").lowercase()
        val contentArray = (bodyObj["Content"] ?: bodyObj["content"] ?: bodyObj["Lines"] ?: bodyObj["lines"]) as? JsonArray
            ?: return null

        val upstreamSource = root.stringOrNull("source")
            ?: bodyObj.stringOrNull("source")
            ?: bodyObj.stringOrNull("Source")
            ?: "spicy_lyrics"
        val attributionObj = (root["UploadAttribution"] ?: bodyObj["UploadAttribution"]) as? JsonObject
        val uploaderName = attributionObj?.stringOrNull("displayName")
        val sourceDetail = if (!uploaderName.isNullOrBlank()) {
            "$upstreamSource (community: $uploaderName)"
        } else {
            upstreamSource
        }

        val rawLines = mutableListOf<RawLine>()
        for (element in contentArray) {
            val item = element as? JsonObject ?: continue
            val itemType = (item.stringOrNull("Type") ?: item.stringOrNull("type") ?: "").lowercase()
            if (itemType == "instrumental") continue

            val oppositeAligned = item.boolOrNull("OppositeAligned")
                ?: item.boolOrNull("oppositeAligned")
                ?: false

            // Format A: Nested Vocal object { Lead: { Syllables: [...], StartTime, EndTime }, Background: [...] }
            val leadObj = item["Lead"] as? JsonObject
            if (leadObj != null) {
                parseVocalBlock(leadObj, isBackground = false, oppositeAligned = oppositeAligned)?.let {
                    rawLines += it
                }
                val bgList = (item["Background"] as? JsonArray).orEmpty()
                for (bgEl in bgList) {
                    (bgEl as? JsonObject)?.let { bgObj ->
                        parseVocalBlock(bgObj, isBackground = true, oppositeAligned = oppositeAligned)?.let {
                            rawLines += it
                        }
                    }
                }
                continue
            }

            // Format B: Flat line object { StartTime, EndTime, Text, Syllables: [...], IsBackground }
            val isBg = item.boolOrNull("IsBackground") ?: item.boolOrNull("isBackground") ?: false
            parseVocalBlock(item, isBackground = isBg, oppositeAligned = oppositeAligned)?.let {
                rawLines += it
            }
        }

        if (rawLines.isEmpty()) return null

        val maxTs = rawLines.maxOfOrNull { maxOf(it.startRaw, it.endRaw) } ?: 0.0
        val timestampsAreSeconds = maxTs > 0.0 && maxTs < 3600.0 && (trackDurationMs == 0L || maxTs < trackDurationMs / 20.0)
        val scale = if (timestampsAreSeconds) 1000.0 else 1.0

        val sortedRaw = rawLines.sortedBy { it.startRaw }
        val normalizedLines = sortedRaw.mapIndexed { idx, rl ->
            val startMs = (rl.startRaw * scale).toLong().coerceAtLeast(0L)
            val nextStartMs = sortedRaw.getOrNull(idx + 1)?.let { (it.startRaw * scale).toLong() }
            val rawEndMs = (rl.endRaw * scale).toLong()
            val endMs = when {
                rawEndMs > startMs -> rawEndMs
                nextStartMs != null && nextStartMs > startMs -> nextStartMs
                else -> startMs + 4000L
            }

            val syllables = rl.syllables.map { rs ->
                val sStart = (rs.startRaw * scale).toLong().coerceAtLeast(0L)
                val sEnd = (rs.endRaw * scale).toLong().coerceAtLeast(sStart + 60L)
                LyricSyllable(
                    text = rs.text,
                    startTimeMs = sStart,
                    endTimeMs = sEnd,
                    isPartOfWord = rs.isPartOfWord
                )
            }

            val assembledText = rl.text.ifBlank {
                buildString {
                    syllables.forEachIndexed { i, syl ->
                        append(syl.text)
                        if (!syl.isPartOfWord && i < syllables.lastIndex && !syl.text.endsWith(" ")) {
                            append(' ')
                        }
                    }
                }.trim()
            }

            LyricLine(
                text = assembledText,
                startTimeMs = startMs,
                endTimeMs = endMs,
                syllables = syllables,
                isBackground = rl.isBackground,
                isOppositeAligned = rl.oppositeAligned
            )
        }.filter { it.text.isNotBlank() }

        if (normalizedLines.isEmpty()) return null

        val precision = when {
            typeStr.contains("syllable") || normalizedLines.any { it.hasSyllables } -> SyncPrecision.SYLLABLE
            typeStr.contains("static") -> SyncPrecision.STATIC
            else -> SyncPrecision.LINE
        }

        return SyncedLyrics(
            trackKey = trackKey,
            precision = precision,
            source = LyricsSource.SPICY_API,
            lines = normalizedLines,
            sourceDetail = sourceDetail
        )
    }

    private fun parseVocalBlock(
        obj: JsonObject,
        isBackground: Boolean,
        oppositeAligned: Boolean
    ): RawLine? {
        val syllablesArray = (obj["Syllables"] ?: obj["syllables"]) as? JsonArray
        val parsedSyllables = mutableListOf<RawSyllable>()
        if (syllablesArray != null) {
            for (sEl in syllablesArray) {
                val sObj = sEl as? JsonObject ?: continue
                val txt = sObj.stringOrNull("Text") ?: sObj.stringOrNull("text") ?: continue
                val sStart = sObj.doubleOrNull("StartTime") ?: sObj.doubleOrNull("startTime") ?: 0.0
                val sEnd = sObj.doubleOrNull("EndTime") ?: sObj.doubleOrNull("endTime") ?: sStart
                val isPart = sObj.boolOrNull("IsPartOfWord") ?: sObj.boolOrNull("isPartOfWord") ?: false
                parsedSyllables += RawSyllable(txt, sStart, sEnd, isPart)
            }
        }

        val text = obj.stringOrNull("Text") ?: obj.stringOrNull("text") ?: ""
        if (text.isBlank() && parsedSyllables.isEmpty()) return null

        val startRaw = obj.doubleOrNull("StartTime")
            ?: obj.doubleOrNull("startTime")
            ?: parsedSyllables.firstOrNull()?.startRaw
            ?: 0.0
        val endRaw = obj.doubleOrNull("EndTime")
            ?: obj.doubleOrNull("endTime")
            ?: parsedSyllables.lastOrNull()?.endRaw
            ?: startRaw

        return RawLine(
            text = text,
            startRaw = startRaw,
            endRaw = endRaw,
            syllables = parsedSyllables,
            isBackground = isBackground,
            oppositeAligned = oppositeAligned
        )
    }

    private data class RawSyllable(
        val text: String,
        val startRaw: Double,
        val endRaw: Double,
        val isPartOfWord: Boolean
    )

    private data class RawLine(
        val text: String,
        val startRaw: Double,
        val endRaw: Double,
        val syllables: List<RawSyllable>,
        val isBackground: Boolean,
        val oppositeAligned: Boolean
    )

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it != "null" }

    private fun JsonObject.doubleOrNull(key: String): Double? =
        this[key]?.jsonPrimitive?.doubleOrNull

    private fun JsonObject.longOrNull(key: String): Long? =
        this[key]?.jsonPrimitive?.longOrNull

    private fun JsonObject.boolOrNull(key: String): Boolean? =
        this[key]?.jsonPrimitive?.booleanOrNull
}
