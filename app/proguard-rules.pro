# Add project specific ProGuard rules here.
-keepattributes *Annotation*
-dontwarn okhttp3.**
-dontwarn okio.**

# Narrow Protobuf Lite rule: keep fields reflected by GeneratedMessageLite without retaining unused methods
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}

# Keep Health Services AIDL stubs & Parcelable creators used at runtime
-keep class androidx.health.services.client.impl.ipc.** { *; }
-keepclassmembers class androidx.health.services.client.data.** {
    public static final android.os.Parcelable$Creator CREATOR;
}
