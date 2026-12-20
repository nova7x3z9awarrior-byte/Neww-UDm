# UDM Release R8 / ProGuard Rules

# Preserve stack trace line numbers while hiding local source file names
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# WebView JavaScript bridge methods (critical for media sniffing, URL tracking & adblock)
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.example.ui.browser.** {
    @android.webkit.JavascriptInterface <methods>;
}

# Preserve Kotlin enum constants & valueOf()/values() used by Room TypeConverter & Settings JSON
-keepclassmembers enum com.example.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
    <fields>;
}

# Room entities & DAOs
-keep class * extends androidx.room.RoomDatabase
-keep class com.example.data.local.** { *; }
-dontwarn androidx.room.paging.**

# OkHttp optional platform warnings (no Conscrypt/BouncyCastle/OpenJSSE bundled)
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# Keep DataStore protobuf internals if referenced reflectively
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}

# FFmpegKit (maintained fork keeps com.arthenica.ffmpegkit package API)
-keep class com.arthenica.ffmpegkit.** { *; }
-dontwarn com.arthenica.ffmpegkit.**

# Strip verbose debug/verbose logs in release builds while preserving warnings and errors
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
