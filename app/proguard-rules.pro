# Keep kotlinx.serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keep,includedescriptorclasses class com.adaptivemacro.model.**$$serializer { *; }
-keepclassmembers class com.adaptivemacro.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.adaptivemacro.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep OpenCV, LiteRT & optional sideload Shizuku JNI / Binder classes
-keep class org.opencv.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
