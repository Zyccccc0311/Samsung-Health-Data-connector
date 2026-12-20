# Tree-shake unused library classes (Guava/Compose) only; keep readable stacktraces & no bytecode optimization
-dontobfuscate
-dontoptimize

# Keep all app, Samsung Health Data SDK, Gson, and Health Connect classes intact
-keep class com.shbridge.app.** { *; }
-keep class com.samsung.android.sdk.health.data.** { *; }
-dontwarn com.samsung.android.sdk.health.data.**
-dontwarn androidx.databinding.**

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable
-keep class com.google.gson.** { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keep class androidx.health.connect.** { *; }
-keep class androidx.health.platform.** { *; }
