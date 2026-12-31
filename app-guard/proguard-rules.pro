# ProGuard rules for OmniGuard
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.omnimonitor.app.core.database.** { *; }
# PrivilegedRunner finds Shizuku.newProcess by name.
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
# Line numbers for crash reports. The mapping file of each release turns them back into names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
