# Spicy Lyrics AA — Android Auto & Companion App

An **Android Auto** (`androidx.car.app`) + Android companion app bringing the **Spicy Lyrics** experience to your car head unit: word/syllable-synced animated lyrics, dynamic blurred album-art ambient backdrop with square-outline edge fade, **Apple Liquid Glass** bottom control capsule with interactive waveform, and a real-time **Live Calibration Studio**.

---

## Highlights & Features

### 1. Apple Liquid Glass UI & 60fps Canvas Engine (`SpicyLyricsRenderer` + `GlassControlBarRenderer`)
- **Dynamic Ambient Backdrop:** Extracts track colors via AndroidX `Palette` + cached `StackBlur` with smooth 650ms crossfade between tracks.
- **Square-Outline Feathered Album Art:** Blurred center album cover dissolves smoothly along its square outline into the ambient backdrop, with live **Edge Fade (0%–100%)**, **Blur**, **Size**, **Opacity**, and **X/Y Position** sliders.
- **Apple Liquid Glass Control Bar:** Translucent vibrancy capsule with thin graded specular rim, **Clear Glass + Luminous Accent Rim** Play/Pause orb, crisp SF-style vector controls (Shuffle, Previous, Play/Pause, Next, Repeat/Repeat One), and a tap-to-seek **Audio Waveform** with glass scrubber thumb.
- **Responsive Across All Car Screens:** Automatic gutter-protected layout geometry from narrow vertical portrait displays to ultrawide head units, plus native **Android Auto Coolwalk Split-Screen** expansion to fullscreen.
- **Word & Syllable Karaoke Sync:** Smooth gradient word sweep, micro-lift, depth blur for surrounding lines, spring scroll physics, full **LTR + RTL (Hebrew/Arabic)** support, fullscreen touch scrolling/fling, and **tap any lyric line/word to seek**.
- **No-Lyrics Calm Transition:** When a song has no synced lyrics, the blurred cover gently focuses and scales into crisp artwork over the ambient backdrop (no jarring error text).

### 2. High-Speed Parallel Lyrics Pipeline (`LyricsRepository`)
- Fires enabled providers **concurrently** with truly cancellable OkHttp (`Call.await()`) so losing requests abort immediately when a top-tier match wins:
  1. **Spicy Lyrics Developer API** (`https://api.spicylyrics.org/v1`, optional Bearer API key — includes Spicy Community syncs).
  2. **LyricsPlus Word-Sync** (free, zero API key — word/syllable sync).
  3. **Better Lyrics TTML** (free, zero API key — TTML word/syllable & duet/background vocals).
  4. **LRCLIB** (free, zero API key — reliable fallback for indie & Hebrew tracks).
- Includes timestamp sanity validation (`LyricsSyncValidator`), per-host `ProviderCircuitBreaker`, 28-day local disk + LRU cache (`LyricsDiskCache`), and 30-minute in-memory negative cache.

### 3. Universal Media Tracking & Battery Efficiency
- **Works with any media player:** Spotify, YouTube Music, Apple Music, Samsung Music, Tidal, and more via `MediaSessionManager` + `NotificationListenerService`.
- **Active-UI Gating:** Zero background network or tracking work when disconnected from Android Auto and the companion app is closed.
- **True 0-FPS Sleep & Adaptive Pacing:** Sleeps at **0 FPS** when paused/idle (wakes instantaneously on any state or touch event), **15 FPS** during quiet instrumental gaps, **30 FPS** during active word sweep, and **60 FPS** during scroll/crossfade bursts.
- **Offscreen Caching & R8:** Baked static backdrop, glass shell, play orb, and vector `Path` caches; R8 minification + resource shrinking produces a ~3.7 MB release `.aab`.

---

## Building from Source

### Prerequisites
- **Android Studio** (Meerkat / Ladybug or newer) or **JDK 17–21** + **Android SDK 36** (`compileSdk = 36`, `minSdk = 29`).

### Debug Build
```bash
./gradlew assembleDebug
```
Windows (PowerShell):
```powershell
.\gradlew.bat assembleDebug
```
Output: `app/build/outputs/apk/debug/app-debug.apk`

