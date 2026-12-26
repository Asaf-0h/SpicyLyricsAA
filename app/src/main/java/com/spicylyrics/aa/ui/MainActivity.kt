package com.spicylyrics.aa.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.spicylyrics.aa.SpicyLyricsApp
import com.spicylyrics.aa.data.AccentMode
import com.spicylyrics.aa.data.AppSettings
import com.spicylyrics.aa.lyrics.LyricsLoadState
import com.spicylyrics.aa.media.NowPlayingState
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val SpicyGreen = Color(0xFF1ED760)
private val DeepBg = Color(0xFF090D0B)
private val GlassCardBg = Color(0xCC141C18)
private val GlassBorder = Color(0x33FFFFFF)

private val SpicyDarkScheme = darkColorScheme(
    primary = SpicyGreen,
    onPrimary = Color(0xFF06160C),
    background = DeepBg,
    surface = Color(0xFF101714),
    surfaceVariant = Color(0xFF17221C),
    onBackground = Color(0xFFF2F6F3),
    onSurface = Color(0xFFF2F6F3)
)

class MainActivity : ComponentActivity() {

    private lateinit var app: SpicyLyricsApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as SpicyLyricsApp

        setContent {
            MaterialTheme(colorScheme = SpicyDarkScheme) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    SpicyCompanionRoot(app = app)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.acquireUiClient("main_activity")
    }

    override fun onStop() {
        app.releaseUiClient("main_activity")
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        app.mediaTracker.checkNotificationPermission()
    }
}

@Composable
private fun SpicyCompanionRoot(app: SpicyLyricsApp) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val settings by app.settings.collectAsState()
    val track by app.effectiveTrack.collectAsState()
    val lyricsState by app.lyricsState.collectAsState()
    val hasNotifAccess by app.mediaTracker.hasNotificationPermission.collectAsState()

    Scaffold(
        containerColor = DeepBg,
        bottomBar = {
            NavigationBar(
                containerColor = Color(0xFF0D1310),
                tonalElevation = 0.dp
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                    label = { Text("תצוגה וכיול חי") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Rounded.DirectionsCar, contentDescription = null) },
                    label = { Text("הגדרת רכב") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                    label = { Text("הגדרות ו-API") }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF0F2016), DeepBg, Color(0xFF070A08))
                    )
                )
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> LiveCalibrationTab(
                    app = app,
                    settings = settings,
                    track = track,
                    lyricsState = lyricsState,
                    hasNotifAccess = hasNotifAccess,
                    onGoToSetup = { selectedTab = 1 }
                )
                1 -> SetupTab(
                    app = app,
                    track = track,
                    lyricsState = lyricsState,
                    hasNotifAccess = hasNotifAccess
                )
                2 -> SettingsTab(
                    app = app,
                    settings = settings
                )
            }
        }
    }
}

