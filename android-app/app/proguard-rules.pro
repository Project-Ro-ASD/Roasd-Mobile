# Keep Kotlinx Serialization models for wire protocol compatibility
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.roasd.mobile.core.**$$serializer { *; }
-keepclassmembers class com.roasd.mobile.core.** {
    *** Companion;
}
-keepclasseswithmembers class com.roasd.mobile.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
