# Preserve annotations, generic signatures, inner/enclosing class metadata, and readable stack traces
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep WebView @JavascriptInterface bridge class & annotated methods
-keep class com.vltd.automation.MainActivity$AndroidJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
