# Preserve line numbers and generic signatures for diagnostics and crash logs
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod

# libadb-android reflection / protocol internals
-keep class io.github.muntashirakon.adb.** { *; }
-dontwarn io.github.muntashirakon.adb.**

# Conscrypt JNI / TLS provider classes
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-dontwarn javax.naming.**
-dontwarn java.lang.invoke.**

# WorkManager workers instantiated by reflection
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# AndroidViewModel subclasses instantiated via ViewModelProvider reflection
-keep class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}

# Keep app entry points and custom Application/Worker/Service classes intact
-keep class anu.autotcpip.AutoTcpipApp { *; }
-keep class anu.autotcpip.EnableTcpipWorker { *; }
-keep class anu.autotcpip.SilentInstallBridgeService { *; }
