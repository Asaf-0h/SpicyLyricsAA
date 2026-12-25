package com.spicylyrics.aa.car

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.spicylyrics.aa.R
import com.spicylyrics.aa.SpicyLyricsApp
import com.spicylyrics.aa.renderer.BarInteraction
import com.spicylyrics.aa.renderer.SpicyLyricsRenderer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Android Auto screen hosting the Spicy Lyrics + Liquid Glass Surface inside a NavigationTemplate.
 *
 * Phase 1: Dedicated HandlerThread + surfaceLock + adaptive frame pacing.
 * Phase 2:
 *  - Task 3: Fullscreen vertical touch scrolling (onScroll / onFling) + tap on any lyric line/word to Seek!
 *  - Task 7: Coolwalk Split-Screen detection — omits Action.PAN while rendered inside a compact
 *    Coolwalk Dashboard split-screen tile so Android Auto natively expands the tile to fullscreen on tap,
 *    and re-enables Action.PAN as soon as fullscreen expands!
 */
class SpicyLyricsCarScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {

    companion object {
        private const val TAG = "SpicyLyricsCarScreen"
    }

    private val app: SpicyLyricsApp = carContext.applicationContext as SpicyLyricsApp
    private val renderer = SpicyLyricsRenderer()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaceLock = Any()
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var activeSurface: Surface? = null
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var visibleArea: Rect? = null

    // Task 7: Track full-display reference bounds vs current tile size to detect Coolwalk Split-Screen
    private var maxObservedWidth: Int = 0
    private var maxObservedHeight: Int = 0

    @Volatile
    private var isCompactSplitScreen: Boolean = false

    @Volatile
    private var isRendering: Boolean = false

    private var stateWakeupJobs: List<Job> = emptyList()

    private val renderRunnable = object : Runnable {
        override fun run() {
            if (!isRendering) return
            val nextDelayMs = drawFrameSafely()
            // True 0-FPS sleep when paused/idle and all animations have settled;
            // woken instantaneously by stateWakeupJobs, surface events, or touch input!
            if (isRendering && nextDelayMs >= 0L) {
                renderHandler?.postDelayed(this, nextDelayMs.coerceIn(16L, 250L))
            }
        }
    }

    private val surfaceCallback = object : SurfaceCallback {

        override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
            Log.i(TAG, "Car Surface available: ${surfaceContainer.width}x${surfaceContainer.height} dpi=${surfaceContainer.dpi}")
            synchronized(surfaceLock) {
                activeSurface = surfaceContainer.surface
                surfaceWidth = surfaceContainer.width
                surfaceHeight = surfaceContainer.height
                if (surfaceWidth > maxObservedWidth) maxObservedWidth = surfaceWidth
                if (surfaceHeight > maxObservedHeight) maxObservedHeight = surfaceHeight
            }
            updateCompactSplitScreenState(surfaceContainer.width, surfaceContainer.height)
            app.acquireUiClient("car_screen")
            startRenderLoop()
        }

        override fun onVisibleAreaChanged(visibleArea: Rect) {
            val w: Int
            val h: Int
            synchronized(surfaceLock) {
                this@SpicyLyricsCarScreen.visibleArea = Rect(visibleArea)
                w = surfaceWidth
                h = surfaceHeight
            }
            if (w > 0 && h > 0) {
                // Also detect Coolwalk split-screen if visibleArea shrinks horizontally or vertically
                // (ignoring top-only ActionStrip shifts)
                val effectiveW = visibleArea.width().takeIf { it > 0 } ?: w
                val effectiveH = visibleArea.bottom.takeIf { it > 0 } ?: h
                updateCompactSplitScreenState(minOf(w, effectiveW), minOf(h, effectiveH))
            }
            requestImmediateFrame()
        }

        override fun onStableAreaChanged(stableArea: Rect) {
            var changed = false
            synchronized(surfaceLock) {
                if (visibleArea == null) {
                    visibleArea = Rect(stableArea)
                    changed = true
                }
            }
            if (changed) {
                requestImmediateFrame()
            }
        }

