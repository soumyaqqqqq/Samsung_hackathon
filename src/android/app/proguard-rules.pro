# Preserve source filenames and line numbers in release stack traces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# OkHttp / Health Connect / Kotlin coroutines
-dontwarn okhttp3.**
-dontwarn okio.**
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# ONNX Runtime native JNI bindings
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
