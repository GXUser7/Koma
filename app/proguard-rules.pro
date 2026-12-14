# Koma Release R8 / ProGuard Rules

# Preserve readable stack traces & metadata needed by serialization / reflection
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# ---- Native JNI (bridge.cpp / libkoma_llama.so) ----
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class app.koma.reader.ml.LlamaNative { *; }

# bridge.cpp calls GetMethodID(GetObjectClass(progress_cb), "onProgress", "(II)V")
# Keep both the functional interface and every SAM lambda implementation's onProgress method.
-keep interface app.koma.reader.ml.LlamaProgressCallback { *; }
-keep class * implements app.koma.reader.ml.LlamaProgressCallback {
    public void onProgress(int, int);
}

# ---- LiteRT-LM (litertlm-android:0.20.1 ships no consumer ProGuard rules!) ----
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-keep class com.google.gson.** { *; }

# ---- ONNX Runtime (onnxruntime-android:1.22.0 ships no consumer ProGuard rules!) ----
-keep class ai.onnxruntime.** { *; }

# ---- Google ML Kit (OCR + Translation) ----
-keep class com.google.mlkit.** { *; }
-keep @com.google.android.gms.common.annotation.KeepName class * { *; }

# ---- Kotatsu Parsers + HTTP / HTML stack ----
-keep class org.koitharu.kotatsu.parsers.** { *; }
-keep class org.jsoup.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# ---- kotlinx.serialization (models, backup, preferences, translation cache, batch JSON) ----
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.koma.reader.**$$serializer { *; }
-keepclassmembers class app.koma.reader.** {
    *** Companion;
}
-keepclasseswithmembers class app.koma.reader.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class app.koma.reader.** { *; }
-keep class app.koma.reader.core.** { *; }

# ---- Room Database & Storage ----
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class app.koma.reader.storage.** { *; }

# ---- WorkManager Workers instantiated via reflection ----
-keep public class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# ---- Safe missing-class suppressions for JVM-only optional dependencies ----
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.slf4j.**
-dontwarn java.lang.invoke.StringConcatFactory
