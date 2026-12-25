package com.spicylyrics.aa.media

import com.spicylyrics.aa.lyrics.LyricLine
import com.spicylyrics.aa.lyrics.SyncPrecision
import com.spicylyrics.aa.lyrics.await
import com.spicylyrics.aa.renderer.GlassControlBarRenderer
import com.spicylyrics.aa.renderer.SpicyLyricsRenderer
import com.spicylyrics.aa.renderer.StackBlur
import com.spicylyrics.aa.renderer.WaveformGenerator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class PlaybackAndWaveformTest {

    @Test
    fun glassBarZonesNeverOverlapOnNarrowPortraitOrWidescreenCars() {
        val renderer = GlassControlBarRenderer()
        val testConfigs = listOf(
            Triple(0f, 480f, 78f),   // Car 3 narrow portrait (~6.15:1)
            Triple(0f, 640f, 88f),   // Car 1 vertical/square (~7.27:1)
            Triple(0f, 1180f, 100f)  // Car 2 widescreen Peugeot (11.8:1)
        )
        for ((left, right, height) in testConfigs) {
            val z = renderer.computeBarZones(left, right, height)
            val shuffleLeftEdge = z.shuffleX - z.iconRadius
            val repeatRightEdge = z.repeatX + z.iconRadius
            assertTrue(
                "Title overlapped Shuffle on ${right - left}x$height: titleRight=${z.titleRight}, shuffleLeft=$shuffleLeftEdge",
                z.titleRight + 10f <= shuffleLeftEdge
            )
            assertTrue(
                "Repeat overlapped Waveform/Time on ${right - left}x$height: repeatRight=$repeatRightEdge, waveLeft=${z.waveZoneLeft}",
                repeatRightEdge + 10f <= z.waveZoneLeft
            )
            assertTrue("Waveform zone too small", z.waveZoneRight - z.waveZoneLeft >= 64f)
        }
    }

    @Test
    fun interpolatedPositionAdvancesAccuratelyWhenPlaying() {
        val state = NowPlayingState(
            trackKey = "test|song",
            title = "Open Arms",
            artist = "SZA",
            durationMs = 247_000L,
            basePositionMs = 16_000L,
            lastPositionUpdateRealtimeMs = 10_000L,
            playbackSpeed = 1.0f,
            isPlaying = true
        )

        // 500ms later with +150ms user offset => 16,650ms
        assertEquals(16_650L, state.interpolatedPositionMs(nowRealtimeMs = 10_500L, syncOffsetMs = 150L))
    }

    @Test
    fun interpolatedPositionHoldsWhenPaused() {
        val state = NowPlayingState(
            trackKey = "test|song",
            title = "Open Arms",
            artist = "SZA",
            durationMs = 247_000L,
            basePositionMs = 16_000L,
            lastPositionUpdateRealtimeMs = 10_000L,
            playbackSpeed = 1.0f,
            isPlaying = false
        )

        assertEquals(16_000L, state.interpolatedPositionMs(nowRealtimeMs = 25_000L, syncOffsetMs = 0L))
    }

    @Test
    fun waveformGeneratorIsDeterministicAndNormalized() {
        val barsA = WaveformGenerator.barsForTrack("sza|open_arms", 56)
        val barsB = WaveformGenerator.barsForTrack("sza|open_arms", 56)
        assertEquals(56, barsA.size)
        assertArrayEquals(barsA, barsB, 0.0001f)
        assertTrue(barsA.all { it in 0.1f..1.0f })
    }

    @Test
    fun okHttpCallAwaitCancelsUnderlyingCallImmediatelyOnCoroutineCancel() = runBlocking {
        val canceled = AtomicBoolean(false)
        val enqueued = AtomicBoolean(false)
        val fakeCall = object : Call {
            override fun request(): Request = Request.Builder().url("https://example.com").build()
            override fun execute(): Response = throw UnsupportedOperationException()
            override fun enqueue(responseCallback: Callback) {
                enqueued.set(true)
                // Intentionally never responds to simulate a slow racing provider
            }
            override fun cancel() {
                canceled.set(true)
            }
            override fun isExecuted(): Boolean = enqueued.get()
            override fun isCanceled(): Boolean = canceled.get()
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = this
        }

        val job = launch {
            fakeCall.await()
        }
        delay(25L)
        assertTrue("Call should have been enqueued asynchronously", enqueued.get())
        assertFalse("Call should not be canceled yet", canceled.get())

        job.cancel()
        job.join()

        assertTrue("Canceling the coroutine MUST invoke call.cancel() immediately", canceled.get())
    }

    @Test
    fun adaptiveFramePacingSleepsAtZeroFpsWhenPausedAndUses15FpsInQuietGaps() {
        val renderer = SpicyLyricsRenderer()

        // 1. Paused with all animations settled -> true 0-FPS sleep (-1L)
        assertEquals(
            SpicyLyricsRenderer.RENDER_SLEEP_MS,
            renderer.computeNextFrameDelayMs(
                isCrossfading = false,
                isScrolling = false,
                isWordOrIntroAnimating = false,
                isFocusAnimating = false,
                hasTapFeedback = false,
                isArtworkPending = false,
                isLoading = false,
                hasTrack = true,
                isPlaying = false,
                isUserScrollingLyrics = false,
                remainingScrollReturnMs = 0L
            )
        )

        // 2. Paused while async artwork is still baking -> stay awake (50ms) so screen never freezes on fallback
        assertEquals(
            50L,
            renderer.computeNextFrameDelayMs(
                isCrossfading = false,
                isScrolling = false,
                isWordOrIntroAnimating = false,
                isFocusAnimating = false,
                hasTapFeedback = false,
                isArtworkPending = true,
                isLoading = false,
                hasTrack = true,
                isPlaying = false,
                isUserScrollingLyrics = false,
                remainingScrollReturnMs = 0L
            )
        )

        // 3. Playing during active word sweep -> 30fps (33ms)
        assertEquals(
            33L,
            renderer.computeNextFrameDelayMs(
                isCrossfading = false,
                isScrolling = false,
                isWordOrIntroAnimating = true,
                isFocusAnimating = false,
                hasTapFeedback = false,
                isArtworkPending = false,
                isLoading = false,
                hasTrack = true,
                isPlaying = true,
                isUserScrollingLyrics = false,
                remainingScrollReturnMs = 0L
            )
        )

        // 4. Playing during quiet inter-line instrumental gap -> 15fps (66ms)
        assertEquals(
            66L,
            renderer.computeNextFrameDelayMs(
                isCrossfading = false,
                isScrolling = false,
                isWordOrIntroAnimating = false,
                isFocusAnimating = false,
                hasTapFeedback = false,
                isArtworkPending = false,
                isLoading = false,
                hasTrack = true,
                isPlaying = true,
                isUserScrollingLyrics = false,
                remainingScrollReturnMs = 0L
            )
        )

        // 5. Active scroll / crossfade / focus transition -> 60fps (16ms)
        assertEquals(
            16L,
            renderer.computeNextFrameDelayMs(
                isCrossfading = false,
                isScrolling = true,
                isWordOrIntroAnimating = true,
                isFocusAnimating = false,
                hasTapFeedback = false,
                isArtworkPending = false,
                isLoading = false,
                hasTrack = true,
                isPlaying = true,
                isUserScrollingLyrics = false,
                remainingScrollReturnMs = 0L
            )
        )
    }

    @Test
    fun binarySearchFindActiveLineIndexPrioritizesLeadOverOverlappingBackground() {
        val renderer = SpicyLyricsRenderer()
        val lines = listOf(
            LyricLine("Intro line", 5_000L, 9_000L),
            LyricLine("Main chorus lead", 10_000L, 18_000L, isBackground = false),
            LyricLine("(yeah yeah)", 12_000L, 13_500L, isBackground = true),
            LyricLine("(ooh)", 14_000L, 15_000L, isBackground = true),
            LyricLine("Next verse", 25_000L, 29_000L)
        )

        // Before first line
        assertEquals(0, renderer.findActiveLineIndex(lines, 1_500L, SyncPrecision.SYLLABLE))
        // During overlapping background vocal at 14.5s -> MUST keep focus on lead line (index 1)
        assertEquals(1, renderer.findActiveLineIndex(lines, 14_500L, SyncPrecision.SYLLABLE))
        // During quiet gap at 21s -> stays on latest lead line (index 1), not bg line (index 3)
        assertEquals(1, renderer.findActiveLineIndex(lines, 21_000L, SyncPrecision.SYLLABLE))
        // At final line
        assertEquals(4, renderer.findActiveLineIndex(lines, 26_000L, SyncPrecision.SYLLABLE))
    }

    @Test
    fun stackBlurCachesDivisionTablePerRadius() {
        val t1 = StackBlur.getDivTable(16)
        val t2 = StackBlur.getDivTable(16)
        assertSame("StackBlur should reuse cached dv table for identical radius", t1, t2)
        // For radius=16: div=33, divsum=17*17=289 -> table[289] == 1, table[289*200] == 200
        assertEquals(1, t1[289])
        assertEquals(200, t1[289 * 200])
    }
}
