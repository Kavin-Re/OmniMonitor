# ProGuard rules for OmniGuard
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.omnimonitor.app.core.database.** { *; }
# PrivilegedRunner finds Shizuku.newProcess by name.
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
