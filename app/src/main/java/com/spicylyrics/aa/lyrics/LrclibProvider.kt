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
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.abs

/**
 * Open, reliable LRCLIB (https://lrclib.net) provider.
 * Uses TrackQueryNormalizer variants + broad free-text fallback for high coverage across
 * international, indie, collaborative ("feat."), and Hebrew tracks.
 */
class LrclibProvider(
    private val httpClient: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        private const val TAG = "LrclibProvider"
        private const val HOST_LABEL = "lrclib.net"
        private const val USER_AGENT = "SpicyLyricsAA/1.6.0 (https://github.com/spicy-lyrics-aa)"
    }

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        trackKey: String,
        attempts: MutableList<ProviderAttempt> = mutableListOf()
    ): SyncedLyrics? {
        if (!ProviderCircuitBreaker.isHealthy(HOST_LABEL)) return null

        val variants = TrackQueryNormalizer.buildVariants(title, artist, album)
        var staticFallback: SyncedLyrics? = null

        // 1. Exact metadata match (/api/get) on primary variants
        for (variant in variants.take(2)) {
            currentCoroutineContext().ensureActive()
            if (!ProviderCircuitBreaker.isHealthy(HOST_LABEL)) return staticFallback
            val exact = fetchExact(variant, durationMs, trackKey, attempts)
            if (exact != null) {
                if (exact.precision != SyncPrecision.STATIC) return exact
                if (staticFallback == null) staticFallback = exact
            }
        }

        // 2. Structured search (/api/search?track_name=...&artist_name=...) across variants
        for (variant in variants) {
            currentCoroutineContext().ensureActive()
            if (!ProviderCircuitBreaker.isHealthy(HOST_LABEL)) return staticFallback
            val searched = fetchStructuredSearch(variant, durationMs, trackKey, attempts)
            if (searched != null) {
                if (searched.precision != SyncPrecision.STATIC) return searched
                if (staticFallback == null) staticFallback = searched
            }
        }

        // 3. Broad query search (/api/search?q=cleanTitle primaryArtist) — recovers tricky/Hebrew matches
        val cleanest = variants.getOrNull(1) ?: variants.firstOrNull()
        if (cleanest != null && ProviderCircuitBreaker.isHealthy(HOST_LABEL)) {
            currentCoroutineContext().ensureActive()
            val q = listOf(cleanest.title, cleanest.artist).filter { it.isNotBlank() }.joinToString(" ")
            val broad = fetchBroadQuerySearch(q, durationMs, trackKey, attempts)
            if (broad != null) {
                if (broad.precision != SyncPrecision.STATIC) return broad
                if (staticFallback == null) staticFallback = broad
            }
        }

        return staticFallback
    }

    private suspend fun fetchExact(
        variant: TrackQueryNormalizer.QueryVariant,
        durationMs: Long,
        trackKey: String,
        attempts: MutableList<ProviderAttempt>
    ): SyncedLyrics? {
        val urlBuilder = "https://lrclib.net/api/get".toHttpUrlOrNull()?.newBuilder() ?: return null
        urlBuilder.addQueryParameter("track_name", variant.title)
        if (variant.artist.isNotBlank()) urlBuilder.addQueryParameter("artist_name", variant.artist)
        if (variant.album.isNotBlank()) urlBuilder.addQueryParameter("album_name", variant.album)
        if (durationMs > 0L) urlBuilder.addQueryParameter("duration", (durationMs / 1000L).toString())

        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        val queryDesc = "get[${variant.label}]: '${variant.title}' - '${variant.artist}'"
        val startNs = System.nanoTime()
        return try {
            httpClient.newCall(req).await().use { resp ->
                val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                if (!resp.isSuccessful) {
                    if (resp.code >= 500) ProviderCircuitBreaker.markUnhealthy(HOST_LABEL)
                    else ProviderCircuitBreaker.markHealthy(HOST_LABEL)
                    attempts += ProviderAttempt("LRCLIB", queryDesc, "HTTP ${resp.code}", elapsed)
                    return null
                }
                ProviderCircuitBreaker.markHealthy(HOST_LABEL)
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
                val parsed = parseLrclibObject(obj, trackKey, durationMs)
                attempts += ProviderAttempt(
                    "LRCLIB",
                    queryDesc,
                    if (parsed != null) "HIT ${parsed.precision} (${parsed.lines.size} lines)" else "empty",
                    elapsed
                )
                parsed
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            ProviderCircuitBreaker.markUnhealthy(HOST_LABEL)
            attempts += ProviderAttempt("LRCLIB", queryDesc, "error: ${e.message}", elapsed)
            Log.d(TAG, "$queryDesc failed: ${e.message}")
            null
        }
    }

    private suspend fun fetchStructuredSearch(
        variant: TrackQueryNormalizer.QueryVariant,
        durationMs: Long,
        trackKey: String,
        attempts: MutableList<ProviderAttempt>
    ): SyncedLyrics? {
        val urlBuilder = "https://lrclib.net/api/search".toHttpUrlOrNull()?.newBuilder() ?: return null
        urlBuilder.addQueryParameter("track_name", variant.title)
        if (variant.artist.isNotBlank()) urlBuilder.addQueryParameter("artist_name", variant.artist)
        return executeSearchRequest(
            url = urlBuilder.build().toString(),
            queryDesc = "search[${variant.label}]: '${variant.title}' - '${variant.artist}'",
            durationMs = durationMs,
            trackKey = trackKey,
            attempts = attempts
        )
    }

    private suspend fun fetchBroadQuerySearch(
        query: String,
        durationMs: Long,
        trackKey: String,
        attempts: MutableList<ProviderAttempt>
    ): SyncedLyrics? {
        val urlBuilder = "https://lrclib.net/api/search".toHttpUrlOrNull()?.newBuilder() ?: return null
        urlBuilder.addQueryParameter("q", query)
        return executeSearchRequest(
            url = urlBuilder.build().toString(),
            queryDesc = "search[q]: '$query'",
            durationMs = durationMs,
            trackKey = trackKey,
            attempts = attempts
        )
    }

    private suspend fun executeSearchRequest(
        url: String,
        queryDesc: String,
        durationMs: Long,
        trackKey: String,
        attempts: MutableList<ProviderAttempt>
    ): SyncedLyrics? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        val startNs = System.nanoTime()
        return try {
            httpClient.newCall(req).await().use { resp ->
                val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                if (!resp.isSuccessful) {
                    if (resp.code >= 500) ProviderCircuitBreaker.markUnhealthy(HOST_LABEL)
                    else ProviderCircuitBreaker.markHealthy(HOST_LABEL)
                    attempts += ProviderAttempt("LRCLIB", queryDesc, "HTTP ${resp.code}", elapsed)
                    return null
                }
                ProviderCircuitBreaker.markHealthy(HOST_LABEL)
                val body = resp.body?.string().orEmpty()
                val arr = runCatching { json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return null
                val targetSec = durationMs / 1000.0

                val best = arr.mapNotNull { it as? JsonObject }
                    .sortedByDescending { item ->
                        var score = 0.0
                        val hasSynced = !item.stringOrNull("syncedLyrics").isNullOrBlank()
                        if (hasSynced) score += 100.0
                        val itemDur = item["duration"]?.jsonPrimitive?.doubleOrNull
                        if (itemDur != null && targetSec > 0.0) {
                            val diff = abs(itemDur - targetSec)
                            score += (30.0 - diff).coerceAtLeast(-40.0)
                        }
                        score
                    }
                    .firstOrNull()

                if (best == null) {
                    attempts += ProviderAttempt("LRCLIB", queryDesc, "0 results", elapsed)
                    return null
                }

                val parsed = parseLrclibObject(best, trackKey, durationMs)
                attempts += ProviderAttempt(
                    "LRCLIB",
                    queryDesc,
                    if (parsed != null) "HIT ${parsed.precision} (${parsed.lines.size} lines)" else "no lyrics",
                    elapsed
                )
                parsed
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            ProviderCircuitBreaker.markUnhealthy(HOST_LABEL)
            attempts += ProviderAttempt("LRCLIB", queryDesc, "error: ${e.message}", elapsed)
            Log.d(TAG, "$queryDesc failed: ${e.message}")
            null
        }
    }

    private fun parseLrclibObject(
        obj: JsonObject,
        trackKey: String,
        durationMs: Long
    ): SyncedLyrics? {
        val synced = obj.stringOrNull("syncedLyrics")
        if (!synced.isNullOrBlank()) {
            LrcParser.parse(synced, trackKey, LyricsSource.LRCLIB, durationMs)?.let {
                return it.copy(sourceDetail = "lrclib-synced")
            }
        }
        val plain = obj.stringOrNull("plainLyrics")
        if (!plain.isNullOrBlank()) {
            return LrcParser.parsePlainText(plain, trackKey, LyricsSource.LRCLIB)
                ?.copy(sourceDetail = "lrclib-plain")
        }
        return null
    }

    internal fun cleanTrackTitle(title: String): String = TrackQueryNormalizer.cleanTitle(title)

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it != "null" }
}