### Signed Release Bundle (`.aab`) for Google Play Internal Testing
1. Copy `keystore.properties.example` to `keystore.properties` and fill in your keystore path & credentials (never commit `keystore.properties` or `*.jks`).
2. Run tests and build the signed R8-minified bundle:
```powershell
.\gradlew.bat testReleaseUnitTest bundleRelease
```
Output: `app/build/outputs/bundle/release/app-release.aab`

---

## Installing for Android Auto (No Root Required)

> **Note for Android 14+:** Android Auto only surfaces `CarAppService` apps installed with `com.android.vending` as the installer package (or distributed via Google Play).

1. **Google Play Console — Internal Testing (Recommended):**
   Upload your signed `app-release.aab` to a private **Internal Testing** track and install via Google Play. Works reliably across all cars and Android versions.
2. **ADB Installer Override (Development / Quick Test):**
   Connect your phone via USB Debugging and run:
   ```powershell
   adb install -r -i com.android.vending app\build\outputs\apk\debug\app-debug.apk
   ```
   (Or run `.\install-s24.ps1` on Windows.)

### First-Time Phone Setup
1. Open **Spicy Lyrics AA** on your phone at least once.
2. In the **Setup (הגדרת רכב)** tab, grant **Notification Access** so the app can read now-playing metadata and send transport controls.
3. (Optional) Paste a Spicy Lyrics Developer API key in **Settings & API**, or use the built-in zero-key word-synced providers immediately.
4. Use the **Live Calibration (תצוגה וכיול חי)** tab while parked to fine-tune font size, line spacing, sync offset, album art blur, edge fade, size, opacity, and position in real time on your car display.

---

## Project Structure

```text
app/src/main/java/com/spicylyrics/aa/
├── SpicyLyricsApp.kt                # Application singleton, Active-UI gating & shared OkHttpClient
├── car/
│   ├── SpicyCarAppService.kt        # Android Auto CarAppService & Session
│   └── SpicyLyricsCarScreen.kt      # NavigationTemplate + SurfaceCallback, 0-FPS sleep, Coolwalk Split-Screen
├── data/
│   └── SettingsRepository.kt        # DataStore preferences + instant in-memory live calibration overlay
├── lyrics/
│   ├── LyricsRepository.kt          # Parallel provider race, early-win, negative cache & diagnostics
│   ├── LyricsDiskCache.kt           # 28-day JSON disk + LRU cache
│   ├── LyricsSyncValidator.kt       # Timestamp validation & seconds-to-ms normalization
│   ├── SpicyLyricsApiProvider.kt    # Official Spicy Lyrics v1 API + Community syncs
│   ├── LyricsPlusProvider.kt        # LyricsPlus v2 word-synced JSON provider
│   ├── BetterLyricsProvider.kt      # Better Lyrics / Boidu TTML provider
│   ├── LrclibProvider.kt            # LRCLIB synced & search fallback
│   ├── TrackQueryNormalizer.kt      # Metadata cleanup ((feat.), multi-artist, "• Lossless")
│   ├── TtmlParser.kt / LrcParser.kt # TTML & Enhanced LRC parsers
│   ├── OkHttpExtensions.kt          # Truly cancellable Call.await()
│   └── ProviderCircuitBreaker.kt    # Per-host cooldown circuit breaker
├── media/
│   ├── MediaSessionTracker.kt       # Universal MediaSession observer + inSampleSize artwork decoder
│   └── SpicyNotificationListenerService.kt
├── renderer/
│   ├── SpicyLyricsRenderer.kt       # Main canvas renderer, lazy hero bake, binary-search sync & scroll
│   ├── GlassControlBarRenderer.kt   # Apple Liquid Glass capsule, Option B orb, cached icons & waveform
│   ├── DynamicArtPalette.kt         # Palette extraction, StackBlur & square-outline edge fade
│   ├── StackBlur.kt                 # Fast in-place StackBlur with cached division tables
│   └── WaveformGenerator.kt         # Deterministic audio waveform envelope & playhead breathing
└── ui/
    ├── MainActivity.kt              # Jetpack Compose companion app & Live Calibration Studio
    ├── FullscreenPreviewActivity.kt # Fullscreen landscape car-mode phone view
    └── SpicyPreviewView.kt          # Shared Canvas preview View with 0-FPS sleep
```

---

## License

MIT License — see [LICENSE](LICENSE) for details.
