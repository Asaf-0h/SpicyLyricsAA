package com.spicylyrics.aa.ui

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.spicylyrics.aa.SpicyLyricsApp
import com.spicylyrics.aa.renderer.BarInteraction
import com.spicylyrics.aa.renderer.SpicyLyricsRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Interactive preview View sharing SpicyLyricsRenderer with Android Auto:
 *  - Throttled to <=30fps while animating and sleeps at TRUE 0 FPS when paused/idle.
 *  - Wakes instantaneously on any track, playback, lyrics, settings, visibility, or touch event.
 *  - Supports vertical touch scrolling + fling on lyrics AND tap-to-seek on any lyric word/line.
 */
class SpicyPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val app: SpicyLyricsApp = context.applicationContext as SpicyLyricsApp
    private val renderer = SpicyLyricsRenderer()
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeupJobs: List<Job> = emptyList()
    private var attached = false
    private var windowVisible = true

    private val nextFrameRunnable = Runnable {
        if (attached && windowVisible && visibility == VISIBLE) {
            invalidate()
        }
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val interaction = renderer.handleTap(
                    x = e.x,
                    y = e.y,
                    track = app.effectiveTrack.value,
                    lyricsState = app.lyricsState.value
                )
                if (interaction != BarInteraction.None) {
                    app.handleBarInteraction(interaction)
                    performClick()
                    invalidate()
                    return true
                }
                return false
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (abs(distanceY) >= abs(distanceX) * 0.65f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (renderer.onScrollLyrics(distanceY)) {
                        invalidate()
                        return true
                    }
                }
                return false
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (abs(velocityY) > abs(velocityX) * 1.15f && abs(velocityY) > 180f) {
                    if (renderer.onFlingLyrics(velocityY)) {
                        invalidate()
                        return true
                    }
                }
                return false
            }
        }
    )

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        windowVisible = windowVisibility == VISIBLE
        startWakeupCollectors()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopWakeupCollectors()
        removeCallbacks(nextFrameRunnable)
        renderer.release()
        super.onDetachedFromWindow()
    }

    private fun startWakeupCollectors() {
        if (wakeupJobs.isNotEmpty()) return
        val wake: () -> Unit = {
            if (attached && windowVisible && visibility == VISIBLE) {
                removeCallbacks(nextFrameRunnable)
                invalidate()
            }
        }
        wakeupJobs = listOf(
            viewScope.launch { app.effectiveTrack.drop(1).collect { wake() } },
            viewScope.launch { app.lyricsState.drop(1).collect { wake() } },
            viewScope.launch { app.settings.drop(1).collect { wake() } }
        )
    }

    private fun stopWakeupCollectors() {
        wakeupJobs.forEach { it.cancel() }
        wakeupJobs = emptyList()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        removeCallbacks(nextFrameRunnable)
        if (attached && windowVisible && this.visibility == VISIBLE) {
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val recommendedDelayMs = renderer.render(
            canvas = canvas,
            width = width,
            height = height,
            visibleArea = null,
            track = app.effectiveTrack.value,
            lyricsState = app.lyricsState.value,
            settings = app.settings.value
        )
        removeCallbacks(nextFrameRunnable)
        // True 0-FPS sleep when renderer signals RENDER_SLEEP_MS (-1L); woken immediately by Flow/touch!
        if (attached && windowVisible && visibility == VISIBLE && recommendedDelayMs >= 0L) {
            val delay = recommendedDelayMs.coerceAtLeast(33L)
            postDelayed(nextFrameRunnable, delay)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
