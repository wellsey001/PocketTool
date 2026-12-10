# Keep the methods the PocketTool page calls through window.PocketAndroid.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
