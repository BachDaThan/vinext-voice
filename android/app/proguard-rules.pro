# ProGuard / R8 rules for ViNext Voice release APK.

# Keep ONNX Runtime JNI classes and native callback methods.
-keep class ai.onnxruntime.** { *; }
-keepclassmembers class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep System TTS service and Activities referenced from AndroidManifest.xml and tts_engine.xml.
-keep class com.vinext.voice.VinextVoiceService { *; }
-keep class com.vinext.voice.MainActivity { *; }
-keep class com.vinext.voice.CheckVoiceDataActivity { *; }

# Preserve readable line numbers in crash stack traces.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# JNI bridge names must survive R8 (symbols are looked up by class+method).
-keep class com.vinext.voice.NativeVoiceCore { *; }
-keep class com.vinext.voice.NativeVoiceCore$NativeFxSession { *; }
-keep class com.vinext.voice.NativeVoiceCore$NativeGovernor { *; }
# espeak-ng JNI (espeak flavor only; harmless in plain).
-keep class com.vinext.voice.g2p.EspeakNgG2p { *; }
