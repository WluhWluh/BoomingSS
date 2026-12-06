# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in /Users/hemanths/Library/Android/sdk/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Add any project specific keep options here:

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Preserve the line number information for
# debugging stack traces.
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-dontwarn java.lang.invoke.*
-dontwarn **$$Lambda$*
-dontwarn javax.annotation.**
-dontwarn org.commonmark.ext.gfm.strikethrough.**

# With R8 full mode generic signatures are stripped for classes that are not
# kept. Suspend functions are wrapped in continuations where the type argument
# is used.
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

-keep class * extends coil3.util.DecoderServiceLoaderTarget { *; }
-keep class * extends coil3.util.FetcherServiceLoaderTarget { *; }

# Ktor / OkHttp optional platform engines
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.impl.StaticLoggerBinder

# Jaudiotagger / bundled JCodec: keep only reflective constructors on live read-path boxes and chunks.
-dontwarn org.jaudiotagger.**
-dontwarn org.jcodec.**
-keepclassmembers class * extends org.jcodec.containers.mp4.boxes.Box {
    <init>(org.jcodec.containers.mp4.boxes.Header);
}
-keepclassmembers class * implements org.jaudiotagger.audio.asf.io.ChunkReader {
    <init>();
}

# ViewExt.kt animates BottomSheetBehavior.peekHeight via ObjectAnimator.
-keepclassmembers class com.google.android.material.bottomsheet.BottomSheetBehavior {
    public int getPeekHeight();
    public void setPeekHeight(int);
}

-keepnames class androidx.navigation.fragment.NavHostFragment
-keepnames class * extends android.os.Parcelable
-keepnames class * extends java.io.Serializable

# Hide an annoying compilation warning
# http://stackoverflow.com/questions/3308010/what-is-the-ignoring-innerclasses-attribute-warning-output-during-compilation
-keepattributes EnclosingMethod

# Prevent R8 from merging widget classes and mixing their IDs.
-keepnames class com.mardous.booming.core.appwidgets.widget.**

# Keep JNI bridge class and native entry points matching libbs_tfc_tdf_cpu.so exports.
-keep class com.mardous.booming.playback.separation.BsTfcTdfNativeSessionJni {
    native <methods>;
}