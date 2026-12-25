package com.spicylyrics.aa.lyrics

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Free, zero-API-key word/syllable-synced TTML lyrics provider backed by Better Lyrics / Boidu
 * endpoints with circuit-breaker host tracking and fast 404 short-circuiting.
 */
class BetterLyricsProvider(
    private val httpClient: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        private const val TAG = "BetterLyricsProvider"

        private val ENDPOINTS = listOf(
            "https://lyrics-api.boidu.dev/getLyrics",
            "https://api.betterlyrics.org/getLyrics"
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
            var variantNotFoundOnHealthyHost = false
            for (endpoint in ENDPOINTS) {
                currentCoroutineContext().ensureActive()
                val hostLabel = endpoint.substringAfter("https://").substringBefore("/")
                if (!ProviderCircuitBreaker.isHealthy(hostLabel)) continue

                val urlBuilder = endpoint.toHttpUrlOrNull()?.newBuilder() ?: continue
                urlBuilder.addQueryParameter("s", variant.title)
                if (variant.artist.isNotBlank()) urlBuilder.addQueryParameter("a", variant.artist)
                if (variant.album.isNotBlank()) urlBuilder.addQueryParameter("al", variant.album)
                if (durationSec != null) urlBuilder.addQueryParameter("d", durationSec.toString())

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
                            attempts += ProviderAttempt("BetterLyrics", queryDesc, "HTTP 404", elapsed)
                            variantNotFoundOnHealthyHost = true
                            return@use
                        }
                        if (!resp.isSuccessful) {
                            if (resp.code >= 500) ProviderCircuitBreaker.markUnhealthy(hostLabel)
                            attempts += ProviderAttempt("BetterLyrics", queryDesc, "HTTP ${resp.code}", elapsed)
                            return@use
                        }
                        ProviderCircuitBreaker.markHealthy(hostLabel)
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank()) {
                            attempts += ProviderAttempt("BetterLyrics", queryDesc, "empty body", elapsed)
                            return@use
                        }
                        val parsed = parseResponseJson(body, trackKey, durationMs, hostLabel)
                        if (parsed != null && parsed.lines.isNotEmpty()) {
                            attempts += ProviderAttempt(
                                "BetterLyrics",
                                queryDesc,
                                "HIT ${parsed.precision} (${parsed.lines.size} lines, ${parsed.sourceDetail})",
                                elapsed
                            )
                            return parsed
                        } else {
                            attempts += ProviderAttempt("BetterLyrics", queryDesc, "no lyrics in payload", elapsed)
                            variantNotFoundOnHealthyHost = true
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
                    val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                    ProviderCircuitBreaker.markUnhealthy(hostLabel)
                    attempts += ProviderAttempt("BetterLyrics", queryDesc, "error: ${e.message}", elapsed)
                    Log.d(TAG, "$queryDesc failed: ${e.message}")
                }

                if (variantNotFoundOnHealthyHost) break
            }
        }
        return null
    }

    internal fun parseResponseJson(
        rawJson: String,
        trackKey: String,
        durationMs: Long,
        hostLabel: String = "betterlyrics"
    ): SyncedLyrics? {
        val trimmed = rawJson.trim()
        if (trimmed.startsWith("<")) {
            return TtmlParser.parse(trimmed, trackKey, LyricsSource.BETTER_LYRICS, "$hostLabel-ttml")
        }

        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val dataObj = (root["data"] as? JsonObject) ?: root

        val ttmlField = dataObj.stringOrNull("ttml")
            ?: dataObj.stringOrNull("lyrics")
            ?: root.stringOrNull("ttml")
            ?: root.stringOrNull("lyrics")
            ?: return null

        val sourceMeta = dataObj.stringOrNull("source")
            ?: root.stringOrNull("source")
            ?: hostLabel

        TtmlParser.parse(ttmlField, trackKey, LyricsSource.BETTER_LYRICS, "$sourceMeta-ttml")?.let {
            return it
        }

        return LrcParser.parse(ttmlField, trackKey, LyricsSource.BETTER_LYRICS, durationMs)
            ?.copy(sourceDetail = "$sourceMeta-lrc")
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it != "null" }
}
