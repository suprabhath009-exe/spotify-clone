# Keep NewPipeExtractor & WebView JS bridge
-keep class org.schabi.newpipe.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
