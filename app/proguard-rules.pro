# Keep kotlinx.serialization & AndroidX Car App Service classes
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.spicylyrics.aa.car.** { *; }
-keep class com.spicylyrics.aa.media.** { *; }