@Composable
private fun LiveCalibrationTab(
    app: SpicyLyricsApp,
    settings: AppSettings,
    track: NowPlayingState,
    lyricsState: LyricsLoadState,
    hasNotifAccess: Boolean,
    onGoToSetup: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header + pinned live 16:9 Android Auto preview so sliders update visibly in real time!
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Spicy Lyrics AA",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "שינויים כאן מתעדכנים מיידית על מסך הרכב בזמן אמת",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFA8B5AE),
                    fontSize = 11.sp
                )
            }
            SourceBadge(lyricsState)
        }

        // Pinned Interactive 16:9 Android Auto Surface Preview
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9.2f)
                .clip(RoundedCornerShape(18.dp))
                .border(1.dp, GlassBorder, RoundedCornerShape(18.dp))
        ) {
            AndroidView(
                factory = { ctx -> SpicyPreviewView(ctx) },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Scrollable live calibration controls underneath the pinned preview
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Quick action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        context.startActivity(Intent(context, FullscreenPreviewActivity::class.java))
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = SpicyGreen)
                ) {
                    Icon(Icons.Rounded.Fullscreen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("מסך מלא", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }

                OutlinedButton(
                    onClick = { app.forceReloadLyrics() },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    border = BorderStroke(1.dp, GlassBorder)
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("רענן", fontSize = 13.sp)
                }

                OutlinedButton(
                    onClick = { scope.launch { app.settingsRepository.resetVisualCalibration() } },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    border = BorderStroke(1.dp, GlassBorder)
                ) {
                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("איפוס", fontSize = 13.sp)
                }
            }

            if (!hasNotifAccess && !settings.demoModeEnabled) {
                GlassCard(borderColor = Color(0x88FFB74D)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Color(0xFFFFB74D))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("נדרשת הרשאת גישה להתראות", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 13.sp)
                            Text("אשר גישה בלשונית הגדרת רכב כדי לקלוט שירים.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFD0DBD4))
                        }
                        OutlinedButton(onClick = onGoToSetup) { Text("הגדר") }
                    }
                }
            }

            // 1. Live Lyrics Typography Calibration (Font Size + Quick Presets + Line Spacing)
            GlassCard {
                Text("כיול מילים (חי בזמן אמת)", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))

                // Quick presets for 6 lines / 4 lines / Huge 3 lines
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "6 שורות" to 1.0f,
                        "4 שורות (מומלץ)" to 1.45f,
                        "ענק (3 שורות)" to 1.85f
                    ).forEach { (label, targetScale) ->
                        val selected = kotlin.math.abs(settings.fontScale - targetScale) < 0.08f
                        FilterChip(
                            selected = selected,
                            onClick = {
                                app.settingsRepository.previewCalibration(settings) { copy(fontScale = targetScale) }
                                app.settingsRepository.commitLiveCalibration()
                            },
                            label = { Text(label, fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = SpicyGreen.copy(alpha = 0.25f),
                                selectedLabelColor = Color.White
                            )
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))
                CalibrationSlider(
                    label = "גודל פונט מילים",
                    valueText = "${(settings.fontScale * 100).roundToInt()}%",
                    value = settings.fontScale,
                    range = 0.70f..2.20f,
                    onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(fontScale = v) } },
                    onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                )

                CalibrationSlider(
                    label = "מרווח בין שורות",
                    valueText = "${(settings.lineSpacingScale * 100).roundToInt()}%",
                    value = settings.lineSpacingScale,
                    range = 0.65f..1.60f,
                    onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(lineSpacingScale = v) } },
                    onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                )

                CalibrationSlider(
                    label = "סנכרון תזמון מילים (Sync Offset)",
                    valueText = "${if (settings.syncOffsetMs >= 0) "+" else ""}${settings.syncOffsetMs}ms",
                    value = settings.syncOffsetMs.toFloat(),
                    range = -1000f..1000f,
                    onValueChange = { v ->
                        val snapped = (v / 50f).roundToInt() * 50L
                        app.settingsRepository.previewCalibration(settings) { copy(syncOffsetMs = snapped) }
                    },
                    onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                )
            }

            // 2. Live Album Art Calibration (Size, Blur, Opacity, X Position, Y Position, Background Dim)
            GlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("כיול תמונת אלבום (חי בזמן אמת)", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 15.sp)
                    Switch(
                        checked = settings.showCenterAlbumCard,
                        onCheckedChange = { v -> scope.launch { app.settingsRepository.updateShowCenterAlbumCard(v) } },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = SpicyGreen)
                    )
                }

                if (settings.showCenterAlbumCard) {
                    CalibrationSlider(
                        label = "גודל התמונה",
                        valueText = "${(settings.albumCardSize * 100).roundToInt()}%",
                        value = settings.albumCardSize,
                        range = 0.25f..1.05f,
                        onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(albumCardSize = v) } },
                        onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                    )

                    CalibrationSlider(
                        label = "רמת טשטוש התמונה",
                        valueText = if (settings.albumCardBlur == 0) "חד (0)" else "${settings.albumCardBlur}",
                        value = settings.albumCardBlur.toFloat(),
                        range = 0f..32f,
                        onValueChange = { v ->
                            val r = v.roundToInt()
                            if (r != settings.albumCardBlur) {
                                app.settingsRepository.previewCalibration(settings) { copy(albumCardBlur = r) }
                            }
                        },
                        onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                    )

                    CalibrationSlider(
                        label = "פייד בקצוות התמונה",
                        valueText = if ((settings.albumCardEdgeFade * 100).roundToInt() == 0) "ללא (0%)" else "${(settings.albumCardEdgeFade * 100).roundToInt()}%",
                        value = settings.albumCardEdgeFade,
                        range = 0f..1f,
                        onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(albumCardEdgeFade = v) } },
                        onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                    )

                    CalibrationSlider(
                        label = "שקיפות התמונה",
                        valueText = "${(settings.albumCardOpacity * 100).roundToInt()}%",
                        value = settings.albumCardOpacity,
                        range = 0.05f..1.0f,
                        onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(albumCardOpacity = v) } },
                        onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                    )

                    CalibrationSlider(
                        label = "מיקום אופקי (שמאל ↔ ימין)",
                        valueText = "${(settings.albumCardPosX * 100).roundToInt()}%",
                        value = settings.albumCardPosX,
                        range = 0.15f..0.85f,
                        onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(albumCardPosX = v) } },
                        onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                    )

                    CalibrationSlider(
                        label = "מיקום אנכי (למעלה ↔ למטה)",
                        valueText = "${(settings.albumCardPosY * 100).roundToInt()}%",
                        value = settings.albumCardPosY,
                        range = 0.18f..0.75f,
                        onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(albumCardPosY = v) } },
                        onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                    )
                }

                HorizontalDivider(color = Color(0x1AFFFFFF), modifier = Modifier.padding(vertical = 6.dp))

                CalibrationSlider(
                    label = "כהות רקע (לקריאות מילים)",
                    valueText = "${(settings.ambientDimAlpha * 100).roundToInt()}%",
                    value = settings.ambientDimAlpha,
                    range = 0.15f..0.80f,
                    onValueChange = { v -> app.settingsRepository.previewCalibration(settings) { copy(ambientDimAlpha = v) } },
                    onValueChangeFinished = { app.settingsRepository.commitLiveCalibration() }
                )
            }

            // Demo Mode & Track Diagnostics
            GlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("מצב הדגמה (Open Arms - SZA)", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                        Text("שימושי לכיול בבית בלי שיר פעיל.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFA5B2AB))
                    }
                    Switch(
                        checked = settings.demoModeEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                if (enabled) app.resetDemoToMockupMoment()
                                app.settingsRepository.updateDemoMode(enabled)
                            }
                        },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = SpicyGreen)
                    )
                }
                HorizontalDivider(color = Color(0x1AFFFFFF), modifier = Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = SpicyGreen, modifier = Modifier.size(18.dp))
                    Text(
                        text = if (track.hasTrack) "${track.title} — ${track.artist} (${track.playerDisplayName})" else "אין שיר פעיל כרגע",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFD0DBD4)
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun CalibrationSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit = {}
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, color = Color(0xFFE6EEE9), fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(valueText, color = SpicyGreen, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = range,
            colors = SliderDefaults.colors(thumbColor = SpicyGreen, activeTrackColor = SpicyGreen)
        )
    }
}

