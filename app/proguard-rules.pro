# LiteRT / TensorFlow Lite use JNI and reflection for delegates.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.litert.**
# Native methods must keep their names for JNI lookups.
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn com.google.auto.value.**
