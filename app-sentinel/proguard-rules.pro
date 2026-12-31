# ProGuard rules for OmniSentinel
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.omnimonitor.sentinel.SentinelDatabase { *; }
# PrivilegedRunner finds Shizuku.newProcess by name.
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
