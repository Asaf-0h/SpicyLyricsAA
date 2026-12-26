package com.spicylyrics.aa.renderer

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import com.spicylyrics.aa.data.AccentMode
import com.spicylyrics.aa.data.AppSettings
import com.spicylyrics.aa.lyrics.LyricLine
import com.spicylyrics.aa.lyrics.LyricSyllable
import com.spicylyrics.aa.lyrics.LyricsLoadState
import com.spicylyrics.aa.lyrics.SyncPrecision
import com.spicylyrics.aa.lyrics.SyncedLyrics
import com.spicylyrics.aa.media.NowPlayingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * Optimized Spicy Lyrics + Apple Liquid Glass Canvas Renderer.
 *
 * Phase 1 (Performance):
 *  - Static offscreen composite backdrop cache + smooth 650ms track crossfade.
 *  - Pre-baked Liquid Glass bar shell + reusable LinearGradient/Matrix word sweep.
 *  - Adaptive frame pacing (16ms burst / 33ms steady / 250ms paused).
 *
 * Phase 2 (UX & Visual Polish):
 *  - Task 3: Fullscreen touch scrolling with fling momentum, crisp browse readability,
 *    4.5s auto-return to live singing line, and tap on any lyric line/word to Seek!
 *  - Task 6: Smooth "No Synced Lyrics" animation — instead of an error message, the blurred
 *    album art focuses into crisp sharpness, rises & floats above the blurred ambient backdrop
 *    with soft elevation shadow & glass rim, and glides back into blur as soon as synced lyrics arrive.
 */
class SpicyLyricsRenderer {

    companion object {
        const val RENDER_SLEEP_MS = -1L
        private const val MANUAL_SCROLL_AUTO_RETURN_MS = 4_500L
        private const val TAP_HIGHLIGHT_DURATION_MS = 280L
        private const val NO_LYRICS_TRANSITION_SPEED = 0.92f // Calm ~1.1s slow unblur & scale
        private const val CARD_MODE_BLURRED = 0
        private const val CARD_MODE_DYNAMIC_TRANSITION = 1
        private const val CARD_MODE_SETTLED_SHARP_HERO = 2
        private const val LYRICS_MOTION_IDLE = 0
        private const val LYRICS_MOTION_ACTIVE_WORD = 1
        private const val LYRICS_MOTION_SCROLLING = 2
        private val WHITESPACE_REGEX = Regex("\\s+")
    }

    private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val barRenderer = GlassControlBarRenderer()

    // Async ambient theme & album card bitmaps (sharp card created LAZILY only when no synced lyrics!)
    @Volatile
    private var currentTheme: TrackVisualTheme = TrackVisualTheme.defaultFallback()
    @Volatile
    private var processingArtHash: Int = Int.MIN_VALUE

    @Volatile
    private var activeCardBitmap: Bitmap? = null
    @Volatile
    private var activeCardArtHash: Int = Int.MIN_VALUE
    @Volatile
    private var activeCardBlurRadius: Int = -1
    @Volatile
    private var activeCardEdgeFadeQ: Int = -1
    @Volatile
    private var processingCardArtHash: Int = Int.MIN_VALUE
    @Volatile
    private var processingCardBlurRadius: Int = -1
    @Volatile
    private var processingCardEdgeFadeQ: Int = -1
    private var cardBlurJob: Job? = null

    @Volatile
    private var sharpCardBitmap: Bitmap? = null
    @Volatile
    private var sharpCardArtHash: Int = Int.MIN_VALUE
    @Volatile
    private var processingSharpArtHash: Int = Int.MIN_VALUE
    private var sharpCardJob: Job? = null

    // Baked static composite backdrop cache (primitive fingerprint — zero per-frame String allocation)
    private var cachedBackdropBitmap: Bitmap? = null
    private var previousBackdropBitmap: Bitmap? = null
    private var cachedBgW: Int = -1
    private var cachedBgH: Int = -1
    private var cachedBgSafeL: Int = -1
    private var cachedBgSafeR: Int = -1
    private var cachedBgSafeB: Int = -1
    private var cachedBgArtHash: Int = Int.MIN_VALUE
    private var cachedBgCardMode: Int = -1
    private var cachedBgCardHash: Int = Int.MIN_VALUE
    private var cachedBgCardBlur: Int = -1
    private var cachedBgCardFadeQ: Int = -1
    private var cachedBgShowCard: Boolean = false
    private var cachedBgSizeQ: Int = -1
    private var cachedBgOpQ: Int = -1
    private var cachedBgPosXQ: Int = -1
    private var cachedBgPosYQ: Int = -1
    private var cachedBgDimQ: Int = -1
    private var lastBakedArtHash: Int = Int.MIN_VALUE
    private var backdropCrossfadeStartMs: Long = 0L

    // Task 6: Animated focus progress (0f = blurred behind lyrics, 1f = sharp settled hero card)
    private var noLyricsFocusProgress: Float = 0f

    // Task 3: Spring-smoothed vertical scroll + manual touch browse & tap-to-seek state
    private var smoothScrollY: Float = 0f
    private var scrollVelocity: Float = 0f
    private var isUserScrollingLyrics: Boolean = false
    private var lastUserScrollMs: Long = 0L
    private var manualFlingVelocityY: Float = 0f
    private var tappedLineIndex: Int = -1
    private var tappedLineTimeMs: Long = 0L
    private var lastVerticalOffset: Float = 0f
    private var lastStartMargin: Float = 0f
    private var lastMaxTextWidth: Float = 0f

    private var lastFrameRealtimeMs: Long = 0L
    private var lastTrackKeyForScroll: String = ""

    // Cached wrapped layout (primitive fingerprint — zero per-frame String allocation)
    private var cachedLayoutTrackKey: String = ""
    private var cachedLayoutLineCount: Int = -1
    private var cachedLayoutFontInt: Int = -1
    private var cachedLayoutSpacingQ: Int = -1
    private var cachedLayoutMaxWInt: Int = -1
    private var cachedLayoutSimSweep: Boolean = false
    private var laidOutLines: List<LaidOutLine> = emptyList()

    private val typefaceBold: Typeface? = Typeface.create("sans-serif", Typeface.BOLD)
    private val typefaceNormal: Typeface? = Typeface.create("sans-serif", Typeface.NORMAL)

    // Reusable drawing objects (zero allocation inside render loop)
    private val blitPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bakeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bakeFallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bakeVignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bakeCardPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bakeCardClipPath = Path()
    private val bakeCardRect = RectF()
    private val bakeMatrix = Matrix()
    private val safeRect = RectF()
    private val lyricsClipRect = RectF()

