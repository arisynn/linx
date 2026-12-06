# Keep Linx JNI bridge classes & kotlinx.serialization models
-keep class dev.linx.app.nativebridge.** { *; }
-keep class rikka.shizuku.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.linx.app.**$$serializer { *; }
-keepclassmembers class dev.linx.app.** {
    *** Companion;
}
-keepclasseswithmembers class dev.linx.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}
