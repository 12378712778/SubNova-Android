-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.subnova.app.ai.NativeLlamaTranslator { *; }
-keep class com.subnova.app.ai.NativeLlamaTranslator$** { *; }
-keepclassmembers class com.subnova.app.ai.NativeLlamaTranslator$TokenCallback {
    public boolean onToken(java.lang.String);
}
