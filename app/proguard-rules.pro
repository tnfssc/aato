-keep class page.sharath.aato.AatoApp { *; }
-keep class page.sharath.aato.service.** { *; }
-keep class page.sharath.aato.ui.** { *; }
-keep class page.sharath.aato.data.** { *; }
-keepclassmembers enum page.sharath.aato.core.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum page.sharath.aato.data.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn org.json.**
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn okhttp3.**
-dontwarn okio.**
