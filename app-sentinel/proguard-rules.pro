# ProGuard rules for OmniSentinel
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.omnimonitor.sentinel.SentinelDatabase { *; }
# PrivilegedRunner finds Shizuku.newProcess by name.
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
# Line numbers for crash reports. The mapping file of each release turns them back into names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
