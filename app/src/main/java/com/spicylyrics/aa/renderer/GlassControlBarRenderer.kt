package com.spicylyrics.aa.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import com.spicylyrics.aa.media.NowPlayingState
import java.util.Locale

sealed interface BarInteraction {
    data object None : BarInteraction
    data object TogglePlayPause : BarInteraction
    data object SkipNext : BarInteraction
    data object SkipPrevious : BarInteraction
    data object ToggleShuffle : BarInteraction
    data object CycleRepeat : BarInteraction
    data class SeekTo(val positionMs: Long) : BarInteraction
}

/**
 * Renders the floating Apple Liquid Glass bottom player capsule.
 *
 * Phase 1 + Phase 2 Upgrades:
 *  - Task 1 (Performance): Entire glass capsule shell is baked ONCE per (barWidth, barHeight, artHash)
 *    into an offscreen Bitmap; zero per-frame clipPath, blur shadow, shader, or Path allocations.
 *  - Task 4 (Real Icons): True Apple/Spotify-standard vector Shuffle (S-curves + arrowheads) and
 *    Repeat/Loop (split rounded arrows + '1' badge for Repeat One) with active indicator dots.
 *  - Task 5 (Apple Liquid Glass Polish): Multi-layer depth with dual ambient/contact shadow, subtle
 *    saturated album refraction inside the glass, top meniscus specular sheen, bottom caustic bounce,
 *    dual-rim angular specular border, and responsive proportions for both portrait & widescreen cars.
 */
class GlassControlBarRenderer {

    private val barRect = RectF()
    private val tmpRect = RectF()
    private val srcRect = Rect()
    private val localBarRect = RectF()
    private val localInnerRimRect = RectF()
    private val localClipPath = Path()

    // Cached vector icon paths (built ONLY when bar geometry changes — zero per-frame Bezier rebuilds!)
    private val playPath = Path()
    private val prevSkipPath = Path()
    private val nextSkipPath = Path()
    private val shufflePath1 = Path()
    private val shufflePath2 = Path()
    private val shuffleArrowsPath = Path()
    private val repeatTopPath = Path()
    private val repeatBottomPath = Path()
    private val repeatArrowsPath = Path()

    // Cached layout zones & icon geometry fingerprint (zero per-frame allocations)
    private var cachedZones: BarLayoutZones? = null
    private var cachedZonesLeft: Float = Float.NaN
    private var cachedZonesRight: Float = Float.NaN
    private var cachedZonesHeight: Float = Float.NaN
    private var cachedIconsTop: Float = Float.NaN
    private var cachedIconsBottom: Float = Float.NaN
    private var cachedIconsCenterY: Float = Float.NaN
    private var cachedIconsControlX: Float = Float.NaN
    private var cachedIconsBarH: Float = Float.NaN

    // Touch hit-boxes updated only when bar geometry changes
    private val shuffleHit = RectF()
    private val prevHit = RectF()
    private val playHit = RectF()
    private val nextHit = RectF()
    private val repeatHit = RectF()
    private val waveformHit = RectF()

    private var lastPressedZone: String? = null
    private var lastPressTimestampMs: Long = 0L

    // Offscreen cached Liquid Glass shell (primitive key — zero per-frame String allocation)
    private var cachedShellBitmap: Bitmap? = null
    private var cachedShellW: Int = -1
    private var cachedShellH: Int = -1
    private var cachedShellArtHash: Int = Int.MIN_VALUE
    private var cachedShellHasBmp: Boolean = false
    private var cachedShellPad: Float = 0f

    // Offscreen cached Liquid Glass Play/Pause orb (baked ONCE per radius + accentColor)
    private var cachedPlayOrbBitmap: Bitmap? = null
    private var cachedPlayOrbRadiusInt: Int = -1
    private var cachedPlayOrbAccent: Int = Int.MIN_VALUE
    private var cachedPlayOrbPad: Float = 0f

    // Cached strings & measured widths (avoids TextUtils.ellipsize, measureText & String.format every frame)
    private var cachedRawTitle: String = ""
    private var cachedRawArtist: String = ""
    private var cachedTitleAvailW: Int = -1
    private var cachedTitleBarH: Int = -1
    private var cachedTitleStr: String = ""
    private var cachedArtistStr: String = ""
    private var cachedTimeBarH: Int = -1
    private var cachedBaseTimeW: Float = 0f
    private var lastElapsedSec: Long = -1L
    private var cachedElapsedStr: String = "0:00"
    private var cachedElapsedW: Float = 0f
    private var lastDurationSec: Long = -1L
    private var cachedDurationStr: String = "0:00"
    private var cachedDurationW: Float = 0f

