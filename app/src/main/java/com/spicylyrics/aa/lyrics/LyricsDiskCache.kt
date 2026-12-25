package com.spicylyrics.aa.lyrics

import android.content.Context
import android.util.LruCache
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Two-tier (in-memory LRU + local disk JSON) lyrics cache with:
 *  - 28-day TTL (compliant with Spicy Lyrics' 30-day data-retention policy).
 *  - Cache key versioning + Spicy API key fingerprint so adding a Spicy key or upgrading providers
 *    never stays stuck on older lower-precision cached entries.
 */
class LyricsDiskCache(context: Context) {

    companion object {
        private const val SCHEMA_VERSION = 4
        private val MAX_AGE_MS = TimeUnit.DAYS.toMillis(28)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val cacheDir = File(context.cacheDir, "spicy_lyrics_cache").apply { mkdirs() }
    private val memoryCache = LruCache<String, SyncedLyrics>(64)

    fun get(trackKey: String, spicyKeyActive: Boolean): SyncedLyrics? {
        val scopedKey = scopedKey(trackKey, spicyKeyActive)
        memoryCache.get(scopedKey)?.let { cached ->
            if (!isExpired(cached)) return cached
            memoryCache.remove(scopedKey)
        }

        val file = fileFor(scopedKey)
        if (!file.exists()) return null

        return try {
            val parsed = json.decodeFromString<SyncedLyrics>(file.readText())
            if (isExpired(parsed)) {
                file.delete()
                null
            } else {
                memoryCache.put(scopedKey, parsed)
                parsed
            }
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    fun put(lyrics: SyncedLyrics, spicyKeyActive: Boolean) {
        val scopedKey = scopedKey(lyrics.trackKey, spicyKeyActive)
        memoryCache.put(scopedKey, lyrics)
        try {
            fileFor(scopedKey).writeText(json.encodeToString(lyrics))
        } catch (_: Exception) {
        }
    }

    fun clearAll() {
        memoryCache.evictAll()
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    private fun scopedKey(trackKey: String, spicyKeyActive: Boolean): String =
        "v$SCHEMA_VERSION|spicy=$spicyKeyActive|$trackKey"

    private fun isExpired(lyrics: SyncedLyrics): Boolean =
        System.currentTimeMillis() - lyrics.fetchedAtEpochMs > MAX_AGE_MS

    private fun fileFor(scopedKey: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(scopedKey.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return File(cacheDir, "$hash.json")
    }
}
