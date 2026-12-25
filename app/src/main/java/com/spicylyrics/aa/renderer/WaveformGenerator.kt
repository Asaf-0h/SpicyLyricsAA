package com.spicylyrics.aa.renderer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Generates deterministic, musical-looking waveform envelopes per track
 * (matching the mockup's expressive audio waveform inside the Liquid Glass bar).
 */
object WaveformGenerator {

    private var cachedTrackKey: String = ""
    private var cachedBarCount: Int = -1
    private var cachedBars: FloatArray = FloatArray(0)

    fun barsForTrack(trackKey: String, barCount: Int = 58): FloatArray {
        if (barCount == cachedBarCount && trackKey == cachedTrackKey && cachedBars.size == barCount) {
            return cachedBars
        }

        val rng = Random(trackKey.hashCode())
        val raw = FloatArray(barCount)

        // Layer low-frequency musical phrasing (intro -> verse -> chorus -> bridge -> outro)
        // with per-bar transient peaks so it looks like a real audio waveform.
        val phase1 = rng.nextDouble() * PI * 2.0
        val phase2 = rng.nextDouble() * PI * 2.0

        for (i in 0 until barCount) {
            val t = i.toDouble() / (barCount - 1).coerceAtLeast(1)
            val edgeEnvelope = sin(t * PI).coerceIn(0.18, 1.0)
            val phrase = 0.52 + 0.28 * sin(t * PI * 3.2 + phase1) + 0.20 * sin(t * PI * 7.5 + phase2)
            val transient = 0.35 + rng.nextDouble() * 0.65
            val height = (edgeEnvelope * phrase * transient).toFloat().coerceIn(0.12f, 1.0f)
            raw[i] = height
        }

        // Light 3-tap smoothing on valleys while keeping crisp peaks
        val smoothed = FloatArray(barCount)
        for (i in 0 until barCount) {
            val prev = raw[(i - 1).coerceAtLeast(0)]
            val curr = raw[i]
            val next = raw[(i + 1).coerceAtMost(barCount - 1)]
            smoothed[i] = (curr * 0.68f + (prev + next) * 0.16f).coerceIn(0.14f, 1.0f)
        }

        cachedTrackKey = trackKey
        cachedBarCount = barCount
        cachedBars = smoothed
        return smoothed
    }

    /**
     * Gentle live breathing modulation near the playhead while music is playing.
     */
    fun animatedBarHeight(
        baseHeight: Float,
        barIndex: Int,
        totalBars: Int,
        progress: Float,
        isPlaying: Boolean,
        timeSec: Float
    ): Float {
        if (!isPlaying) return baseHeight
        val barPos = barIndex.toFloat() / (totalBars - 1).coerceAtLeast(1)
        val dist = abs(barPos - progress)
        if (dist > 0.10f) return baseHeight
        val proximity = 1f - (dist / 0.10f)
        val pulse = 1f + 0.18f * proximity * sin(timeSec * 9.5f + barIndex * 0.85f).toFloat()
        return (baseHeight * pulse).coerceIn(0.14f, 1.0f)
    }
}
