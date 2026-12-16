# GEANZ Assistant ProGuard / R8 Keep Rules
-keepattributes SourceFile,LineNumberTable
-keepclassmembers class id.geanz.assistant.MainActivity$GeanzBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class id.geanz.assistant.core.NativeBridge { *; }
-keepclasseswithmembernames class id.geanz.assistant.core.NativeBridge {
    native <methods>;
}
-keep class id.geanz.assistant.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn okio.**
-dontwarn javax.annotation.**
