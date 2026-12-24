# --- R8 rules for release build (keeps APK small while avoiding runtime crashes) ---

# Jsoup uses reflection-free parsing but keep its public API to be safe
-dontwarn org.jsoup.**
-keep class org.jsoup.** { *; }

# OkHttp / Okio (reflection in platform detection + connection pooling)
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# Data models (parsed on background threads, read on main — never strip)
-keep class com.mlbd.tv.data.** { *; }

# Media3 reflection (track selection, renderers)
-keep class androidx.media3.** { *; }
-keep interface androidx.media3.** { *; }

# Gson (safe if the dependency is ever added; ignored when absent)
-dontwarn com.google.gson.**
-keep class com.google.gson.** { *; }

# LibVLC (safe if the dependency is ever added; ignored when absent)
-dontwarn org.videolan.libvlc.**
-keep class org.videolan.libvlc.** { *; }

# Coil
-dontwarn coil.**
-keep class coil.** { *; }

# Kotlin coroutines
-dontwarn kotlinx.coroutines.**

# Keep crash-report useful stack traces
-keepattributes SourceFile,LineNumberTable

# org.json is android built-in; nothing to keep.