    // Task 6 floating sharp card paints
    private val floatCardRect = RectF()
    private val floatShadowRect = RectF()
    private val floatCardClipPath = Path()
    private val floatShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val floatRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }

    // Task 3 tap-to-seek highlight pill paint
    private val tapHighlightRect = RectF()
    private val tapHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        isSubpixelText = true
    }

    private val activeWordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        isSubpixelText = true
    }

    private val wordSweepMatrix = Matrix()
    private val wordSweepShader = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(
            Color.argb(255, 255, 255, 255),
            Color.argb(255, 255, 255, 255),
            Color.argb(128, 220, 226, 222),
            Color.argb(128, 220, 226, 222)
        ),
        floatArrayOf(0f, 0.42f, 0.58f, 1f),
        Shader.TileMode.CLAMP
    )

    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        color = Color.argb(200, 235, 240, 238)
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val blurFilterLight = BlurMaskFilter(2.2f, BlurMaskFilter.Blur.NORMAL)
    private val blurFilterMedium = BlurMaskFilter(4.5f, BlurMaskFilter.Blur.NORMAL)
    private val blurFilterHeavy = BlurMaskFilter(7.5f, BlurMaskFilter.Blur.NORMAL)

    fun release() {
        cardBlurJob?.cancel()
        cardBlurJob = null
        sharpCardJob?.cancel()
        sharpCardJob = null
        artScope.coroutineContext.cancelChildren()

        activeCardBitmap = null
        activeCardArtHash = Int.MIN_VALUE
        activeCardBlurRadius = -1
        activeCardEdgeFadeQ = -1
        processingCardArtHash = Int.MIN_VALUE
        processingCardBlurRadius = -1
        processingCardEdgeFadeQ = -1

        sharpCardBitmap = null
        sharpCardArtHash = Int.MIN_VALUE
        processingSharpArtHash = Int.MIN_VALUE

        currentTheme = TrackVisualTheme.defaultFallback()
        processingArtHash = Int.MIN_VALUE

        cachedBackdropBitmap?.recycle()
        cachedBackdropBitmap = null
        previousBackdropBitmap?.recycle()
        previousBackdropBitmap = null
        cachedBgW = -1
        cachedBgH = -1
        cachedBgArtHash = Int.MIN_VALUE
        lastBakedArtHash = Int.MIN_VALUE
        barRenderer.release()
    }

    /**
     * Task 3: Scrolls lyrics vertically in fullscreen mode (positive distanceY scrolls down to later lines).
     * Returns true if lyrics exist and scroll was applied.
     */
    fun onScrollLyrics(distanceY: Float): Boolean {
        if (laidOutLines.isEmpty()) return false
        val minY = laidOutLines.first().centerY
        val maxY = laidOutLines.last().centerY
        isUserScrollingLyrics = true
        lastUserScrollMs = SystemClock.elapsedRealtime()
        manualFlingVelocityY = 0f
        scrollVelocity = 0f
        smoothScrollY = (smoothScrollY + distanceY).coerceIn(minY, maxY)
        return true
    }

    /**
     * Task 3: Applies smooth vertical fling inertia when user flicks the lyrics list.
     * Android velocityY < 0 means finger swiped UP (scroll forward to later lyrics).
     */
    fun onFlingLyrics(velocityY: Float): Boolean {
        if (laidOutLines.isEmpty()) return false
        isUserScrollingLyrics = true
        lastUserScrollMs = SystemClock.elapsedRealtime()
        manualFlingVelocityY = (-velocityY).coerceIn(-3600f, 3600f)
        return true
    }

    /**
     * Renders a single frame and returns the recommended delay (ms) until the next frame.
     */
    fun render(
        canvas: Canvas,
        width: Int,
        height: Int,
        visibleArea: Rect?,
        track: NowPlayingState,
        lyricsState: LyricsLoadState,
        settings: AppSettings
    ): Long {
        if (width <= 0 || height <= 0) return 250L

        val nowMs = SystemClock.elapsedRealtime()
        val dtSec = if (lastFrameRealtimeMs > 0L) {
            ((nowMs - lastFrameRealtimeMs) / 1000f).coerceIn(0.004f, 0.06f)
        } else {
            1f / 30f
        }
        lastFrameRealtimeMs = nowMs
        val timeSec = nowMs / 1000f

        if (visibleArea != null && !visibleArea.isEmpty) {
            val safeLeft = visibleArea.left.toFloat().coerceIn(0f, width * 0.4f)
            val safeRight = visibleArea.right.toFloat().coerceIn(width * 0.6f, width.toFloat())
            val safeBottom = visibleArea.bottom.toFloat().coerceIn(height * 0.6f, height.toFloat())
            safeRect.set(safeLeft, 0f, safeRight, safeBottom)
        } else {
            safeRect.set(0f, 0f, width.toFloat(), height.toFloat())
        }

        // Task 6: Smoothly animate between normal blurred background (0f) and sharp hero card (1f)
        val hasArt = track.albumArt != null || (sharpCardBitmap != null && sharpCardArtHash == track.albumArtHash)
        val shouldFocusSharpArt = track.hasTrack && hasArt && (
            lyricsState is LyricsLoadState.NotFound ||
                (lyricsState is LyricsLoadState.Ready && lyricsState.lyrics.precision == SyncPrecision.STATIC)
            )
        val focusTarget = if (shouldFocusSharpArt) 1f else 0f
        val focusDelta = focusTarget - noLyricsFocusProgress
        val isFocusAnimating = abs(focusDelta) > 0.004f
        if (isFocusAnimating) {
            val step = (NO_LYRICS_TRANSITION_SPEED * dtSec).coerceAtMost(abs(focusDelta))
            noLyricsFocusProgress += if (focusDelta > 0f) step else -step
        } else {
            noLyricsFocusProgress = focusTarget
        }

        val needSharpCard = shouldFocusSharpArt || noLyricsFocusProgress > 0.001f

        // Kick off async Palette + blurred/faded card (+ lazy sharp card ONLY when needed!)
        val isArtworkPending = ensureArtworkProcessed(
            track = track,
            cardBlurRadius = settings.albumCardBlur,
            cardEdgeFade = settings.albumCardEdgeFade,
            needSharpCard = needSharpCard
        )

        val theme = currentTheme
        val accentColor = when (settings.accentMode) {
            AccentMode.DYNAMIC -> theme.dynamicAccentColor
            AccentMode.SPOTIFY_GREEN -> TrackVisualTheme.SPOTIFY_GREEN
            AccentMode.APPLE_GLASS -> TrackVisualTheme.APPLE_GLASS_WHITE
        }

        val barTopEstimate = safeRect.bottom - (safeRect.height() * 0.145f).coerceIn(66f, 106f) -
            (safeRect.height() * 0.044f).coerceIn(14f, 38f)
        lyricsClipRect.set(safeRect.left, safeRect.top, safeRect.right, barTopEstimate)

        val sharpReady = sharpCardBitmap != null && !sharpCardBitmap!!.isRecycled &&
            sharpCardArtHash == (if (track.albumArt != null) track.albumArtHash else 0)
        val backdropCardMode = when {
            noLyricsFocusProgress <= 0.001f -> CARD_MODE_BLURRED
            noLyricsFocusProgress >= 0.999f && sharpReady -> CARD_MODE_SETTLED_SHARP_HERO
            else -> CARD_MODE_DYNAMIC_TRANSITION
        }

        // 1. Static cached composite backdrop (bakes blurred card OR settled sharp hero card -> zero per-frame clipPath!)
        ensureBackdropBaked(
            width = width,
            height = height,
            safe = safeRect,
            lyricsBounds = lyricsClipRect,
            theme = theme,
            settings = settings,
            cardMode = backdropCardMode,
            nowMs = nowMs
        )
        val isCrossfading = drawCachedBackdrop(canvas, nowMs)

        // 2. Task 6: Only run dynamic per-frame clipPath/alpha cross-fade DURING the ~1.1s transition!
        if (backdropCardMode == CARD_MODE_DYNAMIC_TRANSITION) {
            drawAnimatedFloatingAlbumCard(
                canvas = canvas,
                safe = safeRect,
                lyricsBounds = lyricsClipRect,
                progress = noLyricsFocusProgress,
                settings = settings
            )
        }

        // 3. Current interpolated playback position
        val positionMs = track.interpolatedPositionMs(nowMs, settings.syncOffsetMs)

        // 4. Spicy Lyrics animated scrolling & word-by-word karaoke layer (fades smoothly during Task 6 transition)
        val lyricsVisibilityAlpha = (1f - smoothstep(noLyricsFocusProgress)).coerceIn(0f, 1f)
        val lyricsMotion = if (lyricsVisibilityAlpha > 0.02f) {
            drawLyricsLayer(
                canvas = canvas,
                bounds = lyricsClipRect,
                track = track,
                lyricsState = lyricsState,
                positionMs = positionMs,
                settings = settings,
                dtSec = dtSec,
                timeSec = timeSec,
                nowMs = nowMs,
                layerAlpha = lyricsVisibilityAlpha
            )
        } else {
            LYRICS_MOTION_IDLE
        }

        // 5. Floating Apple Liquid Glass bottom control & waveform bar
        barRenderer.draw(
            canvas = canvas,
            safeBounds = safeRect,
            track = track,
            positionMs = positionMs,
            accentColor = accentColor,
            ambientBitmap = theme.ambientBitmap,
            ambientArtHash = theme.artHash,
            timeSec = timeSec,
            nowRealtimeMs = nowMs
        )

        val hasTapFeedback = barRenderer.hasActivePressFeedback(nowMs) ||
            (tappedLineIndex >= 0 && (nowMs - tappedLineTimeMs) < TAP_HIGHLIGHT_DURATION_MS)
        val isLoading = lyricsState is LyricsLoadState.Loading

        return computeNextFrameDelayMs(
            isCrossfading = isCrossfading,
            isScrolling = lyricsMotion == LYRICS_MOTION_SCROLLING,
            isWordOrIntroAnimating = lyricsMotion == LYRICS_MOTION_ACTIVE_WORD,
            isFocusAnimating = isFocusAnimating,
            hasTapFeedback = hasTapFeedback,
            isArtworkPending = isArtworkPending,
            isLoading = isLoading,
            hasTrack = track.hasTrack,
            isPlaying = track.isPlaying,
            isUserScrollingLyrics = isUserScrollingLyrics,
            remainingScrollReturnMs = if (isUserScrollingLyrics) {
                (MANUAL_SCROLL_AUTO_RETURN_MS - (nowMs - lastUserScrollMs)).coerceAtLeast(16L)
            } else 0L
        )
    }

    internal fun computeNextFrameDelayMs(
        isCrossfading: Boolean,
        isScrolling: Boolean,
        isWordOrIntroAnimating: Boolean,
        isFocusAnimating: Boolean,
        hasTapFeedback: Boolean,
        isArtworkPending: Boolean,
        isLoading: Boolean,
        hasTrack: Boolean,
        isPlaying: Boolean,
        isUserScrollingLyrics: Boolean,
        remainingScrollReturnMs: Long
    ): Long = when {
        isCrossfading || isScrolling || isFocusAnimating || hasTapFeedback -> 16L
        isLoading || (hasTrack && isPlaying && isWordOrIntroAnimating) -> 33L
        isArtworkPending -> 50L
        hasTrack && isPlaying -> 66L
        isUserScrollingLyrics -> remainingScrollReturnMs.coerceIn(33L, 250L)
        else -> RENDER_SLEEP_MS
    }

    /**
     * Handles taps on BOTH the Liquid Glass bar AND (Task 3) on any lyric line or word to seek!
     */
    fun handleTap(
        x: Float,
        y: Float,
        track: NowPlayingState,
        lyricsState: LyricsLoadState = LyricsLoadState.Idle
    ): BarInteraction {
        val nowMs = SystemClock.elapsedRealtime()
        val barAction = barRenderer.handleTap(x, y, track, nowMs)
        if (barAction != BarInteraction.None) return barAction

        // Task 3: Tap on a lyric word or line -> seek directly to that timestamp!
        if (track.hasTrack &&
            lyricsClipRect.contains(x, y) &&
            lyricsState is LyricsLoadState.Ready &&
            lyricsState.lyrics.precision != SyncPrecision.STATIC &&
            laidOutLines.isNotEmpty()
        ) {
            val hit = findTappedLyricTimestamp(x, y)
            if (hit != null) {
                val (lineIndex, seekMs) = hit
                isUserScrollingLyrics = false
                manualFlingVelocityY = 0f
                tappedLineIndex = lineIndex
                tappedLineTimeMs = nowMs
                return BarInteraction.SeekTo(seekMs)
            }
        }

        return BarInteraction.None
    }

    internal fun findTappedLyricTimestamp(x: Float, y: Float): Pair<Int, Long>? {
        val vOffset = lastVerticalOffset
        val endX = lastStartMargin + lastMaxTextWidth

        // Find the line whose vertical bounds (with generous +/- 14px touch forgiveness) contain y
        var matchedIdx = -1
        var bestDist = Float.MAX_VALUE
        for (i in laidOutLines.indices) {
            val layout = laidOutLines[i]
            val top = layout.topY + vOffset - 14f
            val bottom = layout.bottomY + vOffset + 14f
            if (y in top..bottom) {
                val dist = abs(y - (layout.centerY + vOffset))
                if (dist < bestDist) {
                    bestDist = dist
                    matchedIdx = i
                }
            }
        }
        if (matchedIdx < 0) return null

        val layout = laidOutLines[matchedIdx]
        // Try precise word/syllable hit-test within the tapped line
        if (layout.effectiveSyllables.isNotEmpty()) {
            val alignRight = layout.isRtl || layout.line.isOppositeAligned
            val isRtlFlow = layout.isRtl
            var bestRow: LaidOutRow? = null
            var bestRowDist = Float.MAX_VALUE
            for (row in layout.rows) {
                val rowCenterY = row.baselineY + vOffset - 12f
                val d = abs(y - rowCenterY)
                if (d < bestRowDist) {
                    bestRowDist = d
                    bestRow = row
                }
            }
            if (bestRow != null) {
                var cursorX = if (alignRight && !isRtlFlow) endX - bestRow.totalWidth else lastStartMargin
                for (token in bestRow.tokens) {
                    val leftX = if (isRtlFlow) endX - token.visualRightOffset else cursorX
                    val rightX = leftX + token.width
                    if (x in (leftX - 8f)..(rightX + 8f)) {
                        return matchedIdx to token.startTimeMs
                    }
                    cursorX += token.width
                }
            }
        }

        return matchedIdx to layout.line.startTimeMs
    }

    private fun ensureArtworkProcessed(
        track: NowPlayingState,
        cardBlurRadius: Int,
        cardEdgeFade: Float,
        needSharpCard: Boolean
    ): Boolean {
        val desiredHash = if (track.albumArt != null) track.albumArtHash else 0
        val artSnapshot = track.albumArt
        val desiredFadeQ = (cardEdgeFade.coerceIn(0f, 1f) * 100f).toInt()
        var pending = false

        if (desiredHash != currentTheme.artHash) {
            pending = true
            if (desiredHash != processingArtHash) {
                processingArtHash = desiredHash
                artScope.launch {
                    currentTheme = DynamicArtProcessor.processAmbientTheme(artSnapshot, desiredHash)
                }
            }
        }

        if (desiredHash != activeCardArtHash ||
            cardBlurRadius != activeCardBlurRadius ||
            desiredFadeQ != activeCardEdgeFadeQ
        ) {
            pending = true
            if (desiredHash != processingCardArtHash ||
                cardBlurRadius != processingCardBlurRadius ||
                desiredFadeQ != processingCardEdgeFadeQ
            ) {
                processingCardArtHash = desiredHash
                processingCardBlurRadius = cardBlurRadius
                processingCardEdgeFadeQ = desiredFadeQ
                val fadeSnapshot = desiredFadeQ / 100f
                cardBlurJob?.cancel()
                cardBlurJob = artScope.launch {
                    activeCardBitmap = DynamicArtProcessor.buildAlbumCardBitmap(
                        art = artSnapshot,
                        blurRadius = cardBlurRadius,
                        edgeFade = fadeSnapshot
                    )
                    activeCardArtHash = desiredHash
                    activeCardBlurRadius = cardBlurRadius
                    activeCardEdgeFadeQ = desiredFadeQ
                }
            }
        }

        // Lazy sharp card creation: ONLY allocate 320x320 sharp bitmap if no-lyrics focus is actually active!
        if (needSharpCard) {
            if (desiredHash != sharpCardArtHash) {
                pending = true
                if (desiredHash != processingSharpArtHash) {
                    processingSharpArtHash = desiredHash
                    sharpCardJob?.cancel()
                    sharpCardJob = artScope.launch {
                        sharpCardBitmap = DynamicArtProcessor.buildAlbumCardBitmap(
                            art = artSnapshot,
                            blurRadius = 0,
                            edgeFade = 0f
                        )
                        sharpCardArtHash = desiredHash
                    }
                }
            }
        } else if (desiredHash != sharpCardArtHash && sharpCardBitmap != null) {
            // Release stale sharp card from a previous no-lyrics song
            sharpCardBitmap = null
            sharpCardArtHash = Int.MIN_VALUE
            processingSharpArtHash = Int.MIN_VALUE
        }

        return pending
    }

    private fun ensureBackdropBaked(
        width: Int,
        height: Int,
        safe: RectF,
        lyricsBounds: RectF,
        theme: TrackVisualTheme,
        settings: AppSettings,
        cardMode: Int,
        nowMs: Long
    ) {
        val blurredBmp = activeCardBitmap
        val sharpBmp = sharpCardBitmap
        val safeL = safe.left.toInt()
        val safeR = safe.right.toInt()
        val safeB = safe.bottom.toInt()
        val sizeQ = (settings.albumCardSize * 100).toInt()
        val opQ = (settings.albumCardOpacity * 100).toInt()
        val posXQ = (settings.albumCardPosX * 100).toInt()
        val posYQ = (settings.albumCardPosY * 100).toInt()
        val dimQ = (settings.ambientDimAlpha * 100).toInt()

        val cardHashForKey = when (cardMode) {
            CARD_MODE_BLURRED -> if (blurredBmp != null && !blurredBmp.isRecycled) activeCardArtHash else Int.MIN_VALUE
            CARD_MODE_SETTLED_SHARP_HERO -> if (sharpBmp != null && !sharpBmp.isRecycled) sharpCardArtHash else Int.MIN_VALUE
            else -> Int.MIN_VALUE
        }
        val cardBlurForKey = if (cardMode == CARD_MODE_BLURRED) activeCardBlurRadius else 0
        val cardFadeForKey = if (cardMode == CARD_MODE_BLURRED) activeCardEdgeFadeQ else 0

        if (width == cachedBgW &&
            height == cachedBgH &&
            safeL == cachedBgSafeL &&
            safeR == cachedBgSafeR &&
            safeB == cachedBgSafeB &&
            theme.artHash == cachedBgArtHash &&
            cardMode == cachedBgCardMode &&
            cardHashForKey == cachedBgCardHash &&
            cardBlurForKey == cachedBgCardBlur &&
            cardFadeForKey == cachedBgCardFadeQ &&
            settings.showCenterAlbumCard == cachedBgShowCard &&
            sizeQ == cachedBgSizeQ &&
            opQ == cachedBgOpQ &&
            posXQ == cachedBgPosXQ &&
            posYQ == cachedBgPosYQ &&
            dimQ == cachedBgDimQ &&
            cachedBackdropBitmap != null &&
            !cachedBackdropBitmap!!.isRecycled
        ) {
            return
        }

        val isTrackArtChange = lastBakedArtHash != Int.MIN_VALUE &&
            lastBakedArtHash != theme.artHash &&
            cachedBackdropBitmap != null &&
            !cachedBackdropBitmap!!.isRecycled &&
            cachedBackdropBitmap!!.width == width &&
            cachedBackdropBitmap!!.height == height

        // Reuse existing mutable backdrop Bitmap during slider drags / non-crossfade re-bakes (saves ~8MB alloc!)
        val existing = cachedBackdropBitmap
        val targetBackdrop = if (!isTrackArtChange &&
            existing != null &&
            !existing.isRecycled &&
            existing.isMutable &&
            existing.width == width &&
            existing.height == height
        ) {
            existing
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        val c = Canvas(targetBackdrop)

        bakeFallbackPaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), height.toFloat(),
            theme.primaryBgColor, theme.secondaryBgColor,
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bakeFallbackPaint)

        val ambBmp = theme.ambientBitmap
        if (ambBmp != null && !ambBmp.isRecycled) {
            val scale = maxOf(width.toFloat() / ambBmp.width, height.toFloat() / ambBmp.height) * 1.15f
            bakeMatrix.reset()
            bakeMatrix.postTranslate(-ambBmp.width * 0.5f, -ambBmp.height * 0.5f)
            bakeMatrix.postScale(scale, scale)
            bakeMatrix.postTranslate(width * 0.5f, height * 0.5f)
            bakeBgPaint.alpha = 255
            c.drawBitmap(ambBmp, bakeMatrix, bakeBgPaint)
        }

        val washAlpha = (settings.ambientDimAlpha.coerceIn(0.10f, 0.85f) * 255).toInt()
        c.drawColor(Color.argb(washAlpha, 8, 13, 10))

        if (cardMode == CARD_MODE_BLURRED &&
            settings.showCenterAlbumCard &&
            settings.albumCardOpacity > 0.01f &&
            blurredBmp != null &&
            !blurredBmp.isRecycled
        ) {
            val sizeRatio = settings.albumCardSize.coerceIn(0.25f, 1.05f)
            val cardSize = minOf(safe.width() * 0.65f, lyricsBounds.height() * sizeRatio)
            val cx = safe.left + safe.width() * settings.albumCardPosX.coerceIn(0.15f, 0.85f)
            val cy = lyricsBounds.top + lyricsBounds.height() * settings.albumCardPosY.coerceIn(0.18f, 0.75f)
            val half = cardSize * 0.5f

            bakeCardRect.set(cx - half, cy - half, cx + half, cy + half)
            bakeCardPaint.alpha = (settings.albumCardOpacity.coerceIn(0f, 1f) * 255).toInt()

            if (activeCardEdgeFadeQ > 1) {
                // Square-outline edge fade is already baked into blurredBmp -> zero clipPath seam!
                c.drawBitmap(blurredBmp, null, bakeCardRect, bakeCardPaint)
            } else {
                // Edge fade = 0% -> clean crisp rounded corners
                val corner = cardSize * 0.07f
                bakeCardClipPath.reset()
                bakeCardClipPath.addRoundRect(bakeCardRect, corner, corner, Path.Direction.CW)
                c.save()
                c.clipPath(bakeCardClipPath)
                c.drawBitmap(blurredBmp, null, bakeCardRect, bakeCardPaint)
                c.restore()
            }
        }

        bakeVignettePaint.shader = RadialGradient(
            width * 0.36f, height * 0.46f, maxOf(width, height) * 0.78f,
            intArrayOf(
                Color.argb(20, 0, 0, 0),
                Color.argb(75, 0, 0, 0),
                Color.argb(140, 0, 0, 0)
            ),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bakeVignettePaint)

        // Settled no-lyrics hero card baked ONCE above vignette (exact same geometry as progress == 1f, zero per-frame clipPath!)
        if (cardMode == CARD_MODE_SETTLED_SHARP_HERO && sharpBmp != null && !sharpBmp.isRecycled) {
            val normalSize = minOf(safe.width() * 0.65f, lyricsBounds.height() * settings.albumCardSize.coerceIn(0.25f, 1.05f))
            val heroSize = minOf(safe.width() * 0.62f, lyricsBounds.height() * 0.78f).coerceAtLeast(normalSize * 1.12f)
            val heroCx = safe.left + safe.width() * 0.50f
            val heroCy = lyricsBounds.top + lyricsBounds.height() * 0.50f
            val half = heroSize * 0.5f
            val corner = heroSize * 0.075f

            bakeCardRect.set(heroCx - half, heroCy - half, heroCx + half, heroCy + half)
            bakeCardClipPath.reset()
            bakeCardClipPath.addRoundRect(bakeCardRect, corner, corner, Path.Direction.CW)

            c.save()
            c.clipPath(bakeCardClipPath)
            bakeCardPaint.alpha = 255
            c.drawBitmap(sharpBmp, null, bakeCardRect, bakeCardPaint)
            c.restore()
        }

        if (isTrackArtChange) {
            previousBackdropBitmap?.recycle()
            previousBackdropBitmap = cachedBackdropBitmap
            backdropCrossfadeStartMs = nowMs
        } else if (targetBackdrop !== existing) {
            previousBackdropBitmap?.recycle()
            previousBackdropBitmap = null
            existing?.recycle()
        }

        cachedBackdropBitmap = targetBackdrop
        cachedBgW = width
        cachedBgH = height
        cachedBgSafeL = safeL
        cachedBgSafeR = safeR
        cachedBgSafeB = safeB
        cachedBgArtHash = theme.artHash
        cachedBgCardMode = cardMode
        cachedBgCardHash = cardHashForKey
        cachedBgCardBlur = cardBlurForKey
        cachedBgCardFadeQ = cardFadeForKey
        cachedBgShowCard = settings.showCenterAlbumCard
        cachedBgSizeQ = sizeQ
        cachedBgOpQ = opQ
        cachedBgPosXQ = posXQ
        cachedBgPosYQ = posYQ
        cachedBgDimQ = dimQ
        lastBakedArtHash = theme.artHash
    }

    private fun drawCachedBackdrop(canvas: Canvas, nowMs: Long): Boolean {
        val curr = cachedBackdropBitmap
        val prev = previousBackdropBitmap
        if (prev != null && !prev.isRecycled) {
            val t = ((nowMs - backdropCrossfadeStartMs) / 650f).coerceIn(0f, 1f)
            if (t < 1f) {
                blitPaint.alpha = 255
                canvas.drawBitmap(prev, 0f, 0f, blitPaint)
                if (curr != null && !curr.isRecycled) {
                    blitPaint.alpha = (t * 255).toInt()
                    canvas.drawBitmap(curr, 0f, 0f, blitPaint)
                }
                blitPaint.alpha = 255
                return true
            } else {
                prev.recycle()
                previousBackdropBitmap = null
            }
        }

        if (curr != null && !curr.isRecycled) {
            blitPaint.alpha = 255
            canvas.drawBitmap(curr, 0f, 0f, blitPaint)
        }
        return false
    }

    /**
     * Approved Refinement #2: Calm, slow unblur + gentle scale-up ONLY when no synced lyrics exist.
     * Zero drop shadow, zero border rim, zero vertical bounce/levitation — pure crisp focus over the
     * blurred ambient background, smoothly reversing back into blur when synced lyrics appear.
     */
    private fun drawAnimatedFloatingAlbumCard(
        canvas: Canvas,
        safe: RectF,
        lyricsBounds: RectF,
        progress: Float,
        settings: AppSettings
    ) {
        val blurredBmp = activeCardBitmap
        val sharpBmp = sharpCardBitmap
        if ((blurredBmp == null || blurredBmp.isRecycled) && (sharpBmp == null || sharpBmp.isRecycled)) return

        val eased = smoothstep(progress)

        val normalSize = minOf(safe.width() * 0.65f, lyricsBounds.height() * settings.albumCardSize.coerceIn(0.25f, 1.05f))
        val heroSize = minOf(safe.width() * 0.62f, lyricsBounds.height() * 0.78f).coerceAtLeast(normalSize * 1.12f)
        val cardSize = lerp(normalSize, heroSize, eased)

        val startCx = safe.left + safe.width() * settings.albumCardPosX.coerceIn(0.15f, 0.85f)
        val startCy = lyricsBounds.top + lyricsBounds.height() * settings.albumCardPosY.coerceIn(0.18f, 0.75f)
        val heroCx = safe.left + safe.width() * 0.50f
        val heroCy = lyricsBounds.top + lyricsBounds.height() * 0.50f

        val cx = lerp(startCx, heroCx, eased)
        val cy = lerp(startCy, heroCy, eased)

        val half = cardSize * 0.5f
        val corner = cardSize * 0.075f

        floatCardRect.set(cx - half, cy - half, cx + half, cy + half)

        val normalOpacity = if (settings.showCenterAlbumCard) settings.albumCardOpacity.coerceIn(0f, 1f) else 0f
        if (blurredBmp != null && !blurredBmp.isRecycled && eased < 0.99f) {
            val blurAlpha = ((1f - eased) * normalOpacity * 255f).toInt().coerceIn(0, 255)
            if (blurAlpha > 0) {
                blitPaint.alpha = blurAlpha
                if (activeCardEdgeFadeQ > 1) {
                    // Draw square-feathered blurred art unclipped so it dissolves smoothly into sharp hero card
                    canvas.drawBitmap(blurredBmp, null, floatCardRect, blitPaint)
                } else {
                    floatCardClipPath.reset()
                    floatCardClipPath.addRoundRect(floatCardRect, corner, corner, Path.Direction.CW)
                    canvas.save()
                    canvas.clipPath(floatCardClipPath)
                    canvas.drawBitmap(blurredBmp, null, floatCardRect, blitPaint)
                    canvas.restore()
                }
            }
        }
        if (sharpBmp != null && !sharpBmp.isRecycled && eased > 0.01f) {
            val sharpAlpha = (eased * 255f).toInt().coerceIn(0, 255)
            floatCardClipPath.reset()
            floatCardClipPath.addRoundRect(floatCardRect, corner, corner, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(floatCardClipPath)
            blitPaint.alpha = sharpAlpha
            canvas.drawBitmap(sharpBmp, null, floatCardRect, blitPaint)
            canvas.restore()
        }
        blitPaint.alpha = 255
    }

    private fun drawLyricsLayer(
        canvas: Canvas,
        bounds: RectF,
        track: NowPlayingState,
        lyricsState: LyricsLoadState,
        positionMs: Long,
        settings: AppSettings,
        dtSec: Float,
        timeSec: Float,
        nowMs: Long,
        layerAlpha: Float
    ): Int {
        if (!track.hasTrack) {
            drawCenteredStatus(
                canvas,
                bounds,
                "Spicy Lyrics AA",
                "הפעל שיר ב-Spotify, YouTube Music או כל נגן אחר",
                layerAlpha
            )
            return LYRICS_MOTION_IDLE
        }

        return when (lyricsState) {
            is LyricsLoadState.Idle -> {
                drawCenteredStatus(canvas, bounds, track.title, "ממתין לסנכרון מילים...", layerAlpha)
                LYRICS_MOTION_IDLE
            }
            is LyricsLoadState.Loading -> {
                drawLoadingDots(canvas, bounds, timeSec)
                LYRICS_MOTION_ACTIVE_WORD
            }
            is LyricsLoadState.NotFound -> {
                // Task 6: If album art exists, show ONLY the sharp floating art animation (no error text!).
                if (track.albumArt == null && sharpCardBitmap == null) {
                    drawCenteredStatus(canvas, bounds, track.title, track.artist, layerAlpha)
                }
                LYRICS_MOTION_IDLE
            }
            is LyricsLoadState.Ready -> {
                if (lyricsState.lyrics.precision == SyncPrecision.STATIC &&
                    (track.albumArt != null || sharpCardBitmap != null)
                ) {
                    // Task 6: Treat unsynced STATIC tracks cleanly with floating sharp art animation
                    return LYRICS_MOTION_IDLE
                }
                drawSyncedLyrics(
                    canvas = canvas,
                    bounds = bounds,
                    lyrics = lyricsState.lyrics,
                    positionMs = positionMs,
                    settings = settings,
                    dtSec = dtSec,
                    timeSec = timeSec,
                    nowMs = nowMs,
                    layerAlpha = layerAlpha
                )
            }
        }
    }

    private fun drawSyncedLyrics(
        canvas: Canvas,
        bounds: RectF,
        lyrics: SyncedLyrics,
        positionMs: Long,
        settings: AppSettings,
        dtSec: Float,
        timeSec: Float,
        nowMs: Long,
        layerAlpha: Float
    ): Int {
        val maxFont = (bounds.height() * 0.22f).coerceAtLeast(96f)
        val baseFontSize = (bounds.height() * 0.072f * settings.fontScale).coerceIn(20f, maxFont)
        val startMargin = bounds.left + bounds.width() * 0.068f
        val maxTextWidth = bounds.width() * 0.84f

        lastStartMargin = startMargin
        lastMaxTextWidth = maxTextWidth

        ensureLyricsLayout(
            lyrics = lyrics,
            baseFontSize = baseFontSize,
            lineSpacingScale = settings.lineSpacingScale,
            maxWidth = maxTextWidth,
            simulateWordSweep = settings.simulateWordSweepForLineSync
        )
        if (laidOutLines.isEmpty()) return LYRICS_MOTION_IDLE

        if (lastTrackKeyForScroll != lyrics.trackKey) {
            lastTrackKeyForScroll = lyrics.trackKey
            smoothScrollY = laidOutLines.first().centerY
            scrollVelocity = 0f
            isUserScrollingLyrics = false
            manualFlingVelocityY = 0f
            tappedLineIndex = -1
        }

        val activeIndex = findActiveLineIndex(lyrics.lines, positionMs, lyrics.precision)

        // Task 3: Auto-return to live active line after 4.5s of scroll inactivity
        if (isUserScrollingLyrics && (nowMs - lastUserScrollMs) > MANUAL_SCROLL_AUTO_RETURN_MS) {
            isUserScrollingLyrics = false
            manualFlingVelocityY = 0f
        }

        var isScrolling = false
        if (isUserScrollingLyrics) {
            // Apply smooth friction decay to manual vertical fling
            if (abs(manualFlingVelocityY) > 12f) {
                val minY = laidOutLines.first().centerY
                val maxY = laidOutLines.last().centerY
                smoothScrollY = (smoothScrollY + manualFlingVelocityY * dtSec).coerceIn(minY, maxY)
                if (smoothScrollY <= minY || smoothScrollY >= maxY) {
                    manualFlingVelocityY = 0f
                } else {
                    manualFlingVelocityY *= exp(-4.8f * dtSec)
                    isScrolling = true
                }
            } else {
                manualFlingVelocityY = 0f
            }
        } else {
            val targetScrollY = laidOutLines[activeIndex.coerceIn(0, laidOutLines.lastIndex)].centerY
            val stiffness = 58f
            val damping = 14.5f
            val displacement = targetScrollY - smoothScrollY
            isScrolling = abs(displacement) > 1.2f || abs(scrollVelocity) > 8f
            if (isScrolling) {
                val accel = displacement * stiffness - scrollVelocity * damping
                scrollVelocity += accel * dtSec
                smoothScrollY += scrollVelocity * dtSec
            } else {
                smoothScrollY = targetScrollY
                scrollVelocity = 0f
            }
        }

        val anchorY = bounds.top + bounds.height() * 0.47f
        val verticalOffset = anchorY - smoothScrollY
        lastVerticalOffset = verticalOffset

        val activeLine = lyrics.lines[activeIndex]
        val isInstrumentalWait = activeIndex == 0 && positionMs + 800L < activeLine.startTimeMs &&
            activeLine.startTimeMs > 3000L

        canvas.save()
        canvas.clipRect(bounds)

        if (isInstrumentalWait && !isUserScrollingLyrics) {
            val introProgress = (positionMs.toFloat() / activeLine.startTimeMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            drawInterludeDots(
                canvas = canvas,
                x = startMargin,
                y = anchorY - baseFontSize * 1.15f,
                dotRadius = (baseFontSize * 0.16f).coerceIn(4f, 11f),
                progress = introProgress,
                timeSec = timeSec
            )
        }

        val fadeTopZone = bounds.height() * 0.17f
        val fadeBottomZone = bounds.height() * 0.15f

        var hasActiveWordAnimation = isInstrumentalWait && !isUserScrollingLyrics

        for (i in laidOutLines.indices) {
            val layout = laidOutLines[i]
            val drawTop = layout.topY + verticalOffset
            val drawBottom = layout.bottomY + verticalOffset

            if (drawBottom < bounds.top - 50f || drawTop > bounds.bottom + 50f) continue

            val distFromActive = i - activeIndex
            val absDist = abs(distFromActive)
            // Refinement #3: Highlight both the active lead line AND any overlapping active background vocal
            val isOverlappingActiveBg = layout.line.isBackground &&
                positionMs >= layout.line.startTimeMs && positionMs <= layout.line.endTimeMs
            val isActive = ((i == activeIndex) || isOverlappingActiveBg) && (!isInstrumentalWait)

            val centerScreenY = layout.centerY + verticalOffset
            val topEdgeAlpha = ((centerScreenY - bounds.top) / fadeTopZone).coerceIn(0f, 1f)
            val bottomEdgeAlpha = ((bounds.bottom - centerScreenY) / fadeBottomZone).coerceIn(0f, 1f)
            val edgeFade = minOf(topEdgeAlpha, bottomEdgeAlpha) * layerAlpha

            if (edgeFade <= 0.01f) continue

            // Task 3: Subtle tap-to-seek confirmation flash on the tapped line
            if (i == tappedLineIndex && (nowMs - tappedLineTimeMs) < TAP_HIGHLIGHT_DURATION_MS) {
                val tapP = 1f - ((nowMs - tappedLineTimeMs).toFloat() / TAP_HIGHLIGHT_DURATION_MS)
                tapHighlightRect.set(
                    startMargin - 16f,
                    drawTop - 6f,
                    startMargin + maxTextWidth + 16f,
                    drawBottom + 6f
                )
                tapHighlightPaint.color = Color.argb((tapP * 58).toInt(), 255, 255, 255)
                canvas.drawRoundRect(tapHighlightRect, 14f, 14f, tapHighlightPaint)
            }

            // While manually scrolling, lift readability & remove heavy blur so user can read & tap any line!
            val baseAlpha = when {
                isActive -> 1.0f
                isUserScrollingLyrics -> 0.80f
                distFromActive < 0 -> (0.44f - absDist * 0.055f).coerceAtLeast(0.16f)
                else -> (0.50f - absDist * 0.055f).coerceAtLeast(0.18f)
            }
            val finalAlpha = (baseAlpha * edgeFade).coerceIn(0f, 1f)

            val depthBlur = if (settings.enableDepthBlur && !isActive && !isUserScrollingLyrics) {
                when {
                    absDist >= 4 -> blurFilterHeavy
                    absDist >= 2 -> blurFilterMedium
                    distFromActive < 0 -> blurFilterLight
                    else -> null
                }
            } else null

            val fontSize = if (layout.line.isBackground) baseFontSize * 0.76f else baseFontSize

            if (isActive && layout.effectiveSyllables.isNotEmpty() && lyrics.precision != SyncPrecision.STATIC) {
                if (positionMs >= layout.line.startTimeMs - 100L && positionMs <= layout.line.endTimeMs + 150L) {
                    hasActiveWordAnimation = true
                }
                drawActiveSyllableLine(
                    canvas = canvas,
                    layout = layout,
                    startX = startMargin,
                    endX = startMargin + maxTextWidth,
                    offsetY = verticalOffset,
                    fontSize = fontSize,
                    positionMs = positionMs,
                    edgeFade = edgeFade
                )
            } else {
                drawStandardLine(
                    canvas = canvas,
                    layout = layout,
                    startX = startMargin,
                    endX = startMargin + maxTextWidth,
                    offsetY = verticalOffset,
                    fontSize = fontSize,
                    alpha = finalAlpha,
                    isActive = isActive,
                    blurFilter = depthBlur
                )
            }
        }

        canvas.restore()
        return when {
            isScrolling -> LYRICS_MOTION_SCROLLING
            hasActiveWordAnimation -> LYRICS_MOTION_ACTIVE_WORD
            else -> LYRICS_MOTION_IDLE
        }
    }

    private fun drawStandardLine(
        canvas: Canvas,
        layout: LaidOutLine,
        startX: Float,
        endX: Float,
        offsetY: Float,
        fontSize: Float,
        alpha: Float,
        isActive: Boolean,
        blurFilter: BlurMaskFilter?
    ) {
        linePaint.textSize = fontSize
        linePaint.maskFilter = blurFilter
        linePaint.color = Color.argb((alpha * 255).toInt().coerceIn(0, 255), 245, 248, 246)
        if (isActive) {
            linePaint.setShadowLayer(fontSize * 0.30f, 0f, 0f, Color.argb((alpha * 125).toInt(), 255, 255, 255))
        } else {
            linePaint.clearShadowLayer()
        }

        val alignRight = layout.isRtl || layout.line.isOppositeAligned
        linePaint.textAlign = if (alignRight) Paint.Align.RIGHT else Paint.Align.LEFT
        val anchorX = if (alignRight) endX else startX

        for (row in layout.rows) {
            canvas.drawText(row.fullText, anchorX, row.baselineY + offsetY, linePaint)
        }
        linePaint.maskFilter = null
        linePaint.clearShadowLayer()
    }

    private fun drawActiveSyllableLine(
        canvas: Canvas,
        layout: LaidOutLine,
        startX: Float,
        endX: Float,
        offsetY: Float,
        fontSize: Float,
        positionMs: Long,
        edgeFade: Float
    ) {
        val alignRight = layout.isRtl || layout.line.isOppositeAligned
        val isRtlFlow = layout.isRtl
        val fadeInt = (edgeFade * 255).toInt().coerceIn(0, 255)

        activeWordPaint.textSize = fontSize
        activeWordPaint.textAlign = Paint.Align.LEFT
        activeWordPaint.maskFilter = null

        for (row in layout.rows) {
            var cursorX = if (alignRight && !isRtlFlow) endX - row.totalWidth else startX

            for (token in row.tokens) {
                val progress = ((positionMs - token.startTimeMs).toFloat() / token.durationMs.toFloat())
                    .coerceIn(0f, 1f)

                val liftPx = if (progress in 0.01f..0.99f) {
                    -fontSize * 0.055f * sin(progress * PI).toFloat()
                } else 0f

                val drawX = if (isRtlFlow) {
                    endX - token.visualRightOffset
                } else {
                    cursorX
                }
                val baseline = row.baselineY + offsetY + liftPx

                when {
                    progress >= 1f -> {
                        activeWordPaint.shader = null
                        activeWordPaint.clearShadowLayer()
                        activeWordPaint.color = Color.argb(fadeInt, 255, 255, 255)
                        canvas.drawText(token.text, drawX, baseline, activeWordPaint)
                    }
                    progress <= 0f -> {
                        activeWordPaint.shader = null
                        activeWordPaint.clearShadowLayer()
                        activeWordPaint.color = Color.argb((edgeFade * 128).toInt(), 220, 226, 222)
                        canvas.drawText(token.text, drawX, baseline, activeWordPaint)
                    }
                    else -> {
                        val w = token.width.coerceAtLeast(1f)
                        wordSweepMatrix.reset()
                        if (isRtlFlow) {
                            wordSweepMatrix.postScale(-w, 1f)
                            wordSweepMatrix.postTranslate(drawX + w * (1.5f - progress), 0f)
                        } else {
                            wordSweepMatrix.postScale(w, 1f)
                            wordSweepMatrix.postTranslate(drawX + w * (progress - 0.5f), 0f)
                        }
                        wordSweepShader.setLocalMatrix(wordSweepMatrix)
                        activeWordPaint.shader = wordSweepShader
                        activeWordPaint.alpha = fadeInt
                        activeWordPaint.setShadowLayer(
                            fontSize * 0.30f,
                            0f,
                            0f,
                            Color.argb((edgeFade * 135 * progress).toInt(), 255, 255, 255)
                        )
                        canvas.drawText(token.text, drawX, baseline, activeWordPaint)
                    }
                }

                cursorX += token.width
            }
        }
        activeWordPaint.shader = null
        activeWordPaint.clearShadowLayer()
    }

    private fun drawInterludeDots(
        canvas: Canvas,
        x: Float,
        y: Float,
        dotRadius: Float,
        progress: Float,
        timeSec: Float
    ) {
        val spacing = dotRadius * 3.2f
        for (i in 0..2) {
            val segStart = i / 3f
            val segEnd = (i + 1) / 3f
            val localP = ((progress - segStart) / (segEnd - segStart)).coerceIn(0f, 1f)
            val pulse = 0.88f + 0.16f * sin(timeSec * 4.5f - i * 0.9f).toFloat()
            val alpha = (75 + (localP * 180).toInt()).coerceIn(60, 255)
            dotPaint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawCircle(x + dotRadius + i * spacing, y, dotRadius * pulse, dotPaint)
        }
    }

    private fun drawLoadingDots(canvas: Canvas, bounds: RectF, timeSec: Float) {
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val r = (bounds.height() * 0.016f).coerceIn(5f, 11f)
        for (i in -1..1) {
            val wave = 0.5f + 0.5f * sin(timeSec * 5.2f - i * 0.8f).toFloat()
            dotPaint.color = Color.argb((80 + wave * 175).toInt(), 255, 255, 255)
            canvas.drawCircle(cx + i * r * 3.4f, cy - wave * r * 1.4f, r, dotPaint)
        }
    }

    private fun drawCenteredStatus(
        canvas: Canvas,
        bounds: RectF,
        headline: String,
        subtitle: String,
        alpha: Float
    ) {
        statusPaint.textSize = (bounds.height() * 0.068f).coerceIn(22f, 44f)
        statusPaint.typeface = typefaceBold
        statusPaint.color = Color.argb((alpha * 235).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawText(headline, bounds.centerX(), bounds.centerY() - 10f, statusPaint)

        statusPaint.textSize = (bounds.height() * 0.042f).coerceIn(14f, 26f)
        statusPaint.typeface = typefaceNormal
        statusPaint.color = Color.argb((alpha * 175).toInt().coerceIn(0, 255), 220, 228, 224)
        canvas.drawText(subtitle, bounds.centerX(), bounds.centerY() + statusPaint.textSize * 1.65f, statusPaint)
    }

    /**
     * O(log N) binary-search active line lookup (v1.6):
     *  - Uses exact 0ms lookahead matching drawActiveSyllableLine.
     *  - Prioritizes currently-singing LEAD lines over short overlapping background vocals!
     */
    internal fun findActiveLineIndex(
        lines: List<LyricLine>,
        positionMs: Long,
        precision: SyncPrecision
    ): Int {
        if (lines.isEmpty() || precision == SyncPrecision.STATIC) return 0
        if (positionMs < lines[0].startTimeMs) return 0

        // Binary search for the highest index whose startTimeMs <= positionMs
        var lo = 0
        var hi = lines.lastIndex
        var lastStarted = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].startTimeMs <= positionMs) {
                lastStarted = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }

        // Scan backward in a small bounded window from lastStarted:
        // First active LEAD line found backward is the highest-index active lead line!
        var latestLead = -1
        var leadChecked = 0
        for (i in lastStarted downTo 0) {
            val line = lines[i]
            if (!line.isBackground) {
                if (latestLead < 0) latestLead = i
                if (positionMs <= line.endTimeMs) return i
                leadChecked++
                if (leadChecked >= 6) break
            }
        }

        return if (latestLead >= 0) latestLead else lastStarted
    }

    // --- Word Wrapping & Syllable Layout Cache ---

    private fun ensureLyricsLayout(
        lyrics: SyncedLyrics,
        baseFontSize: Float,
        lineSpacingScale: Float,
        maxWidth: Float,
        simulateWordSweep: Boolean
    ) {
        val fontInt = baseFontSize.toInt()
        val spacingQ = (lineSpacingScale * 100).toInt()
        val maxWInt = maxWidth.toInt()
        if (lyrics.trackKey == cachedLayoutTrackKey &&
            lyrics.lines.size == cachedLayoutLineCount &&
            fontInt == cachedLayoutFontInt &&
            spacingQ == cachedLayoutSpacingQ &&
            maxWInt == cachedLayoutMaxWInt &&
            simulateWordSweep == cachedLayoutSimSweep
        ) {
            return
        }
        cachedLayoutTrackKey = lyrics.trackKey
        cachedLayoutLineCount = lyrics.lines.size
        cachedLayoutFontInt = fontInt
        cachedLayoutSpacingQ = spacingQ
        cachedLayoutMaxWInt = maxWInt
        cachedLayoutSimSweep = simulateWordSweep

        val result = mutableListOf<LaidOutLine>()
        var cursorY = 0f

        for (line in lyrics.lines) {
            val fontSize = if (line.isBackground) baseFontSize * 0.76f else baseFontSize
            linePaint.textSize = fontSize
            val fm = linePaint.fontMetrics
            val rowHeight = (fm.descent - fm.ascent) * 1.12f
            val lineGap = baseFontSize * (if (line.isBackground) 0.35f else 0.54f) * lineSpacingScale

            val isRtl = containsRtl(line.text)
            val syllables = when {
                line.hasSyllables -> line.syllables
                simulateWordSweep -> synthesizeWordSyllables(line)
                else -> emptyList()
            }

            val rows = wrapLineIntoRows(line.text, syllables, maxWidth, cursorY, -fm.ascent, rowHeight)
            val topY = cursorY
            val totalHeight = rows.size * rowHeight
            val bottomY = topY + totalHeight

            result += LaidOutLine(
                line = line,
                effectiveSyllables = syllables,
                rows = rows,
                topY = topY,
                bottomY = bottomY,
                centerY = topY + totalHeight * 0.5f,
                isRtl = isRtl
            )

            cursorY = bottomY + lineGap
        }

        laidOutLines = result
    }

    private fun synthesizeWordSyllables(line: LyricLine): List<LyricSyllable> {
        val words = line.text.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val totalChars = words.sumOf { it.length }.coerceAtLeast(1)
        // Cap synthesized duration to natural vocal cadence so lines before long instrumental breaks
        // never stretch a few words over 10+ seconds!
        val naturalVocalCapMs = maxOf(1500L, totalChars * 115L + 650L)
        val usableDur = minOf((line.durationMs * 0.92f).toLong(), naturalVocalCapMs).coerceAtLeast(350L)

        var cursor = line.startTimeMs
        return words.mapIndexed { idx, word ->
            val fraction = word.length.toFloat() / totalChars.toFloat()
            val wordDur = (usableDur * fraction).toLong().coerceAtLeast(90L)
            val text = if (idx < words.lastIndex) "$word " else word
            val syl = LyricSyllable(
                text = text,
                startTimeMs = cursor,
                endTimeMs = cursor + wordDur,
                isPartOfWord = false
            )
            cursor += wordDur
            syl
        }
    }

    private fun wrapLineIntoRows(
        fullText: String,
        syllables: List<LyricSyllable>,
        maxWidth: Float,
        startY: Float,
        ascentOffset: Float,
        rowHeight: Float
    ): List<LaidOutRow> {
        if (syllables.isEmpty()) {
            val words = fullText.split(" ")
            val rows = mutableListOf<LaidOutRow>()
            var current = StringBuilder()
            var rowIndex = 0
            for (word in words) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (current.isNotEmpty() && linePaint.measureText(candidate) > maxWidth) {
                    val rowText = current.toString()
                    rows += LaidOutRow(
                        fullText = rowText,
                        tokens = emptyList(),
                        baselineY = startY + rowIndex * rowHeight + ascentOffset,
                        totalWidth = linePaint.measureText(rowText)
                    )
                    current = StringBuilder(word)
                    rowIndex++
                } else {
                    current = StringBuilder(candidate)
                }
            }
            if (current.isNotEmpty()) {
                val rowText = current.toString()
                rows += LaidOutRow(
                    fullText = rowText,
                    tokens = emptyList(),
                    baselineY = startY + rowIndex * rowHeight + ascentOffset,
                    totalWidth = linePaint.measureText(rowText)
                )
            }
            return rows
        }

        val rows = mutableListOf<LaidOutRow>()
        val currentTokens = mutableListOf<MeasuredToken>()
        var currentW = 0f
        var rowIndex = 0

        fun flushRow() {
            if (currentTokens.isEmpty()) return
            var rightAcc = 0f
            val finalized = currentTokens.map { tok ->
                rightAcc += tok.width
                tok.copy(visualRightOffset = rightAcc)
            }
            val joined = finalized.joinToString("") { it.text }.trimEnd()
            rows += LaidOutRow(
                fullText = joined,
                tokens = finalized,
                baselineY = startY + rowIndex * rowHeight + ascentOffset,
                totalWidth = currentW
            )
            currentTokens.clear()
            currentW = 0f
            rowIndex++
        }

        var idx = 0
        while (idx < syllables.size) {
            val cluster = mutableListOf<LyricSyllable>()
            while (idx < syllables.size) {
                val s = syllables[idx]
                cluster += s
                idx++
                if (!s.isPartOfWord || s.text.endsWith(" ")) break
            }

            val measuredCluster = cluster.mapIndexed { cIdx, s ->
                val needsSpace = !s.isPartOfWord && cIdx == cluster.lastIndex &&
                    idx < syllables.size && !s.text.endsWith(" ")
                val displayText = if (needsSpace) "${s.text} " else s.text
                MeasuredToken(
                    text = displayText,
                    width = linePaint.measureText(displayText),
                    startTimeMs = s.startTimeMs,
                    durationMs = s.durationMs,
                    visualRightOffset = 0f
                )
            }
            val clusterW = measuredCluster.sumOf { it.width.toDouble() }.toFloat()

            if (currentTokens.isNotEmpty() && currentW + clusterW > maxWidth) {
                flushRow()
            }
            currentTokens += measuredCluster
            currentW += clusterW
        }
        flushRow()

        return rows
    }

    private fun containsRtl(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0590'..'\u05FF' || ch in '\u0600'..'\u06FF') return true
        }
        return false
    }

    private fun smoothstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private data class MeasuredToken(
        val text: String,
        val width: Float,
        val startTimeMs: Long,
        val durationMs: Long,
        val visualRightOffset: Float
    )

    private data class LaidOutRow(
        val fullText: String,
        val tokens: List<MeasuredToken>,
        val baselineY: Float,
        val totalWidth: Float
    )

    private data class LaidOutLine(
        val line: LyricLine,
        val effectiveSyllables: List<LyricSyllable>,
        val rows: List<LaidOutRow>,
        val topY: Float,
        val bottomY: Float,
        val centerY: Float,
        val isRtl: Boolean
    )
}