@Composable
private fun SetupTab(
    app: SpicyLyricsApp,
    track: NowPlayingState,
    lyricsState: LyricsLoadState,
    hasNotifAccess: Boolean
) {
    val context = LocalContext.current
    var batteryUnrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    LaunchedEffect(Unit) {
        batteryUnrestricted = isIgnoringBatteryOptimizations(context)
        app.mediaTracker.checkNotificationPermission()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "הכנת Galaxy S24 ו-Android Auto",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )

        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(
                    imageVector = if (hasNotifAccess) Icons.Rounded.CheckCircle else Icons.Rounded.NotificationsActive,
                    contentDescription = null,
                    tint = if (hasNotifAccess) SpicyGreen else Color(0xFFFFB74D),
                    modifier = Modifier.size(28.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text("1. גישה להתראות (MediaSession)", fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        if (hasNotifAccess) "מאושר — האפליקציה קוראת שירים ושולטת בכל נגן."
                        else "חובה כדי לזהות את השיר הנוכחי ולשלוט ב-Play/Pause/Seek מבר ה-Liquid Glass.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFA8B5AE)
                    )
                }
            }
            if (!hasNotifAccess) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SpicyGreen)
                ) {
                    Text("פתח הגדרות גישה להתראות", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(
                    imageVector = if (batteryUnrestricted) Icons.Rounded.CheckCircle else Icons.Rounded.BatteryChargingFull,
                    contentDescription = null,
                    tint = if (batteryUnrestricted) SpicyGreen else Color(0xFFFFB74D),
                    modifier = Modifier.size(28.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text("2. סוללה ללא הגבלה ב-Galaxy S24 (One UI)", fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        if (batteryUnrestricted) "מוגדר ללא הגבלה — One UI לא ירדים את השירות בזמן נהיגה."
                        else "מומלץ מאוד ב-Samsung S24 כדי למנוע ניתוקים של המילים ברקע.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFA8B5AE)
                    )
                }
            }
            if (!batteryUnrestricted) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                        runCatching { context.startActivity(intent) }.onFailure {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                ) {
                    Text("בטל הגבלת סוללה")
                }
            }
        }

        GlassCard {
            Text("כיול חי ישירות ברכב", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(
                "בזמן שאתה חונה ומחובר ל-Android Auto, פשוט פתח את האפליקציה על ה-Galaxy S24 בלשונית \"תצוגה וכיול חי\" והזז את הסליידרים — מסך הרכב מתעדכן מיד ב-60fps בלי להתקין גרסה חדשה!",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFC0CDC6)
            )
        }

        GlassCard {
            val diag by app.lyricsDiagnostics.collectAsState()
            Text("סטטוס חי ולוג מקורות מילים", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(
                "שיר: ${if (track.hasTrack) "${track.title} (${track.artist})" else "אין"}\n" +
                    "מקור מנצח: ${
                        when (lyricsState) {
                            is LyricsLoadState.Ready -> {
                                val detail = lyricsState.lyrics.sourceDetail.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
                                "${lyricsState.lyrics.source.badgeLabel} (${lyricsState.lyrics.precision}$detail)"
                            }
                            is LyricsLoadState.Loading -> "טוען..."
                            is LyricsLoadState.NotFound -> "לא נמצא באף מקור"
                            LyricsLoadState.Idle -> "ממתין"
                        }
                    }",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFC0CDC6)
            )
            val currentDiag = diag
            if (currentDiag != null && currentDiag.attempts.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    color = Color(0xFF0A0F0C),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0x22FFFFFF))
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        val logText = buildString {
                            currentDiag.attempts.take(10).forEach { a ->
                                append("[${a.provider}] ${a.query}\n  => ${a.outcome} (${a.elapsedMs}ms)\n")
                            }
                        }.trimEnd()
                        Text(
                            text = logText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFFAAD9B8),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    app: SpicyLyricsApp,
    settings: AppSettings
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var apiKeyInput by remember(settings.spicyApiKey) { mutableStateOf(settings.spicyApiKey) }
    var baseUrlInput by remember(settings.spicyApiBaseUrl) { mutableStateOf(settings.spicyApiBaseUrl) }
    var revealKey by remember { mutableStateOf(false) }
    var testingApi by remember { mutableStateOf(false) }
    var apiTestMessage by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "הגדרות עיצוב ו-Spicy Lyrics API",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )

        // Official Spicy Lyrics Developer API Configuration
        GlassCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.Key, contentDescription = null, tint = SpicyGreen)
                    Text("Spicy Lyrics Developer API", fontWeight = FontWeight.Bold, color = Color.White)
                }
                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://developers.spicylyrics.org/")))
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("פורטל מפתחים", fontSize = 12.sp)
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(14.dp))
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                "הדבק מפתח מ-developers.spicylyrics.org לקבלת מילים מסונכרנות ברמת הברה ישירות מ-Spicy Lyrics. ללא מפתח, האפליקציה משתמשת אוטומטית ב-LyricsPlus + LRCLIB.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFA8B5AE)
            )

            Spacer(Modifier.height(10.dp))
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("Bearer API Key (sl_sk_...)") },
                    singleLine = true,
                    visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = { baseUrlInput = it },
                    label = { Text("API Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        scope.launch {
                            app.settingsRepository.updateSpicyApiKey(apiKeyInput)
                            app.settingsRepository.updateSpicyApiBaseUrl(baseUrlInput)
                            apiTestMessage = "נשמר בהצלחה!"
                            app.forceReloadLyrics()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SpicyGreen)
                ) {
                    Text("שמור", fontWeight = FontWeight.SemiBold)
                }

                OutlinedButton(
                    enabled = !testingApi && apiKeyInput.isNotBlank(),
                    onClick = {
                        scope.launch {
                            testingApi = true
                            apiTestMessage = null
                            val result = app.lyricsRepository.testSpicyApi(apiKeyInput, baseUrlInput)
                            apiTestMessage = result.fold(
                                onSuccess = { "✓ $it" },
                                onFailure = { "✗ ${it.message}" }
                            )
                            testingApi = false
                        }
                    }
                ) {
                    if (testingApi) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("בדוק חיבור")
                    }
                }

                OutlinedButton(onClick = { revealKey = !revealKey }) {
                    Text(if (revealKey) "הסתר" else "הצג")
                }
            }

            if (apiTestMessage != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = apiTestMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (apiTestMessage!!.startsWith("✓") || apiTestMessage!!.contains("נשמר")) SpicyGreen else Color(0xFFFF8A80)
                )
            }
        }

        // Accent Color Selection
        GlassCard {
            Text("צבע הדגשה בבר ה-Liquid Glass", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AccentMode.entries.forEach { mode ->
                    FilterChip(
                        selected = settings.accentMode == mode,
                        onClick = {
                            scope.launch { app.settingsRepository.updateAccentMode(mode) }
                        },
                        label = { Text(mode.labelHe) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = SpicyGreen.copy(alpha = 0.24f),
                            selectedLabelColor = Color.White
                        )
                    )
                }
            }
        }

        // Visual & Timing Settings
        GlassCard {
            Text("אפקטים ותזמון", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(8.dp))

            SettingToggleRow(
                title = "טשטוש עומק (Depth Blur) לשורות רחוקות",
                subtitle = "מדגיש את השורה הפעילה כמו Spicy Lyrics",
                checked = settings.enableDepthBlur,
                onCheckedChange = { v -> scope.launch { app.settingsRepository.updateEnableDepthBlur(v) } }
            )
            HorizontalDivider(color = Color(0x1AFFFFFF), modifier = Modifier.padding(vertical = 8.dp))

            SettingToggleRow(
                title = "הנפשת מילים חלקה גם ל-LRCLIB",
                subtitle = "מריץ מעבר מילה-מילה משוער כשקיים רק סנכרון שורה",
                checked = settings.simulateWordSweepForLineSync,
                onCheckedChange = { v -> scope.launch { app.settingsRepository.updateSimulateWordSweep(v) } }
            )
            HorizontalDivider(color = Color(0x1AFFFFFF), modifier = Modifier.padding(vertical = 8.dp))

            SettingToggleRow(
                title = "כפתורי שליטה גם ב-ActionStrip ברכב",
                subtitle = "שימושי למסכי רכב עם גלגלת/ללא מסך מגע",
                checked = settings.showCarActionStripControls,
                onCheckedChange = { v -> scope.launch { app.settingsRepository.updateShowCarActionStripControls(v) } }
            )

            Spacer(Modifier.height(14.dp))
            Text(
                "קיזוז תזמון מילים (Sync Offset): ${if (settings.syncOffsetMs >= 0) "+" else ""}${settings.syncOffsetMs}ms",
                fontWeight = FontWeight.Medium,
                color = Color.White
            )
            Slider(
                value = settings.syncOffsetMs.toFloat(),
                onValueChange = { v ->
                    val snapped = (v / 50f).roundToInt() * 50L
                    scope.launch { app.settingsRepository.updateSyncOffsetMs(snapped) }
                },
                valueRange = -1500f..1500f,
                colors = SliderDefaults.colors(thumbColor = SpicyGreen, activeTrackColor = SpicyGreen)
            )
        }

        // Providers & Cache
        GlassCard {
            Text("מקורות מילים ו-Cache", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(8.dp))
            SettingToggleRow(
                title = "Spicy Lyrics API + Community (עדיפות 1 כשיש מפתח)",
                subtitle = "סנכרון הברות רשמי ומילות קהילה",
                checked = settings.enableSpicyApi,
                onCheckedChange = { v ->
                    scope.launch {
                        app.settingsRepository.updateProviders(
                            v,
                            settings.enableLyricsPlus,
                            settings.enableBetterLyrics,
                            settings.enableLrclib
                        )
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
            SettingToggleRow(
                title = "LyricsPlus Word-Sync (עדיפות 2, חינמי)",
                subtitle = "סנכרון מילים/הברות ללא מפתח API",
                checked = settings.enableLyricsPlus,
                onCheckedChange = { v ->
                    scope.launch {
                        app.settingsRepository.updateProviders(
                            settings.enableSpicyApi,
                            v,
                            settings.enableBetterLyrics,
                            settings.enableLrclib
                        )
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
            SettingToggleRow(
                title = "Better Lyrics / Unison TTML (עדיפות 3, חינמי)",
                subtitle = "מקור TTML קהילתי ו-Apple Music ללא מפתח API",
                checked = settings.enableBetterLyrics,
                onCheckedChange = { v ->
                    scope.launch {
                        app.settingsRepository.updateProviders(
                            settings.enableSpicyApi,
                            settings.enableLyricsPlus,
                            v,
                            settings.enableLrclib
                        )
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
            SettingToggleRow(
                title = "LRCLIB (עדיפות 4, חינמי)",
                subtitle = "גיבוי אמין במיוחד לשירים בעברית ואינדי",
                checked = settings.enableLrclib,
                onCheckedChange = { v ->
                    scope.launch {
                        app.settingsRepository.updateProviders(
                            settings.enableSpicyApi,
                            settings.enableLyricsPlus,
                            settings.enableBetterLyrics,
                            v
                        )
                    }
                }
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    app.lyricsRepository.clearCache()
                    app.forceReloadLyrics()
                },
                border = BorderStroke(1.dp, GlassBorder)
            ) {
                Text("נקה Cache מילים וטען מחדש")
            }
        }
    }
}

@Composable
private fun GlassCard(
    borderColor: Color = GlassBorder,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = GlassCardBg),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            content()
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, color = Color.White, fontSize = 14.sp)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9EACA4))
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = SpicyGreen)
        )
    }
}

@Composable
private fun SourceBadge(state: LyricsLoadState) {
    val (label, dotColor) = when (state) {
        is LyricsLoadState.Ready -> state.lyrics.source.badgeLabel to SpicyGreen
        is LyricsLoadState.Loading -> "טוען מילים..." to Color(0xFFFFD54F)
        is LyricsLoadState.NotFound -> "ללא מילים" to Color(0xFFFF8A80)
        LyricsLoadState.Idle -> "ממתין" to Color(0xFF8E9A94)
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0x22FFFFFF),
        border = BorderStroke(1.dp, GlassBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(label, fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Medium)
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}