        override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
            Log.i(TAG, "Car Surface destroyed")
            stopRenderLoop()
            app.releaseUiClient("car_screen")
            synchronized(surfaceLock) {
                activeSurface = null
                surfaceWidth = 0
                surfaceHeight = 0
            }
            renderHandler?.post {
                synchronized(surfaceLock) {
                    if (activeSurface == null) {
                        renderer.release()
                    }
                }
            }
        }

        override fun onClick(x: Float, y: Float) {
            val track = app.effectiveTrack.value
            val lyrics = app.lyricsState.value
            val interaction = synchronized(surfaceLock) {
                renderer.handleTap(x, y, track, lyrics)
            }
            if (interaction != BarInteraction.None) {
                app.handleBarInteraction(interaction)
                requestImmediateFrame()
            }
        }

        override fun onScroll(distanceX: Float, distanceY: Float) {
            if (isCompactSplitScreen) return
            // Task 3: Fullscreen vertical scrolling through lyrics
            if (abs(distanceY) >= abs(distanceX) * 0.65f) {
                val scrolled = synchronized(surfaceLock) {
                    renderer.onScrollLyrics(distanceY)
                }
                if (scrolled) {
                    requestImmediateFrame()
                }
            }
        }

        override fun onFling(velocityX: Float, velocityY: Float) {
            if (isCompactSplitScreen) return
            if (abs(velocityX) > 1800f && abs(velocityX) > abs(velocityY) * 1.8f) {
                if (velocityX < 0f) {
                    app.handleBarInteraction(BarInteraction.SkipNext)
                } else {
                    app.handleBarInteraction(BarInteraction.SkipPrevious)
                }
                requestImmediateFrame()
            } else if (abs(velocityY) > abs(velocityX) * 1.15f && abs(velocityY) > 180f) {
                // Task 3: Smooth vertical fling momentum on lyrics
                val flung = synchronized(surfaceLock) {
                    renderer.onFlingLyrics(velocityY)
                }
                if (flung) {
                    requestImmediateFrame()
                }
            }
        }
    }

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) {
        ensureRenderThread()
        try {
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register SurfaceCallback", e)
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        ensureRenderThread()
        app.acquireUiClient("car_screen")
        val hasSurface = synchronized(surfaceLock) { activeSurface != null }
        if (hasSurface) {
            startRenderLoop()
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        stopRenderLoop()
        app.releaseUiClient("car_screen")
    }

    override fun onDestroy(owner: LifecycleOwner) {
        stopRenderLoop()
        app.releaseUiClient("car_screen")
        try {
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
        } catch (_: Exception) {
        }
        synchronized(surfaceLock) {
            activeSurface = null
            renderer.release()
        }
        renderThread?.quitSafely()
        renderThread = null
        renderHandler = null
    }

    override fun onGetTemplate(): Template {
        val settings = app.settings.value

        val actionStripBuilder = ActionStrip.Builder()
        if (settings.showCarActionStripControls) {
            actionStripBuilder
                .addAction(
                    Action.Builder()
                        .setIcon(carIcon(R.drawable.ic_car_prev))
                        .setOnClickListener { app.handleBarInteraction(BarInteraction.SkipPrevious) }
                        .build()
                )
                .addAction(
                    Action.Builder()
                        .setIcon(
                            carIcon(
                                if (app.effectiveTrack.value.isPlaying) R.drawable.ic_car_pause
                                else R.drawable.ic_car_play
                            )
                        )
                        .setOnClickListener {
                            app.handleBarInteraction(BarInteraction.TogglePlayPause)
                            invalidate()
                        }
                        .build()
                )
                .addAction(
                    Action.Builder()
                        .setIcon(carIcon(R.drawable.ic_car_next))
                        .setOnClickListener { app.handleBarInteraction(BarInteraction.SkipNext) }
                        .build()
                )
        } else {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setIcon(carIcon(R.drawable.ic_car_lyrics))
                    .setOnClickListener { app.forceReloadLyrics() }
                    .build()
            )
        }

        val builder = NavigationTemplate.Builder()
            .setActionStrip(actionStripBuilder.build())

        // Task 7: Only attach Action.PAN in Fullscreen!
        // In Coolwalk Dashboard Split-Screen, omitting Action.PAN prevents our SurfaceCallback from
        // swallowing taps, letting Android Auto natively maximize the tile to Fullscreen on tap!
        if (!isCompactSplitScreen) {
            val mapActionStrip = ActionStrip.Builder()
                .addAction(Action.Builder(Action.PAN).build())
                .build()
            builder
                .setMapActionStrip(mapActionStrip)
                .setPanModeListener { /* pan mode active/inactive */ }
        }

        return builder.build()
    }

    private fun updateCompactSplitScreenState(currentW: Int, currentH: Int) {
        if (currentW <= 0 || currentH <= 0) return
        val dm = carContext.resources.displayMetrics

        // Query true projected VirtualDisplay physical size (on many square/portrait car head units,
        // carContext.resources.displayMetrics reports ONLY the current split-screen tile size!)
        var physicalW = dm.widthPixels
        var physicalH = dm.heightPixels
        try {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                carContext.display
            } else {
                null
            } ?: (carContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.displays
                ?.firstOrNull { it.displayId != android.view.Display.DEFAULT_DISPLAY }

            val mode = display?.mode
            if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                physicalW = maxOf(physicalW, mode.physicalWidth)
                physicalH = maxOf(physicalH, mode.physicalHeight)
            }
        } catch (_: Throwable) {
        }

        val refW = maxOf(physicalW, maxObservedWidth).coerceAtLeast(1)
        val refH = maxOf(physicalH, maxObservedHeight).coerceAtLeast(1)

        // 1. Standard Coolwalk Split-Screen size drop (works on widescreen cars & after fullscreen observed)
        val shrunkFromFull = (currentW < refW * 0.84f) || (currentH < refH * 0.78f)

        // 2. Square / Portrait Head Unit Split-Screen heuristic (Refinement #4):
        // On vertical/near-square Android Auto displays, fullscreen is tall/square (h >= w * 0.85),
        // whereas Coolwalk Split-Screen stacks Weather + Media below our card, squeezing our card
        // into a wide horizontal rectangle (w > h * 1.12)!
        val isPortraitHost = (physicalH > physicalW * 1.02f) ||
            (carContext.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
        val squeezedHorizontalOnPortraitHost = isPortraitHost && (currentW > currentH * 1.12f)

        val compact = shrunkFromFull || squeezedHorizontalOnPortraitHost
        if (compact != isCompactSplitScreen) {
            Log.i(
                TAG,
                "Display mode changed: compactSplitScreen=$compact " +
                    "(surface=${currentW}x${currentH}, physical=${physicalW}x${physicalH}, " +
                    "dm=${dm.widthPixels}x${dm.heightPixels}, portraitHost=$isPortraitHost)"
            )
            isCompactSplitScreen = compact
            mainHandler.post {
                try {
                    invalidate()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun carIcon(resId: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()

    private fun ensureRenderThread() {
        if (renderThread == null || renderThread?.isAlive != true) {
            val thread = HandlerThread("SpicyCarRenderThread", Process.THREAD_PRIORITY_DISPLAY)
            thread.start()
            renderThread = thread
            renderHandler = Handler(thread.looper)
        }
    }

    private fun startRenderLoop() {
        ensureRenderThread()
        ensureStateWakeupCollectors()
        if (isRendering) {
            requestImmediateFrame()
            return
        }
        isRendering = true
        renderHandler?.removeCallbacks(renderRunnable)
        renderHandler?.post(renderRunnable)
    }

    private fun stopRenderLoop() {
        isRendering = false
        stopStateWakeupCollectors()
        renderHandler?.removeCallbacks(renderRunnable)
    }

    private fun ensureStateWakeupCollectors() {
        if (stateWakeupJobs.isNotEmpty()) return
        // Wake the 0-FPS sleeping render loop immediately on ANY track, playback, lyrics, or setting change!
        stateWakeupJobs = listOf(
            app.appScope.launch {
                app.effectiveTrack.drop(1).collect { requestImmediateFrame() }
            },
            app.appScope.launch {
                app.lyricsState.drop(1).collect { requestImmediateFrame() }
            },
            app.appScope.launch {
                app.settings.drop(1).collect { requestImmediateFrame() }
            }
        )
    }

    private fun stopStateWakeupCollectors() {
        stateWakeupJobs.forEach { it.cancel() }
        stateWakeupJobs = emptyList()
    }

    private fun requestImmediateFrame() {
        if (!isRendering) return
        renderHandler?.removeCallbacks(renderRunnable)
        renderHandler?.post(renderRunnable)
    }

    private fun drawFrameSafely(): Long {
        synchronized(surfaceLock) {
            val surface = activeSurface ?: return 250L
            val w = surfaceWidth
            val h = surfaceHeight
            if (!surface.isValid || w <= 0 || h <= 0) return 250L

            var canvas: Canvas? = null
            return try {
                canvas = try {
                    surface.lockHardwareCanvas()
                } catch (_: Throwable) {
                    if (surface.isValid) surface.lockCanvas(null) else null
                }
                if (canvas != null) {
                    renderer.render(
                        canvas = canvas,
                        width = w,
                        height = h,
                        visibleArea = visibleArea,
                        track = app.effectiveTrack.value,
                        lyricsState = app.lyricsState.value,
                        settings = app.settings.value
                    )
                } else {
                    100L
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Frame render error: ${t.message}")
                100L
            } finally {
                if (canvas != null) {
                    try {
                        if (surface.isValid) {
                            surface.unlockCanvasAndPost(canvas)
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "unlockCanvasAndPost error: ${t.message}")
                    }
                }
            }
        }
    }
}
