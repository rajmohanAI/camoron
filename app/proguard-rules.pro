# Navigation routes are @Serializable objects; keep their generated serializers.
-keepclassmembers class com.camoron.app.navigation.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}

# MediaPipe and LiteRT call back into their Java classes from native code (JNI), which R8 can't see.
# Renaming or removing those classes only fails at run time on the phone, so keep them whole.
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**
-dontwarn org.tensorflow.lite.**
-dontwarn com.google.ai.edge.litert.**
-dontwarn javax.annotation.**
-dontwarn com.google.auto.value.**

# Crash reports from the Play Console stay readable with the mapping file the release workflow saves.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
