# Keep app-specific release shrinker rules here.

# Flutter and generated plugin entrypoints are loaded reflectively by the engine.
-keep class io.flutter.** { *; }
-keep class io.flutter.plugins.** { *; }
-keep class com.example.flutter_application_1.** { *; }

# Audio playback/effects use services, receivers, reflection, and method channels.
-keep class com.ryanheise.audioservice.** { *; }
-keep class com.ryanheise.just_audio.** { *; }
-keep class androidx.media3.** { *; }

# SharedPreferences, path_provider, and sqflite are plugin-registered at startup.
-keep class io.flutter.plugins.sharedpreferences.** { *; }
-keep class io.flutter.plugins.pathprovider.** { *; }
-keep class com.tekartik.sqflite.** { *; }

-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature

# FFmpegKit relies on JNI reflection for configuration, logging, and callbacks.
-keep class com.antonkarpenko.ffmpegkit.** { *; }
-dontwarn com.antonkarpenko.ffmpegkit.**

-dontwarn com.google.android.play.core.**