package com.spicylyrics.aa.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette

/**
 * Precomputed ambient backdrop & dynamic accent colors for a track.
 * The center album card bitmap is processed separately so live blur-slider tuning
 * updates smoothly without flashing/crossfading the ambient background.
 */
data class TrackVisualTheme(
    val artHash: Int,
    val ambientBitmap: Bitmap?,
    val dynamicAccentColor: Int,
    val primaryBgColor: Int,
    val secondaryBgColor: Int
) {
    companion object {
        const val SPOTIFY_GREEN = 0xFF1ED760.toInt()
        const val APPLE_GLASS_WHITE = 0xFFF2F6F4.toInt()

        fun defaultFallback(): TrackVisualTheme = TrackVisualTheme(
            artHash = 0,
            ambientBitmap = null,
            dynamicAccentColor = SPOTIFY_GREEN,
            primaryBgColor = Color.rgb(14, 34, 22),
            secondaryBgColor = Color.rgb(8, 16, 13)
        )
    }
}

object DynamicArtProcessor {

    fun processAmbientTheme(art: Bitmap?, artHash: Int): TrackVisualTheme {
        if (art == null || art.isRecycled || art.width <= 0 || art.height <= 0) {
            return TrackVisualTheme.defaultFallback()
        }

        // 1. Downscale ONCE to 84x84 and run Palette directly on it (skips Palette's full-res rescale!)
        val ambientSmall = Bitmap.createScaledBitmap(art, 84, 84, true)
        val palette = Palette.from(ambientSmall)
            .resizeBitmapArea(0)
            .maximumColorCount(16)
            .generate()
        val rawAccent = palette.getVibrantColor(
            palette.getLightVibrantColor(
                palette.getDominantColor(TrackVisualTheme.SPOTIFY_GREEN)
            )
        )
        val boostedAccent = boostAccentForDarkGlass(rawAccent)

        val primaryBg = darkenColor(
            palette.getDarkMutedColor(palette.getDominantColor(Color.rgb(18, 36, 22))),
            0.42f
        )
        val secondaryBg = darkenColor(
            palette.getDarkVibrantColor(Color.rgb(10, 22, 16)),
            0.34f
        )

        // 2. Blur the already-downscaled bitmap in-place (zero extra Bitmap allocation/copy)
        val ambientBlurred = StackBlur.blur(ambientSmall, radius = 16, inPlace = (ambientSmall !== art))
        if (ambientSmall !== art && ambientSmall !== ambientBlurred) {
            ambientSmall.recycle()
        }

        return TrackVisualTheme(
            artHash = artHash,
            ambientBitmap = ambientBlurred,
            dynamicAccentColor = boostedAccent,
            primaryBgColor = primaryBg,
            secondaryBgColor = secondaryBg
        )
    }

    /**
     * Builds the floating album card bitmap at any blur radius (0 = crisp sharp, 1..32 = StackBlur)
     * and optional rectangular/square outline edge fade (0.0f = crisp edges, 1.0f = deep feather along all 4 sides).
     */
    fun buildAlbumCardBitmap(art: Bitmap?, blurRadius: Int, edgeFade: Float = 0f): Bitmap? {
        if (art == null || art.isRecycled || art.width <= 0 || art.height <= 0) return null
        val r = blurRadius.coerceIn(0, 32)
        val fade = edgeFade.coerceIn(0f, 1f)
        val result: Bitmap = if (r == 0) {
            val target = 320
            val base = if (art.width > target || art.height > target) {
                Bitmap.createScaledBitmap(art, target, target, true)
            } else {
                art.copy(Bitmap.Config.ARGB_8888, fade > 0.01f)
            }
            if (fade > 0.01f && !base.isMutable) {
                val mutable = base.copy(Bitmap.Config.ARGB_8888, true)
                if (base !== art) base.recycle()
                mutable
            } else {
                base
            }
        } else {
            val dim = if (r >= 20) 160 else 220
            val scaled = Bitmap.createScaledBitmap(art, dim, dim, true)
            val blurred = StackBlur.blur(scaled, radius = r, inPlace = (scaled !== art))
            if (scaled !== art && scaled !== blurred) {
                scaled.recycle()
            }
            blurred
        }

        if (fade > 0.01f) {
            applySquareOutlineEdgeFade(result, fade)
        }
        return result
    }

    /**
     * Applies a smooth edge feather strictly following the SQUARE outline of the album art
     * (2 fast horizontal + vertical LinearGradient DST_IN passes ONCE offscreen — zero per-frame cost!).
     * Straight edges stay straight and melt smoothly into the ambient backdrop, while corners soften naturally.
     */
    private fun applySquareOutlineEdgeFade(bitmap: Bitmap, fadeAmount: Float) {
        if (bitmap.isRecycled || !bitmap.isMutable || bitmap.width <= 4 || bitmap.height <= 4) return
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        // Edge fade fraction along each side: 0.0 -> 0%, 1.0 -> 44% inward from every straight edge
        val f = (fadeAmount.coerceIn(0f, 1f) * 0.44f).coerceIn(0.01f, 0.45f)

        val colors = intArrayOf(
            Color.argb(0, 255, 255, 255),
            Color.argb(38, 255, 255, 255),
            Color.argb(128, 255, 255, 255),
            Color.argb(224, 255, 255, 255),
            Color.argb(255, 255, 255, 255),
            Color.argb(255, 255, 255, 255),
            Color.argb(224, 255, 255, 255),
            Color.argb(128, 255, 255, 255),
            Color.argb(38, 255, 255, 255),
            Color.argb(0, 255, 255, 255)
        )
        val positions = floatArrayOf(
            0f,
            f * 0.25f,
            f * 0.55f,
            f * 0.82f,
            f,
            1f - f,
            1f - f * 0.82f,
            1f - f * 0.55f,
            1f - f * 0.25f,
            1f
        )

        val canvas = Canvas(bitmap)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }

        // Pass 1: Horizontal left & right straight edge feather
        maskPaint.shader = LinearGradient(0f, 0f, w, 0f, colors, positions, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, maskPaint)

        // Pass 2: Vertical top & bottom straight edge feather
        maskPaint.shader = LinearGradient(0f, 0f, 0f, h, colors, positions, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, maskPaint)
    }

    private fun boostAccentForDarkGlass(color: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        hsl[1] = hsl[1].coerceIn(0.55f, 0.92f)
        hsl[2] = hsl[2].coerceIn(0.48f, 0.66f)
        return ColorUtils.HSLToColor(hsl)
    }

    private fun darkenColor(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
