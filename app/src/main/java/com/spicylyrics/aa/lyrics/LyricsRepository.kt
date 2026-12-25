package com.spicylyrics.aa.lyrics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.Log
import com.spicylyrics.aa.data.AppSettings
import com.spicylyrics.aa.media.NowPlayingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * High-speed PARALLEL lyrics repository (v1.6):
 *  - Fires all enabled providers concurrently using truly cancellable OkHttp Call.await() so
 *    losing providers immediately abort in-flight sockets when a winner arrives or track skips.
 *  - Shares base OkHttpClient ConnectionPool & Dispatcher with MediaSessionTracker.
 *  - Short 30-min in-memory Negative Cache avoids re-hammering all providers for no-lyrics tracks
 *    during the same drive (cleared on manual refresh or clearCache).
 */
class LyricsRepository(
    context: Context,
    baseHttpClient: OkHttpClient = OkHttpClient()
) {

    companion object {
        private const val TAG = "LyricsPipeline"
        private const val TOTAL_FETCH_BUDGET_MS = 5_500L
        private const val WORD_SYNC_GRACE_AFTER_LINE_MS = 1_800L
        internal val NEGATIVE_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(30)
    }

    private val httpClient = baseHttpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val cache = LyricsDiskCache(context)
    private val negativeCache = ConcurrentHashMap<String, Long>()
    private val spicyApi = SpicyLyricsApiProvider(httpClient)
    private val lyricsPlus = LyricsPlusProvider(httpClient)
    private val betterLyrics = BetterLyricsProvider(httpClient)
    private val lrclib = LrclibProvider(httpClient)

    private val _lyricsState = MutableStateFlow<LyricsLoadState>(LyricsLoadState.Idle)
    val lyricsState: StateFlow<LyricsLoadState> = _lyricsState.asStateFlow()

    private val _lastDiagnostics = MutableStateFlow<LyricsFetchDiagnostics?>(null)
    val lastDiagnostics: StateFlow<LyricsFetchDiagnostics?> = _lastDiagnostics.asStateFlow()

    @Volatile
    private var lastRequestedKey: String = ""

    private data class ProviderOutcome(
        val priority: Int,
        val lyrics: SyncedLyrics?
    )

    suspend fun loadLyricsForTrack(
        track: NowPlayingState,
        settings: AppSettings,
        forceRefresh: Boolean = false
    ) {
        if (!track.hasTrack) {
            lastRequestedKey = ""
            _lyricsState.value = LyricsLoadState.Idle
            return
        }

        if (track.isDemo) {
            val demo = DemoContentProvider.demoLyrics()
            _lyricsState.value = LyricsLoadState.Ready(demo)
            _lastDiagnostics.value = LyricsFetchDiagnostics(
                trackTitle = track.title,
                trackArtist = track.artist,
                durationMs = track.durationMs,
                fromCache = false,
                winningSource = demo.source.badgeLabel,
                sourceDetail = "built-in demo",
                precision = demo.precision,
                attempts = listOf(ProviderAttempt("Demo", "Open Arms", "HIT SYLLABLE", 0L))
            )
            return
        }

        val key = track.trackKey
        if (!forceRefresh && key == lastRequestedKey && _lyricsState.value is LyricsLoadState.Ready) {
            return
        }
        lastRequestedKey = key

        val spicyKeyActive = settings.enableSpicyApi && settings.spicyApiKey.isNotBlank()
        val negKey = "$spicyKeyActive|$key"

        if (forceRefresh) {
            negativeCache.remove(negKey)
        } else {
            cache.get(key, spicyKeyActive)?.let { cached ->
                _lyricsState.value = LyricsLoadState.Ready(cached)
                val diag = LyricsFetchDiagnostics(
                    trackTitle = track.title,
                    trackArtist = track.artist,
                    durationMs = track.durationMs,
                    fromCache = true,
                    winningSource = cached.source.badgeLabel,
                    sourceDetail = cached.sourceDetail,
                    precision = cached.precision,
                    attempts = listOf(
                        ProviderAttempt(
                            provider = "Cache",
                            query = key,
                            outcome = "HIT ${cached.source.badgeLabel} (${cached.precision}, ${cached.sourceDetail})",
                            elapsedMs = 0L
                        )
                    )
                )
                _lastDiagnostics.value = diag
                logDiagnostics(diag)
                return
            }

            if (isNegativelyCached(negKey)) {
                val diag = LyricsFetchDiagnostics(
                    trackTitle = track.title,
                    trackArtist = track.artist,
                    durationMs = track.durationMs,
                    fromCache = true,
                    winningSource = null,
                    sourceDetail = null,
                    precision = null,
                    attempts = listOf(
                        ProviderAttempt(
                            provider = "NegativeCache",
                            query = key,
                            outcome = "cached MISS (skipping network for 30m)",
                            elapsedMs = 0L
                        )
                    )
                )
                _lastDiagnostics.value = diag
                logDiagnostics(diag)
                _lyricsState.value = LyricsLoadState.NotFound(
                    trackKey = key,
                    reason = "לא נמצאו מילים מסונכרנות לשיר זה"
                )
                return
            }
        }

        _lyricsState.value = LyricsLoadState.Loading(key)

        val attempts = Collections.synchronizedList(mutableListOf<ProviderAttempt>())
        val fetched = withContext(Dispatchers.IO) {
            fetchInParallel(track, settings, spicyKeyActive, key, attempts)
        }

        if (lastRequestedKey != key) return

        val diag = LyricsFetchDiagnostics(
            trackTitle = track.title,
            trackArtist = track.artist,
            durationMs = track.durationMs,
            fromCache = false,
            winningSource = fetched?.source?.badgeLabel,
            sourceDetail = fetched?.sourceDetail,
            precision = fetched?.precision,
            attempts = synchronized(attempts) { attempts.toList() }
        )
        _lastDiagnostics.value = diag
        logDiagnostics(diag)

        if (fetched != null) {
            negativeCache.remove(negKey)
            if (fetched.precision != SyncPrecision.STATIC) {
                cache.put(fetched, spicyKeyActive)
            }
            _lyricsState.value = LyricsLoadState.Ready(fetched)
        } else {
            markNegativeCache(negKey)
            _lyricsState.value = LyricsLoadState.NotFound(
                trackKey = key,
                reason = "לא נמצאו מילים מסונכרנות לשיר זה"
            )
        }
    }

    internal fun isNegativelyCached(negKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = negativeCache[negKey] ?: return false
        if (nowMs >= until) {
            negativeCache.remove(negKey)
            return false
        }
        return true
    }

    internal fun markNegativeCache(negKey: String, nowMs: Long = System.currentTimeMillis()) {
        if (negativeCache.size > 256) {
            negativeCache.entries.removeIf { it.value <= nowMs }
        }
        negativeCache[negKey] = nowMs + NEGATIVE_CACHE_TTL_MS
    }

    internal fun clearNegativeCacheEntry(negKey: String) {
        negativeCache.remove(negKey)
    }

    private suspend fun fetchInParallel(
        track: NowPlayingState,
        settings: AppSettings,
        spicyKeyActive: Boolean,
        key: String,
        attempts: MutableList<ProviderAttempt>
    ): SyncedLyrics? {
        var bestResult: SyncedLyrics? = null
        var bestScore = -1

        fun scoreOf(lyrics: SyncedLyrics, priority: Int): Int {
            val precisionScore = when (lyrics.precision) {
                SyncPrecision.SYLLABLE -> 300
                SyncPrecision.LINE -> 200
                SyncPrecision.STATIC -> 100
            }
            return precisionScore + (10 - priority)
        }

        withTimeoutOrNull(TOTAL_FETCH_BUDGET_MS) {
            coroutineScope {
                val results = Channel<ProviderOutcome>(Channel.UNLIMITED)
                var launchedCount = 0

                fun launchProvider(priority: Int, block: suspend () -> SyncedLyrics?) {
                    launchedCount++
                    launch {
                        val res = try {
                            block()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        results.trySend(ProviderOutcome(priority, res))
                    }
                }

                // Launch all enabled providers concurrently!
                if (spicyKeyActive) {
                    launchProvider(priority = 1) {
                        val local = mutableListOf<ProviderAttempt>()
                        val r = spicyApi.fetchLyrics(
                            apiKey = settings.spicyApiKey,
                            baseUrl = settings.spicyApiBaseUrl,
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            durationMs = track.durationMs,
                            spotifyTrackId = track.spotifyTrackId,
                            trackKey = key,
                            attempts = local
                        )
                        attempts.addAll(local)
                        r
                    }
                } else if (settings.enableSpicyApi) {
                    attempts += ProviderAttempt("SpicyLyricsAPI", "skipped", "no API key configured", 0L)
                }

                if (settings.enableLyricsPlus) {
                    launchProvider(priority = 2) {
                        val local = mutableListOf<ProviderAttempt>()
                        val r = lyricsPlus.fetchLyrics(
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            durationMs = track.durationMs,
                            trackKey = key,
                            attempts = local
                        )
                        attempts.addAll(local)
                        r
                    }
                }

                if (settings.enableBetterLyrics) {
                    launchProvider(priority = 3) {
                        val local = mutableListOf<ProviderAttempt>()
                        val r = betterLyrics.fetchLyrics(
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            durationMs = track.durationMs,
                            trackKey = key,
                            attempts = local
                        )
                        attempts.addAll(local)
                        r
                    }
                }

                if (settings.enableLrclib) {
                    launchProvider(priority = 4) {
                        val local = mutableListOf<ProviderAttempt>()
                        val r = lrclib.fetchLyrics(
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            durationMs = track.durationMs,
                            trackKey = key,
                            attempts = local
                        )
                        attempts.addAll(local)
                        r
                    }
                }

                var completed = 0
                var firstLineHitRealtimeMs = 0L

                while (completed < launchedCount) {
                    val waitMs = if (firstLineHitRealtimeMs > 0L) {
                        val elapsed = SystemClock.elapsedRealtime() - firstLineHitRealtimeMs
                        (WORD_SYNC_GRACE_AFTER_LINE_MS - elapsed).coerceAtLeast(1L)
                    } else {
                        TOTAL_FETCH_BUDGET_MS
                    }

                    val outcome = withTimeoutOrNull(waitMs) { results.receive() } ?: break
                    completed++

                    val candidate = outcome.lyrics?.let {
                        LyricsSyncValidator.validateAndNormalize(it, track.durationMs)
                    }
                    if (candidate != null) {
                        val s = scoreOf(candidate, outcome.priority)
                        if (s > bestScore) {
                            bestScore = s
                            bestResult = candidate
                        }

                        // Instant early-win if we have top-tier SYLLABLE sync!
                        val isTopSyllable = candidate.precision == SyncPrecision.SYLLABLE &&
                            (!spicyKeyActive || outcome.priority == 1)
                        if (isTopSyllable) {
                            break
                        }

                        // If we already got LINE sync (e.g., fast LRCLIB), start short 1.8s grace window for SYLLABLE
                        if (candidate.precision == SyncPrecision.LINE && firstLineHitRealtimeMs == 0L) {
                            firstLineHitRealtimeMs = SystemClock.elapsedRealtime()
                        }
                    }
                }

                // Cancel any remaining slow provider coroutines right away
                results.close()
                coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
            }
        }

        return bestResult
    }

    private fun logDiagnostics(diag: LyricsFetchDiagnostics) {
        val sb = StringBuilder()
        sb.append("Track='").append(diag.trackTitle)
            .append("' Artist='").append(diag.trackArtist)
            .append("' dur=").append(diag.durationMs / 1000L).append("s")
            .append(" => ")
        if (diag.winningSource != null) {
            sb.append("WIN ").append(diag.winningSource)
                .append(" [").append(diag.precision).append("]")
            if (!diag.sourceDetail.isNullOrBlank()) sb.append(" (").append(diag.sourceDetail).append(")")
            if (diag.fromCache) sb.append(" [CACHE]")
        } else {
            sb.append("MISS (all providers failed)")
        }
        Log.i(TAG, sb.toString())
        for (a in diag.attempts) {
            Log.i(TAG, "  -> [${a.provider}] ${a.query} => ${a.outcome} (${a.elapsedMs}ms)")
        }
    }

    suspend fun testSpicyApi(apiKey: String, baseUrl: String): Result<String> =
        withContext(Dispatchers.IO) {
            spicyApi.testConnection(apiKey, baseUrl)
        }

    fun clearCache() {
        cache.clearAll()
        negativeCache.clear()
        lastRequestedKey = ""
    }
}

/**
 * Built-in word-synced demo track matching the user's mockup ("Open Arms (just SZA)").
 */
object DemoContentProvider {

    private var cachedDemoArt: Bitmap? = null

    fun createDemoTrack(startTimeRealtimeMs: Long = SystemClock.elapsedRealtime()): NowPlayingState {
        val art = getOrCreateDemoArtwork()
        return NowPlayingState(
            trackKey = "demo|open_arms|sza",
            title = "Open Arms (just SZA)",
            artist = "SZA",
            album = "SOS (Deluxe)",
            durationMs = 247_000L,
            basePositionMs = 16_000L,
            lastPositionUpdateRealtimeMs = startTimeRealtimeMs,
            playbackSpeed = 1.0f,
            isPlaying = true,
            shuffleEnabled = true,
            repeatMode = 0,
            packageName = "com.spicylyrics.demo",
            playerDisplayName = "Demo Mode",
            albumArt = art,
            albumArtHash = 133742,
            isDemo = true
        )
    }

    fun demoLyrics(): SyncedLyrics {
        fun wordLine(startMs: Long, words: List<Pair<String, Long>>): LyricLine {
            var cursor = startMs
            val syllables = words.mapIndexed { idx, (word, dur) ->
                val text = if (idx < words.lastIndex) "$word " else word
                val syl = LyricSyllable(
                    text = text,
                    startTimeMs = cursor,
                    endTimeMs = cursor + dur,
                    isPartOfWord = false
                )
                cursor += dur
                syl
            }
            return LyricLine(
                text = words.joinToString(" ") { it.first },
                startTimeMs = startMs,
                endTimeMs = cursor,
                syllables = syllables
            )
        }

        val lines = listOf(
            wordLine(2_000L, listOf("When" to 420L, "no" to 380L, "one's" to 450L, "around" to 650L, "me" to 700L)),
            wordLine(4_900L, listOf("You" to 380L, "lost" to 480L, "and" to 320L, "found" to 620L, "me" to 720L)),
            wordLine(7_800L, listOf("I" to 420L, "was" to 420L, "surrounded" to 1250L)),
            wordLine(10_200L, listOf("With" to 380L, "open," to 650L, "open," to 650L, "open" to 780L)),
            wordLine(13_000L, listOf("Open" to 920L, "arms" to 1350L)),
            wordLine(15_600L, listOf("Open" to 960L, "arms" to 1450L)),
            wordLine(18_400L, listOf("You" to 360L, "keep" to 420L, "me" to 350L, "open," to 680L, "I'm" to 380L, "so" to 420L, "devoted" to 1250L)),
            wordLine(22_600L, listOf("You" to 380L, "keep" to 440L, "me" to 360L, "open" to 1050L)),
            wordLine(25_200L, listOf("Open" to 900L, "arms" to 1400L)),
            wordLine(28_000L, listOf("I'm" to 380L, "so" to 420L, "devoted" to 900L, "to" to 320L, "you," to 680L, "to" to 320L, "you," to 680L, "to" to 320L, "you" to 1100L)),
            wordLine(34_200L, listOf("Spent" to 480L, "my" to 360L, "life" to 620L, "being" to 480L, "so" to 420L, "guarded" to 1100L)),
            wordLine(38_100L, listOf("Now" to 450L, "you're" to 420L, "the" to 300L, "only" to 560L, "one" to 480L, "who" to 340L, "gets" to 460L, "me" to 920L))
        )

        return SyncedLyrics(
            trackKey = "demo|open_arms|sza",
            precision = SyncPrecision.SYLLABLE,
            source = LyricsSource.DEMO,
            lines = lines,
            sourceDetail = "demo"
        )
    }

    private fun getOrCreateDemoArtwork(): Bitmap {
        cachedDemoArt?.let { return it }
        val size = 320
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                intArrayOf(
                    Color.rgb(9, 44, 52),
                    Color.rgb(22, 62, 38),
                    Color.rgb(46, 58, 18)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val warmGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                size * 0.54f, size * 0.56f, size * 0.42f,
                intArrayOf(
                    Color.argb(235, 224, 152, 42),
                    Color.argb(170, 178, 92, 24),
                    Color.argb(0, 20, 48, 30)
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        c.drawCircle(size * 0.54f, size * 0.56f, size * 0.45f, warmGlow)

        val foliageGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                size * 0.35f, size * 0.85f, size * 0.5f,
                intArrayOf(
                    Color.argb(190, 56, 108, 36),
                    Color.argb(0, 12, 34, 18)
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
        c.drawCircle(size * 0.35f, size * 0.85f, size * 0.5f, foliageGlow)

        cachedDemoArt = bmp
        return bmp
    }
}
