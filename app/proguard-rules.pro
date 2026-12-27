# Xposed / libxposed Entry Point (compileOnly API, keep only actual entry class)
-dontwarn io.github.libxposed.**
-keep class io.github.yilink1.heyboxai.hook.HeyboxHookModule { *; }

# Gson Serialization Models (all @SerializedName DTOs & nested models)
-keepattributes RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class io.github.yilink1.heyboxai.config.AiConfigStore$** { *; }
-keep class io.github.yilink1.heyboxai.ui.FileHistoryStore$** { *; }
-keep enum io.github.yilink1.heyboxai.hook.SummaryScope { *; }
-dontwarn com.google.gson.**

# OkHttp & SSE
-dontwarn okhttp3.**
-dontwarn okio.**

# Markwon Rich Text
-dontwarn io.noties.markwon.**

# Kotlin Coroutines
-dontwarn kotlinx.coroutines.**