    private val shellBlitPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ambientShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backdropBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        // Gentle saturation vibrancy so album hues breathe softly through the translucent glass
        val cm = ColorMatrix().apply { setSaturation(1.45f) }
        colorFilter = ColorMatrixColorFilter(cm)
    }
    private val glassFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomCausticPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    // Reusable paints for offscreen Liquid Glass Play/Pause Orb bake + glass scrubber thumb
    private val orbHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val orbClipPath = Path()
    private val thumbRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f
    }

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    private val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(184, 238, 242, 240)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(218, 244, 248, 246)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val repeatOnePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val playCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pressGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(58, 255, 255, 255)
    }

    fun getBarBounds(): RectF = barRect

    fun hasActivePressFeedback(nowRealtimeMs: Long): Boolean =
        (nowRealtimeMs - lastPressTimestampMs) < 220L

    fun release() {
        cachedShellBitmap?.recycle()
        cachedShellBitmap = null
        cachedShellW = -1
        cachedShellH = -1
        cachedShellArtHash = Int.MIN_VALUE
        cachedPlayOrbBitmap?.recycle()
        cachedPlayOrbBitmap = null
        cachedPlayOrbRadiusInt = -1
        cachedPlayOrbAccent = Int.MIN_VALUE
        cachedZones = null
    }

    fun draw(
        canvas: Canvas,
        safeBounds: RectF,
        track: NowPlayingState,
        positionMs: Long,
        accentColor: Int,
        ambientBitmap: Bitmap?,
        ambientArtHash: Int,
        timeSec: Float,
        nowRealtimeMs: Long
    ) {
        val safeW = safeBounds.width()
        val safeH = safeBounds.height()
        if (safeW < 200f || safeH < 120f) return

        val barHeight = (safeH * 0.145f).coerceIn(66f, 106f)
        val horizMargin = (safeW * 0.050f).coerceIn(18f, 80f)
        val bottomMargin = (safeH * 0.038f).coerceIn(12f, 36f)

        val left = safeBounds.left + horizMargin
        val right = safeBounds.right - horizMargin
        val bottom = safeBounds.bottom - bottomMargin
        val top = bottom - barHeight

        barRect.set(left, top, right, bottom)

        // 1. Blit pre-baked Apple Liquid Glass capsule shell
        ensureShellBaked(barRect.width(), barRect.height(), ambientBitmap, ambientArtHash)
        cachedShellBitmap?.let { shell ->
            if (!shell.isRecycled) {
                canvas.drawBitmap(shell, left - cachedShellPad, top - cachedShellPad, shellBlitPaint)
            }
        }

        // 2. Bulletproof gutter-protected layout geometry (cached per bar rect — zero per-frame alloc)
        val zones = getOrComputeBarZones(left, right, barHeight)
        val centerY = barRect.centerY()
        ensureIconGeometryCached(zones, centerY, barHeight, top, bottom)

        drawTrackInfo(canvas, zones.titleLeft, zones.titleRight, centerY, barHeight, track)
        drawControls(canvas, zones, centerY, barHeight, track, accentColor, nowRealtimeMs)
        drawWaveformSection(
            canvas = canvas,
            left = zones.waveZoneLeft,
            right = zones.waveZoneRight,
            centerY = centerY,
            barHeight = barHeight,
            track = track,
            positionMs = positionMs,
            accentColor = accentColor,
            timeSec = timeSec
        )
    }

    internal data class BarLayoutZones(
        val titleLeft: Float,
        val titleRight: Float,
        val controlsCenterX: Float,
        val playRadius: Float,
        val iconRadius: Float,
        val primaryStep: Float,
        val secondaryStep: Float,
        val shuffleX: Float,
        val prevX: Float,
        val playX: Float,
        val nextX: Float,
        val repeatX: Float,
        val waveZoneLeft: Float,
        val waveZoneRight: Float
    )

    private fun getOrComputeBarZones(barLeft: Float, barRight: Float, barHeight: Float): BarLayoutZones {
        val existing = cachedZones
        if (existing != null &&
            cachedZonesLeft == barLeft &&
            cachedZonesRight == barRight &&
            cachedZonesHeight == barHeight
        ) {
            return existing
        }
        val computed = computeBarZones(barLeft, barRight, barHeight)
        cachedZones = computed
        cachedZonesLeft = barLeft
        cachedZonesRight = barRight
        cachedZonesHeight = barHeight
        return computed
    }

    internal fun computeBarZones(barLeft: Float, barRight: Float, barHeight: Float): BarLayoutZones {
        val barWidth = (barRight - barLeft).coerceAtLeast(200f)
        val aspect = barWidth / barHeight.coerceAtLeast(1f)
        // Smooth 0..1 factor: 0 = narrow portrait car (~6:1), 1 = wide landscape car (>=9:1, approved HIG spacing)
        val t = ((aspect - 6.0f) / 3.0f).coerceIn(0f, 1f)

        val padH = barHeight * lerp(0.26f, 0.44f, t)
        val innerLeft = barLeft + padH
        val innerRight = barRight - padH
        val innerW = (innerRight - innerLeft).coerceAtLeast(100f)

        val playRadius = barHeight * lerp(0.235f, 0.275f, t)
        val iconRadius = barHeight * lerp(0.118f, 0.145f, t)
        var primaryStep = barHeight * lerp(0.49f, 0.72f, t)
        var secondaryStep = barHeight * lerp(0.92f, 1.36f, t)
        val safetyGutter = (barHeight * lerp(0.18f, 0.24f, t)).coerceAtLeast(12f)

        // Ensure controls cluster never consumes more than 44% of innerW even on ultra-narrow displays
        val maxControlsHalfW = (innerW * 0.22f).coerceAtLeast(playRadius * 2.5f)
        val rawControlsHalfW = secondaryStep + iconRadius
        if (rawControlsHalfW > maxControlsHalfW) {
            val shrink = (maxControlsHalfW - iconRadius) / secondaryStep.coerceAtLeast(1f)
            primaryStep *= shrink
            secondaryStep *= shrink
        }
        val controlsHalfW = secondaryStep + iconRadius

        // Position controls center cleanly with guaranteed space for both title (left) and waveform (right)
        val minTitleW = (innerW * 0.21f).coerceAtLeast(56f)
        val minWaveW = (innerW * 0.27f).coerceAtLeast(88f)
        val minCenterX = innerLeft + minTitleW + safetyGutter + controlsHalfW
        val maxCenterX = innerRight - minWaveW - safetyGutter - controlsHalfW
        val desiredCenterX = innerLeft + innerW * 0.46f
        val controlsCenterX = if (minCenterX <= maxCenterX) {
            desiredCenterX.coerceIn(minCenterX, maxCenterX)
        } else {
            (minCenterX + maxCenterX) * 0.5f
        }

        val titleRight = (controlsCenterX - controlsHalfW - safetyGutter).coerceAtLeast(innerLeft + 36f)
        val waveZoneLeft = (controlsCenterX + controlsHalfW + safetyGutter).coerceAtMost(innerRight - 64f)

        return BarLayoutZones(
            titleLeft = innerLeft,
            titleRight = titleRight,
            controlsCenterX = controlsCenterX,
            playRadius = playRadius,
            iconRadius = iconRadius,
            primaryStep = primaryStep,
            secondaryStep = secondaryStep,
            shuffleX = controlsCenterX - secondaryStep,
            prevX = controlsCenterX - primaryStep,
            playX = controlsCenterX,
            nextX = controlsCenterX + primaryStep,
            repeatX = controlsCenterX + secondaryStep,
            waveZoneLeft = waveZoneLeft,
            waveZoneRight = innerRight
        )
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun ensureShellBaked(
        barW: Float,
        barH: Float,
        ambientBitmap: Bitmap?,
        artHash: Int
    ) {
        val bw = barW.toInt().coerceAtLeast(1)
        val bh = barH.toInt().coerceAtLeast(1)
        val hasBmp = ambientBitmap != null && !ambientBitmap.isRecycled
        if (bw == cachedShellW &&
            bh == cachedShellH &&
            artHash == cachedShellArtHash &&
            hasBmp == cachedShellHasBmp &&
            cachedShellBitmap != null &&
            !cachedShellBitmap!!.isRecycled
        ) {
            return
        }

        val pad = (barH * 0.36f).coerceIn(18f, 36f)
        val bmpW = (bw + pad * 2f).toInt().coerceAtLeast(1)
        val bmpH = (bh + pad * 2f).toInt().coerceAtLeast(1)

        val existing = cachedShellBitmap
        val targetBmp = if (existing != null && !existing.isRecycled && existing.isMutable &&
            existing.width == bmpW && existing.height == bmpH
        ) {
            existing.eraseColor(Color.TRANSPARENT)
            existing
        } else {
            existing?.recycle()
            Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        }
        val c = Canvas(targetBmp)

        localBarRect.set(pad, pad, pad + bw, pad + bh)
        val radius = bh * 0.5f
        localClipPath.reset()
        localClipPath.addRoundRect(localBarRect, radius, radius, Path.Direction.CW)

        // 1. Single airy ambient shadow (no heavy dark contact ring)
        ambientShadowPaint.color = Color.argb(36, 0, 0, 0)
        ambientShadowPaint.setShadowLayer(bh * 0.28f, 0f, bh * 0.09f, Color.argb(86, 0, 0, 0))
        c.drawRoundRect(localBarRect, radius, radius, ambientShadowPaint)

        // 2. Clipped breathable Apple Liquid Glass interior (translucent vibrancy)
        c.save()
        c.clipPath(localClipPath)

        // Soft refracted album hues bleeding gently through the crystal surface
        if (hasBmp) {
            val bmp = ambientBitmap!!
            srcRect.set(0, (bmp.height * 0.66f).toInt(), bmp.width, bmp.height)
            backdropBitmapPaint.alpha = 108
            c.drawBitmap(bmp, srcRect, localBarRect, backdropBitmapPaint)
        }

        // Translucent smoked-glass vibrancy wash (lets real backdrop colors shine through!)
        glassFillPaint.shader = LinearGradient(
            localBarRect.left, localBarRect.top, localBarRect.left, localBarRect.bottom,
            intArrayOf(
                Color.argb(44, 255, 255, 255),
                Color.argb(64, 20, 24, 24),
                Color.argb(94, 12, 16, 16)
            ),
            floatArrayOf(0f, 0.44f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(localBarRect, glassFillPaint)

        // Delicate top inner sheen (Liquid Glass upper meniscus glow)
        topSheenPaint.shader = LinearGradient(
            localBarRect.left, localBarRect.top, localBarRect.left, localBarRect.top + bh * 0.38f,
            intArrayOf(
                Color.argb(48, 255, 255, 255),
                Color.argb(12, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        tmpRect.set(
            localBarRect.left + radius * 0.14f,
            localBarRect.top + 0.8f,
            localBarRect.right - radius * 0.14f,
            localBarRect.top + bh * 0.38f
        )
        c.drawRoundRect(tmpRect, radius * 0.40f, radius * 0.40f, topSheenPaint)

        // Whisper-light bottom caustic reflection
        bottomCausticPaint.shader = LinearGradient(
            localBarRect.left, localBarRect.bottom - bh * 0.20f, localBarRect.left, localBarRect.bottom,
            intArrayOf(
                Color.argb(0, 255, 255, 255),
                Color.argb(18, 240, 248, 246)
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        tmpRect.set(
            localBarRect.left + radius * 0.20f,
            localBarRect.bottom - bh * 0.20f,
            localBarRect.right - radius * 0.20f,
            localBarRect.bottom - 1.0f
        )
        c.drawRoundRect(tmpRect, radius * 0.30f, radius * 0.30f, bottomCausticPaint)

        c.restore()

        // 3. Single thin (~1dp) graded Specular Rim: bright top (~34%) -> whisper sides (~7%) -> subtle bottom (~15%)
        outerBorderPaint.strokeWidth = (bh * 0.014f).coerceIn(1.0f, 1.45f)
        outerBorderPaint.shader = LinearGradient(
            localBarRect.left, localBarRect.top, localBarRect.left, localBarRect.bottom,
            intArrayOf(
                Color.argb(86, 255, 255, 255),
                Color.argb(24, 255, 255, 255),
                Color.argb(16, 255, 255, 255),
                Color.argb(38, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.28f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRoundRect(localBarRect, radius, radius, outerBorderPaint)

        cachedShellBitmap = targetBmp
        cachedShellPad = pad
        cachedShellW = bw
        cachedShellH = bh
        cachedShellArtHash = artHash
        cachedShellHasBmp = hasBmp
    }

    /**
     * Pre-bakes Option B ("Clear Glass + Luminous Accent Rim") Play/Pause Orb ONCE per
     * (playRadius, accentColor): almost-clear translucent glass with a whisper album tint
     * and a crisp glowing accent-tinted specular ring (VisionOS / Apple Music aesthetic).
     */
    private fun ensurePlayOrbBaked(playRadius: Float, accentColor: Int) {
        val rInt = (playRadius * 10f).toInt().coerceAtLeast(10)
        if (rInt == cachedPlayOrbRadiusInt &&
            accentColor == cachedPlayOrbAccent &&
            cachedPlayOrbBitmap != null &&
            !cachedPlayOrbBitmap!!.isRecycled
        ) {
            return
        }

        val pad = (playRadius * 0.40f).coerceAtLeast(8f)
        val dim = ((playRadius + pad) * 2f).toInt().coerceAtLeast(4)
        val existing = cachedPlayOrbBitmap
        val targetBmp = if (existing != null && !existing.isRecycled && existing.isMutable &&
            existing.width == dim && existing.height == dim
        ) {
            existing.eraseColor(Color.TRANSPARENT)
            existing
        } else {
            existing?.recycle()
            Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        }

        val c = Canvas(targetBmp)
        val cx = dim * 0.5f
        val cy = dim * 0.5f

        // 1. Tight, refined accent whisper halo around the specular ring
        orbHaloPaint.shader = RadialGradient(
            cx, cy, playRadius * 1.24f,
            intArrayOf(
                withAlpha(accentColor, 0),
                withAlpha(accentColor, 34),
                withAlpha(accentColor, 0)
            ),
            floatArrayOf(0.68f, 0.86f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, playRadius * 1.24f, orbHaloPaint)

        // 2. Almost-clear translucent glass body (frosty white top -> whisper album tint below)
        orbBodyPaint.shader = LinearGradient(
            cx, cy - playRadius, cx, cy + playRadius,
            intArrayOf(
                Color.argb(44, 255, 255, 255),
                withAlpha(accentColor, 34),
                withAlpha(accentColor, 62)
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, playRadius, orbBodyPaint)

        // 3. Delicate upper meniscus specular sheen clipped inside the orb
        orbClipPath.reset()
        orbClipPath.addCircle(cx, cy, playRadius, Path.Direction.CW)
        c.save()
        c.clipPath(orbClipPath)
        orbSheenPaint.shader = LinearGradient(
            cx, cy - playRadius, cx, cy - playRadius * 0.14f,
            intArrayOf(
                Color.argb(72, 255, 255, 255),
                Color.argb(14, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        tmpRect.set(cx - playRadius * 0.74f, cy - playRadius + 0.8f, cx + playRadius * 0.74f, cy - playRadius * 0.12f)
        c.drawOval(tmpRect, orbSheenPaint)
        c.restore()

        // 4. Luminous accent-colored specular ring (Option B signature VisionOS rim)
        val topRimColor = blendWithWhite(accentColor, 0.56f)
        orbRimPaint.strokeWidth = (playRadius * 0.068f).coerceIn(1.35f, 2.0f)
        orbRimPaint.shader = LinearGradient(
            cx, cy - playRadius, cx, cy + playRadius,
            intArrayOf(
                withAlpha(topRimColor, 218),
                withAlpha(accentColor, 180),
                withAlpha(accentColor, 128)
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, playRadius - orbRimPaint.strokeWidth * 0.5f, orbRimPaint)

        cachedPlayOrbBitmap = targetBmp
        cachedPlayOrbRadiusInt = rInt
        cachedPlayOrbAccent = accentColor
        cachedPlayOrbPad = dim * 0.5f
    }

    private fun drawTrackInfo(
        canvas: Canvas,
        left: Float,
        right: Float,
        centerY: Float,
        barHeight: Float,
        track: NowPlayingState
    ) {
        val availW = (right - left - 4f).coerceAtLeast(36f)
        val availWInt = availW.toInt()
        val barHInt = barHeight.toInt()
        titlePaint.textSize = (barHeight * 0.235f).coerceIn(13f, 23.5f)
        artistPaint.textSize = (barHeight * 0.175f).coerceIn(10.5f, 17f)

        val rawTitle = if (track.hasTrack) track.title else "Spicy Lyrics AA"
        val rawArtist = if (track.hasTrack) track.artist else "הפעל מוזיקה בכל נגן"

        if (availWInt != cachedTitleAvailW ||
            barHInt != cachedTitleBarH ||
            rawTitle != cachedRawTitle ||
            rawArtist != cachedRawArtist
        ) {
            cachedRawTitle = rawTitle
            cachedRawArtist = rawArtist
            cachedTitleAvailW = availWInt
            cachedTitleBarH = barHInt
            cachedTitleStr = TextUtils.ellipsize(rawTitle, titlePaint, availW, TextUtils.TruncateAt.END).toString()
            cachedArtistStr = TextUtils.ellipsize(rawArtist, artistPaint, availW, TextUtils.TruncateAt.END).toString()
        }

        val titleCenterX = left + (right - left) * 0.50f
        titlePaint.textAlign = Paint.Align.CENTER
        artistPaint.textAlign = Paint.Align.CENTER

        canvas.drawText(cachedTitleStr, titleCenterX, centerY - barHeight * 0.04f, titlePaint)
        canvas.drawText(cachedArtistStr, titleCenterX, centerY + barHeight * 0.23f, artistPaint)
    }

    private fun ensureIconGeometryCached(
        zones: BarLayoutZones,
        centerY: Float,
        barHeight: Float,
        barTop: Float,
        barBottom: Float
    ) {
        if (cachedIconsTop == barTop &&
            cachedIconsBottom == barBottom &&
            cachedIconsCenterY == centerY &&
            cachedIconsControlX == zones.controlsCenterX &&
            cachedIconsBarH == barHeight
        ) {
            return
        }
        cachedIconsTop = barTop
        cachedIconsBottom = barBottom
        cachedIconsCenterY = centerY
        cachedIconsControlX = zones.controlsCenterX
        cachedIconsBarH = barHeight

        val playRadius = zones.playRadius
        val r = zones.iconRadius
        val hitHalf = (zones.primaryStep * 0.44f).coerceAtLeast(22f)

        shuffleHit.set(zones.shuffleX - hitHalf, barTop, zones.shuffleX + hitHalf, barBottom)
        prevHit.set(zones.prevX - hitHalf, barTop, zones.prevX + hitHalf, barBottom)
        playHit.set(zones.playX - playRadius * 1.42f, barTop, zones.playX + playRadius * 1.42f, barBottom)
        nextHit.set(zones.nextX - hitHalf, barTop, zones.nextX + hitHalf, barBottom)
        repeatHit.set(zones.repeatX - hitHalf, barTop, zones.repeatX + hitHalf, barBottom)

        // 1. Play triangle path (soft SF-Symbols rounded vertices)
        val pr = playRadius * 0.45f
        val offset = pr * 0.14f
        buildRoundedTrianglePath(
            path = playPath,
            x1 = zones.playX - pr * 0.62f + offset, y1 = centerY - pr * 0.96f,
            x2 = zones.playX + pr * 0.94f + offset, y2 = centerY,
            x3 = zones.playX - pr * 0.62f + offset, y3 = centerY + pr * 0.96f,
            cornerFrac = 0.16f
        )

        // 2. Skip Previous / Next triangle paths (soft rounded vertices)
        buildSkipTrianglePath(prevSkipPath, zones.prevX, centerY, r, isNext = false)
        buildSkipTrianglePath(nextSkipPath, zones.nextX, centerY, r, isNext = true)

        // 3. Shuffle S-curves + combined arrowheads path
        val scx = zones.shuffleX
        val slx = scx - r * 0.95f
        val srx = scx + r * 0.72f
        val sTopY = centerY - r * 0.54f
        val sBotY = centerY + r * 0.54f
        shufflePath1.reset()
        shufflePath1.moveTo(slx, sBotY)
        shufflePath1.cubicTo(scx - r * 0.12f, sBotY, scx - r * 0.12f, sTopY, srx, sTopY)

        shufflePath2.reset()
        shufflePath2.moveTo(slx, sTopY)
        shufflePath2.cubicTo(scx - r * 0.38f, sTopY, scx - r * 0.26f, centerY - r * 0.18f, scx - r * 0.14f, centerY - r * 0.14f)
        shufflePath2.moveTo(scx + r * 0.10f, centerY + r * 0.16f)
        shufflePath2.cubicTo(scx + r * 0.24f, centerY + r * 0.36f, scx + r * 0.36f, sBotY, srx, sBotY)

        val ah = r * 0.36f
        val aw = r * 0.42f
        shuffleArrowsPath.reset()
        appendArrowhead(shuffleArrowsPath, srx + aw * 0.65f, sTopY, aw, ah, pointingRight = true)
        appendArrowhead(shuffleArrowsPath, srx + aw * 0.65f, sBotY, aw, ah, pointingRight = true)

        // 4. Repeat / Loop tracks + combined arrowheads path
        val rcx = zones.repeatX
        val rlx = rcx - r * 0.92f
        val rrx = rcx + r * 0.92f
        val rTopY = centerY - r * 0.56f
        val rBotY = centerY + r * 0.56f
        val corner = r * 0.44f

        repeatTopPath.reset()
        repeatTopPath.moveTo(rlx, centerY - r * 0.04f)
        repeatTopPath.lineTo(rlx, rTopY + corner)
        repeatTopPath.quadTo(rlx, rTopY, rlx + corner, rTopY)
        repeatTopPath.lineTo(rrx - r * 0.28f, rTopY)

        repeatBottomPath.reset()
        repeatBottomPath.moveTo(rrx, centerY + r * 0.04f)
        repeatBottomPath.lineTo(rrx, rBotY - corner)
        repeatBottomPath.quadTo(rrx, rBotY, rrx - corner, rBotY)
        repeatBottomPath.lineTo(rlx + r * 0.28f, rBotY)

        repeatArrowsPath.reset()
        appendArrowhead(repeatArrowsPath, rrx + aw * 0.18f, rTopY, aw, ah, pointingRight = true)
        appendArrowhead(repeatArrowsPath, rlx - aw * 0.18f, rBotY, aw, ah, pointingRight = false)
    }

    private fun buildSkipTrianglePath(path: Path, cx: Float, cy: Float, r: Float, isNext: Boolean) {
        val dir = if (isNext) 1f else -1f
        buildRoundedTrianglePath(
            path = path,
            x1 = cx - dir * r * 0.82f, y1 = cy - r * 0.80f,
            x2 = cx + dir * r * 0.54f, y2 = cy,
            x3 = cx - dir * r * 0.82f, y3 = cy + r * 0.80f,
            cornerFrac = 0.14f
        )
    }

    private fun buildRoundedTrianglePath(
        path: Path,
        x1: Float, y1: Float,
        x2: Float, y2: Float,
        x3: Float, y3: Float,
        cornerFrac: Float
    ) {
        path.reset()
        val f = cornerFrac.coerceIn(0.05f, 0.25f)
        val p12x = lerp(x1, x2, f); val p12y = lerp(y1, y2, f)
        val p21x = lerp(x2, x1, f); val p21y = lerp(y2, y1, f)
        val p23x = lerp(x2, x3, f); val p23y = lerp(y2, y3, f)
        val p32x = lerp(x3, x2, f); val p32y = lerp(y3, y2, f)
        val p31x = lerp(x3, x1, f); val p31y = lerp(y3, y1, f)
        val p13x = lerp(x1, x3, f); val p13y = lerp(y1, y3, f)

        path.moveTo(p12x, p12y)
        path.lineTo(p21x, p21y)
        path.quadTo(x2, y2, p23x, p23y)
        path.lineTo(p32x, p32y)
        path.quadTo(x3, y3, p31x, p31y)
        path.lineTo(p13x, p13y)
        path.quadTo(x1, y1, p12x, p12y)
        path.close()
    }

    private fun appendArrowhead(
        path: Path,
        tipX: Float,
        tipY: Float,
        width: Float,
        halfHeight: Float,
        pointingRight: Boolean
    ) {
        val dir = if (pointingRight) 1f else -1f
        path.moveTo(tipX, tipY)
        path.lineTo(tipX - dir * width, tipY - halfHeight)
        path.lineTo(tipX - dir * width, tipY + halfHeight)
        path.close()
    }

    private fun drawControls(
        canvas: Canvas,
        zones: BarLayoutZones,
        centerY: Float,
        barHeight: Float,
        track: NowPlayingState,
        accentColor: Int,
        nowRealtimeMs: Long
    ) {
        val playRadius = zones.playRadius
        val iconR = zones.iconRadius

        val shuffleX = zones.shuffleX
        val prevX = zones.prevX
        val playX = zones.playX
        val nextX = zones.nextX
        val repeatX = zones.repeatX

        val pressActive = (nowRealtimeMs - lastPressTimestampMs) < 180L
        fun drawPressFeedback(zone: String, cx: Float) {
            if (pressActive && lastPressedZone == zone) {
                canvas.drawCircle(cx, centerY, playRadius * 1.25f, pressGlowPaint)
            }
        }

        // 1. Standard Vector Shuffle Icon + active indicator dot
        drawPressFeedback("shuffle", shuffleX)
        val shuffleColor = if (track.shuffleEnabled) accentColor else Color.argb(174, 240, 244, 242)
        drawShuffleIcon(canvas, shuffleX, centerY, iconR, shuffleColor, track.shuffleEnabled)

        // 2. Previous icon (|<)
        drawPressFeedback("prev", prevX)
        drawSkipIcon(canvas, prevSkipPath, prevX, centerY, iconR, isNext = false, Color.argb(242, 255, 255, 255))

        // 3. Option B: Clear Glass + Luminous Accent Rim Play/Pause Orb (pre-baked offscreen)
        drawPressFeedback("play", playX)
        ensurePlayOrbBaked(playRadius, accentColor)
        cachedPlayOrbBitmap?.let { orb ->
            if (!orb.isRecycled) {
                canvas.drawBitmap(orb, playX - cachedPlayOrbPad, centerY - cachedPlayOrbPad, shellBlitPaint)
            }
        }

        val glyphColor = Color.argb(252, 255, 255, 255)
        if (track.isPlaying) {
            drawPauseGlyph(canvas, playX, centerY, playRadius * 0.42f, glyphColor)
        } else {
            iconFillPaint.color = glyphColor
            canvas.drawPath(playPath, iconFillPaint)
        }

        // 4. Next icon (>|)
        drawPressFeedback("next", nextX)
        drawSkipIcon(canvas, nextSkipPath, nextX, centerY, iconR, isNext = true, Color.argb(242, 255, 255, 255))

        // 5. Standard Vector Repeat / Loop Icon (with '1' for Repeat One + active dot)
        drawPressFeedback("repeat", repeatX)
        val repeatColor = if (track.repeatMode > 0) accentColor else Color.argb(174, 240, 244, 242)
        drawRepeatIcon(canvas, repeatX, centerY, iconR, repeatColor, track.repeatMode)
    }

    private fun drawWaveformSection(
        canvas: Canvas,
        left: Float,
        right: Float,
        centerY: Float,
        barHeight: Float,
        track: NowPlayingState,
        positionMs: Long,
        accentColor: Int,
        timeSec: Float
    ) {
        val barHInt = barHeight.toInt()
        timePaint.textSize = (barHeight * 0.165f).coerceIn(10f, 16f)
        val timeFontChanged = barHInt != cachedTimeBarH
        if (timeFontChanged) {
            cachedTimeBarH = barHInt
            cachedBaseTimeW = timePaint.measureText("0:00")
        }
        val timeGap = (barHeight * 0.09f).coerceIn(6f, 11f)

        val elapsedSec = (positionMs / 1000L).coerceAtLeast(0L)
        if (elapsedSec != lastElapsedSec || timeFontChanged) {
            if (elapsedSec != lastElapsedSec) {
                lastElapsedSec = elapsedSec
                cachedElapsedStr = formatSec(elapsedSec)
            }
            cachedElapsedW = maxOf(cachedBaseTimeW, timePaint.measureText(cachedElapsedStr))
        }
        val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
        if (durationSec != lastDurationSec || timeFontChanged) {
            if (durationSec != lastDurationSec) {
                lastDurationSec = durationSec
                cachedDurationStr = formatSec(durationSec)
            }
            cachedDurationW = maxOf(cachedBaseTimeW, timePaint.measureText(cachedDurationStr))
        }

        val textBaseline = centerY - (timePaint.descent() + timePaint.ascent()) * 0.5f
        // Align strictly LEFT at `left` and RIGHT at `right` so timestamps NEVER protrude into Repeat!
        timePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedElapsedStr, left, textBaseline, timePaint)
        timePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(cachedDurationStr, right, textBaseline, timePaint)

        val waveLeft = left + cachedElapsedW + timeGap
        val waveRight = right - cachedDurationW - timeGap
        val waveW = (waveRight - waveLeft).coerceAtLeast(24f)
        val maxWaveHalfH = barHeight * 0.23f

        waveformHit.set(waveLeft - 6f, barRect.top, waveRight + 6f, barRect.bottom)

        val progress = if (track.durationMs > 0L) {
            (positionMs.toFloat() / track.durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        val barCount = (waveW / 6.2f).toInt().coerceIn(10, 64)
        val bars = WaveformGenerator.barsForTrack(track.trackKey.ifEmpty { "default" }, barCount)
        val slotW = waveW / barCount
        val strokeW = (slotW * 0.42f).coerceIn(1.6f, 3.2f)
        val barCorner = strokeW * 0.5f
        val playedColor = blendWithWhite(accentColor, 0.14f)
        val unplayedColor = Color.argb(64, 255, 255, 255) // Clean white ~25%

        for (i in 0 until barCount) {
            val frac = i.toFloat() / (barCount - 1).coerceAtLeast(1)
            val hNorm = WaveformGenerator.animatedBarHeight(
                baseHeight = bars[i],
                barIndex = i,
                totalBars = barCount,
                progress = progress,
                isPlaying = track.isPlaying,
                timeSec = timeSec
            )
            val halfH = (maxWaveHalfH * hNorm).coerceAtLeast(2.2f)
            val cx = waveLeft + slotW * (i + 0.5f)
            val isActive = frac <= progress

            wavePaint.color = if (isActive) playedColor else unplayedColor
            tmpRect.set(cx - strokeW * 0.5f, centerY - halfH, cx + strokeW * 0.5f, centerY + halfH)
            canvas.drawRoundRect(tmpRect, barCorner, barCorner, wavePaint)
        }

        // Delicate Liquid Glass scrubber thumb at current playback position
        val headX = waveLeft + waveW * progress
        val headRadius = (barHeight * 0.064f).coerceIn(4.0f, 6.8f)
        haloPaint.color = withAlpha(accentColor, 72)
        canvas.drawCircle(headX, centerY, headRadius * 1.80f, haloPaint)
        playCirclePaint.color = Color.argb(232, 255, 255, 255)
        canvas.drawCircle(headX, centerY, headRadius, playCirclePaint)
        thumbRimPaint.color = Color.argb(175, 255, 255, 255)
        canvas.drawCircle(headX, centerY, headRadius, thumbRimPaint)
    }

    fun handleTap(x: Float, y: Float, track: NowPlayingState, nowRealtimeMs: Long): BarInteraction {
        if (!barRect.contains(x, y)) return BarInteraction.None

        return when {
            playHit.contains(x, y) -> {
                markPressed("play", nowRealtimeMs)
                BarInteraction.TogglePlayPause
            }
            prevHit.contains(x, y) -> {
                markPressed("prev", nowRealtimeMs)
                BarInteraction.SkipPrevious
            }
            nextHit.contains(x, y) -> {
                markPressed("next", nowRealtimeMs)
                BarInteraction.SkipNext
            }
            shuffleHit.contains(x, y) -> {
                markPressed("shuffle", nowRealtimeMs)
                BarInteraction.ToggleShuffle
            }
            repeatHit.contains(x, y) -> {
                markPressed("repeat", nowRealtimeMs)
                BarInteraction.CycleRepeat
            }
            waveformHit.contains(x, y) && track.durationMs > 0L -> {
                val frac = ((x - waveformHit.left) / waveformHit.width()).coerceIn(0f, 1f)
                BarInteraction.SeekTo((frac * track.durationMs).toLong())
            }
            else -> BarInteraction.None
        }
    }

    private fun markPressed(zone: String, nowMs: Long) {
        lastPressedZone = zone
        lastPressTimestampMs = nowMs
    }

    // --- Crisp Standard Vector Icons (Material / Apple Music geometry, zero per-frame allocations) ---

    private fun drawPauseGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        iconFillPaint.color = color
        val barW = r * 0.52f
        val gap = r * 0.36f
        val corner = barW * 0.35f
        tmpRect.set(cx - gap - barW, cy - r, cx - gap, cy + r)
        canvas.drawRoundRect(tmpRect, corner, corner, iconFillPaint)
        tmpRect.set(cx + gap, cy - r, cx + gap + barW, cy + r)
        canvas.drawRoundRect(tmpRect, corner, corner, iconFillPaint)
    }

    private fun drawSkipIcon(canvas: Canvas, trianglePath: Path, cx: Float, cy: Float, r: Float, isNext: Boolean, color: Int) {
        iconFillPaint.color = color
        val dir = if (isNext) 1f else -1f
        canvas.drawPath(trianglePath, iconFillPaint)
        val barX = cx + dir * r * 0.68f
        tmpRect.set(barX - r * 0.16f, cy - r * 0.82f, barX + r * 0.16f, cy + r * 0.82f)
        canvas.drawRoundRect(tmpRect, r * 0.12f, r * 0.12f, iconFillPaint)
    }

    /**
     * Standard Shuffle icon rendered from pre-cached S-curve & arrowhead paths.
     */
    private fun drawShuffleIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int,
        active: Boolean
    ) {
        val sw = (r * 0.175f).coerceIn(1.6f, 2.5f)
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = sw
        iconFillPaint.color = color

        canvas.drawPath(shufflePath1, iconStrokePaint)
        canvas.drawPath(shufflePath2, iconStrokePaint)
        canvas.drawPath(shuffleArrowsPath, iconFillPaint)

        if (active) {
            canvas.drawCircle(cx, cy + r * 1.18f, (r * 0.15f).coerceIn(1.7f, 2.6f), iconFillPaint)
        }
    }

    /**
     * Standard Repeat / Loop icon rendered from pre-cached track & arrowhead paths.
     */
    private fun drawRepeatIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int,
        repeatMode: Int
    ) {
        val sw = (r * 0.175f).coerceIn(1.6f, 2.5f)
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = sw
        iconFillPaint.color = color

        canvas.drawPath(repeatTopPath, iconStrokePaint)
        canvas.drawPath(repeatBottomPath, iconStrokePaint)
        canvas.drawPath(repeatArrowsPath, iconFillPaint)

        // Repeat One: crisp centered '1' badge
        if (repeatMode == 2) {
            repeatOnePaint.color = color
            repeatOnePaint.textSize = (r * 0.88f).coerceIn(8.5f, 14f)
            val baseY = cy - (repeatOnePaint.descent() + repeatOnePaint.ascent()) * 0.5f
            canvas.drawText("1", cx, baseY, repeatOnePaint)
        }

        if (repeatMode > 0) {
            canvas.drawCircle(cx, cy + r * 1.18f, (r * 0.15f).coerceIn(1.7f, 2.6f), iconFillPaint)
        }
    }

    private fun formatSec(totalSec: Long): String {
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun blendWithWhite(color: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        val r = (Color.red(color) + (255 - Color.red(color)) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(color) + (255 - Color.green(color)) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) + (255 - Color.blue(color)) * t).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun isVeryLightColor(color: Int): Boolean {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return lum > 212
    }
}
