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
 * Free, zero-API-key word/syllable-synced lyrics provider backed by LyricsPlus (KPOE) mirrors.
 *
 * v1.4 Speed & Sync Upgrades:
 *  - Fixes HTTP 404 handling to break out of mirror loop immediately (no redundant 3x mirror calls).
 *  - Uses ProviderCircuitBreaker so timed-out/unreachable mirrors are skipped for 10 minutes.
 *  - Validates returned track duration against playing track duration to avoid wrong-edit sync drift.
 */
class LyricsPlusProvider(
    private val httpClient: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        private const val TAG = "LyricsPlusProvider"
        private const val MAX_DURATION_DRIFT_MS = 10_000L

        private val MIRRORS = listOf(
            "https://lyricsplus.atomix.one/v2/lyrics/get",
            "https://lyricsplus.binimum.org/v2/lyrics/get",
            "https://lyricsplus-seven.vercel.app/v2/lyrics/get"
        )
    }

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        trackKey: String,
        attempts: MutableList<ProviderAttempt> = mutableListOf()
    ): SyncedLyrics? {
        val durationSec = (durationMs / 1000L).takeIf { it > 0L }
        val variants = TrackQueryNormalizer.buildVariants(title, artist, album)

        for (variant in variants) {
            currentCoroutineContext().ensureActive()
            var variantNotFoundOnHealthyMirror = false
            for (mirror in MIRRORS) {
                currentCoroutineContext().ensureActive()
                val hostLabel = mirror.substringAfter("https://").substringBefore("/")
                if (!ProviderCircuitBreaker.isHealthy(hostLabel)) continue

                val urlBuilder = mirror.toHttpUrlOrNull()?.newBuilder() ?: continue
                urlBuilder.addQueryParameter("title", variant.title)
                if (variant.artist.isNotBlank()) urlBuilder.addQueryParameter("artist", variant.artist)
                if (variant.album.isNotBlank()) urlBuilder.addQueryParameter("album", variant.album)
                if (durationSec != null) urlBuilder.addQueryParameter("duration", durationSec.toString())
                urlBuilder.addQueryParameter("source", "apple,lyricsplus,musixmatch,spotify")

                val req = Request.Builder()
                    .url(urlBuilder.build())
                    .header("User-Agent", "SpicyLyricsAA/1.6 (Android Auto)")
                    .header("Accept", "application/json")
                    .build()

                val queryDesc = "$hostLabel[${variant.label}]: '${variant.title}' - '${variant.artist}'"
                val startNs = System.nanoTime()

                try {
                    httpClient.newCall(req).await().use { resp ->
                        val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                        if (resp.code == 404) {
                            ProviderCircuitBreaker.markHealthy(hostLabel)
                            attempts += ProviderAttempt("LyricsPlus", queryDesc, "HTTP 404", elapsed)
                            variantNotFoundOnHealthyMirror = true
                            return@use
                        }
                        if (!resp.isSuccessful) {
                            if (resp.code >= 500) ProviderCircuitBreaker.markUnhealthy(hostLabel)
                            attempts += ProviderAttempt("LyricsPlus", queryDesc, "HTTP ${resp.code}", elapsed)
                            return@use
                        }
                        ProviderCircuitBreaker.markHealthy(hostLabel)
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank()) {
                            attempts += ProviderAttempt("LyricsPlus", queryDesc, "empty body", elapsed)
                            return@use
                        }
                        val parsed = parseLyricsPlusJson(body, trackKey, expectedDurationMs = durationMs)
                        if (parsed != null && parsed.lines.isNotEmpty()) {
                            attempts += ProviderAttempt(
                                "LyricsPlus",
                                queryDesc,
                                "HIT ${parsed.precision} (${parsed.lines.size} lines, ${parsed.sourceDetail})",
                                elapsed
                            )
                            return parsed
                        } else {
                            attempts += ProviderAttempt("LyricsPlus", queryDesc, "rejected (0 lines or duration mismatch)", elapsed)
                            variantNotFoundOnHealthyMirror = true
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
                    val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                    ProviderCircuitBreaker.markUnhealthy(hostLabel)
                    attempts += ProviderAttempt("LyricsPlus", queryDesc, "error: ${e.message}", elapsed)
                    Log.d(TAG, "$queryDesc failed: ${e.message}")
                }

                // Healthy mirror already returned 404 for this query -> don't hit other mirrors with the same query!
                if (variantNotFoundOnHealthyMirror) break
            }
        }

        return null
    }

    internal fun parseLyricsPlusJson(
        rawJson: String,
        trackKey: String,
        expectedDurationMs: Long = 0L
    ): SyncedLyrics? {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val array = (root["lyrics"] ?: root["lines"]) as? JsonArray ?: return null

        val metadataObj = root["metadata"] as? JsonObject
        val returnedDurationMs = (root.longOrNull("duration") ?: metadataObj?.longOrNull("duration"))?.let {
            if (it in 1L..3600L) it * 1000L else it
        }
        if (expectedDurationMs > 0L && returnedDurationMs != null && returnedDurationMs > 0L) {
            if (abs(returnedDurationMs - expectedDurationMs) > MAX_DURATION_DRIFT_MS) {
                Log.d(TAG, "Duration mismatch rejected: expected=${expectedDurationMs}ms got=${returnedDurationMs}ms")
                return null
            }
        }

        val upstreamProvider = root.stringOrNull("provider")
            ?: metadataObj?.stringOrNull("source")
            ?: "lyricsplus"

        val lines = mutableListOf<LyricLine>()
        var hasAnySyllables = false

        for (i in array.indices) {
            val obj = array[i] as? JsonObject ?: continue
            val text = obj.stringOrNull("text") ?: ""
            val startMs = obj.millisOrNull("time") ?: obj.millisOrNull("startTimeMs") ?: 0L
            val durationMs = obj.millisOrNull("duration")
            val explicitEndMs = obj.millisOrNull("endTimeMs")
            val endMs = when {
                explicitEndMs != null && explicitEndMs > startMs -> explicitEndMs
                durationMs != null && durationMs > 0L -> startMs + durationMs
                else -> startMs + 3800L
            }

            val elementObj = obj["element"] as? JsonObject
            val isBg = elementObj?.boolOrNull("isBackground")
                ?: obj.boolOrNull("isBackground")
                ?: false
            val singer = elementObj?.stringOrNull("singer") ?: ""
            val isOpposite = singer.equals("v2", ignoreCase = true) ||
                singer.equals("right", ignoreCase = true)

            val sylArray = (obj["syllabus"] ?: obj["words"]) as? JsonArray
            val syllables = mutableListOf<LyricSyllable>()
            if (sylArray != null) {
                for (sEl in sylArray) {
                    val sObj = sEl as? JsonObject ?: continue
                    val sText = sObj.stringOrNull("text") ?: continue
                    val sStart = sObj.millisOrNull("time") ?: sObj.millisOrNull("startTimeMs") ?: startMs
                    val sDur = sObj.millisOrNull("duration")
                    val sEnd = sObj.millisOrNull("endTimeMs")
                        ?: (if (sDur != null && sDur > 0L) sStart + sDur else sStart + 180L)
                    val isPart = sObj.boolOrNull("isPartOfWord") ?: !sText.endsWith(" ")
                    syllables += LyricSyllable(
                        text = sText,
                        startTimeMs = sStart,
                        endTimeMs = sEnd.coerceAtLeast(sStart + 50L),
                        isPartOfWord = isPart
                    )
                }
            }

            if (syllables.isNotEmpty()) hasAnySyllables = true

            val resolvedText = text.ifBlank {
                syllables.joinToString("") { it.text }.trim()
            }
            if (resolvedText.isBlank()) continue

            lines += LyricLine(
                text = resolvedText,
                startTimeMs = startMs,
                endTimeMs = endMs.coerceAtLeast(syllables.lastOrNull()?.endTimeMs ?: (startMs + 250L)),
                syllables = syllables,
                isBackground = isBg,
                isOppositeAligned = isOpposite
            )
        }

        if (lines.isEmpty()) return null

        val syncType = (root.stringOrNull("type") ?: root.stringOrNull("syncType") ?: "").lowercase()
        val precision = when {
            syncType.contains("unsync") || syncType.contains("plain") || syncType.contains("static") || syncType == "none" ->
                SyncPrecision.STATIC
            hasAnySyllables || syncType.contains("word") || syncType.contains("syllable") ->
                SyncPrecision.SYLLABLE
            else -> SyncPrecision.LINE
        }

        val rawParsed = SyncedLyrics(
            trackKey = trackKey,
            precision = precision,
            source = LyricsSource.LYRICS_PLUS,
            lines = lines.sortedBy { it.startTimeMs },
            sourceDetail = upstreamProvider
        )
        return LyricsSyncValidator.validateAndNormalize(rawParsed, expectedDurationMs)
    }

    private fun JsonObject.millisOrNull(key: String): Long? {
        val prim = this[key]?.jsonPrimitive ?: return null
        return prim.longOrNull ?: prim.doubleOrNull?.toLong()
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it != "null" }

    private fun JsonObject.longOrNull(key: String): Long? =
        this[key]?.jsonPrimitive?.longOrNull

    private fun JsonObject.boolOrNull(key: String): Boolean? =
        this[key]?.jsonPrimitive?.booleanOrNull
}
