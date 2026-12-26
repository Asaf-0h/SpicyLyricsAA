# ==============================================================================
# Spicy Lyrics AA — Targeted R8 / ProGuard Rules
# Keeps ONLY reflection, serialization, IPC, and Android component entry points
# so R8 can fully optimize, inline, and shrink the rest of the application.
# ==============================================================================

-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

# --- 1. kotlinx.serialization (@Serializable models & disk cache JSON) ---
-dontnote kotlinx.serialization.AnnotationsKt

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

-if @kotlinx.serialization.Serializable class **
-keepclasseswithmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}

-if @kotlinx.serialization.Serializable class **
-keep class <1>$$serializer { *; }

-keepclassmembers enum com.spicylyrics.aa.lyrics.SyncPrecision { *; }
-keepclassmembers enum com.spicylyrics.aa.lyrics.LyricsSource { *; }

# --- 2. AndroidX Car App Library (Android Auto IPC / Templates / Surface) ---
-keep class com.spicylyrics.aa.car.SpicyCarAppService {
    public <init>();
    public androidx.car.app.validation.HostValidator createHostValidator();
    public androidx.car.app.Session onCreateSession();
}

-keep class com.spicylyrics.aa.car.SpicyCarSession {
    public androidx.car.app.Screen onCreateScreen(android.content.Intent);
}

-keep class com.spicylyrics.aa.car.SpicyLyricsCarScreen {
    public androidx.car.app.model.Template onGetTemplate();
}

-keep @androidx.car.app.annotations.CarProtocol class * {
    <fields>;
}

-keepclassmembers class * {
    @androidx.car.app.annotations.KeepFields *;
}

# --- 3. MediaSession & NotificationListenerService ---
-keep class com.spicylyrics.aa.media.SpicyNotificationListenerService {
    public <init>();
    public void onListenerConnected();
    public void onListenerDisconnected();
    public void onNotificationPosted(android.service.notification.StatusBarNotification);
}

# --- 4. OkHttp / Okio optional JVM-only SSL/filesystem providers ---
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn okhttp3.internal.platform.**
-dontwarn okio.**
