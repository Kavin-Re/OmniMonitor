# ProGuard rules for OmniMonitor
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.omnimonitor.app.core.database.** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
