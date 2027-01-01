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

# Keep androidx.security:security-crypto (Tink AEAD/DAEAD/Keystore + shaded protobuf-lite) under R8 full mode
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.KeyTemplates { *; }
-keep class com.google.crypto.tink.aead.** { *; }
-keep class com.google.crypto.tink.daead.** { *; }
-keep class com.google.crypto.tink.integration.android.** { *; }
-keep class com.google.crypto.tink.proto.** { *; }
-keep class com.google.crypto.tink.subtle.** { *; }
-keep class com.google.crypto.tink.shaded.protobuf.** { *; }
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}

# Suppress optional compile-only / non-Android Tink references (e.g. KeysDownloader)
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn com.google.api.client.**
-dontwarn org.joda.time.**
