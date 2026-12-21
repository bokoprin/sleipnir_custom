-keep class com.shinsuke.sleipnir.RustBridge { *; }
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
