# Keep JavascriptInterface bridge methods intact under R8
-keepclassmembers class com.duplicatefinder.bridge.AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keepattributes *Annotation*
