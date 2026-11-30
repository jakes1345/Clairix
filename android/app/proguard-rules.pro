# Release builds are minified and shrunk; debug builds are not.

# Strip every android.util.Log call from release: entries name contacts, calls,
# relay URLs and SOS events, and logcat is in every bug report.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
}

# UniFFI binding to the comms-crypto crate: loaded by name through JNA, so the
# generated Kotlin and JNA itself must keep their names and members.
-keep class uniffi.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# MapLibre (the maps) brings its own rules in its library (classes its native
# renderer calls back, and the GeoJSON classes it reads by reflection).

# SQLCipher: JNI callbacks into these classes.
-keep class net.zetetic.** { *; }
-dontwarn net.zetetic.**

# WebRTC native bridge.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Keep source file and line numbers so release stack traces stay readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
