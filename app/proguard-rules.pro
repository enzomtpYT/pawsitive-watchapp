# Add project specific ProGuard rules here.
-keepattributes *Annotation*
-dontwarn okhttp3.**
-dontwarn okio.**

# Protobuf Lite reflects on GeneratedMessageLite field names (e.g., name_, timeType_)
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }

# Android Health Services client IPC & proto models
-keep class androidx.health.services.client.proto.** { *; }
-keep class androidx.health.services.client.impl.** { *; }
-keep class androidx.health.services.client.data.** { *; }
