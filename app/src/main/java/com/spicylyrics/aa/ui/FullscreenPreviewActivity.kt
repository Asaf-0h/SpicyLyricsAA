package com.spicylyrics.aa.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Fullscreen landscape car-mode display on the Galaxy S24 phone screen.
 * Mirrors the exact Android Auto Surface output at full screen with keep-screen-on.
 */
class FullscreenPreviewActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val preview = SpicyPreviewView(this)
        setContentView(preview)

        WindowInsetsControllerCompat(window, preview).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStart() {
        super.onStart()
        (application as? com.spicylyrics.aa.SpicyLyricsApp)?.acquireUiClient("fullscreen_preview")
    }

    override fun onStop() {
        (application as? com.spicylyrics.aa.SpicyLyricsApp)?.releaseUiClient("fullscreen_preview")
        super.onStop()
    }
}
