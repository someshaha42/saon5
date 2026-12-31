-keepattributes *Annotation*
-dontwarn kotlinx.serialization.**
-keep class com.example.features.caption.WhisperNativeBridge { *; }
-keep interface com.example.features.caption.WhisperProgressListener { *; }
-keepclassmembers class * implements com.example.features.caption.WhisperProgressListener {
    public void onProgress(int, java.lang.String);
}
