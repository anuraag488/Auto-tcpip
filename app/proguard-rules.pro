# Preserve readable file names and line numbers for AdbLogStore crash logs
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepnames class anu.autotcpip.**

# WorkManager workers (extra insurance alongside WorkManager consumer rules)
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Conscrypt (native libconscrypt_jni.so callbacks + reflective OpenSSLProvider loading)
-keep class org.conscrypt.** { *; }
-dontnote libcore.io.Libcore
-dontnote org.apache.harmony.xnet.provider.jsse.OpenSSLRSAPrivateKey
-dontnote org.apache.harmony.security.utils.AlgNameMapper
-dontnote sun.security.x509.AlgorithmId
-dontwarn android.util.StatsEvent
-dontwarn dalvik.system.BlockGuard
-dontwarn dalvik.system.BlockGuard$Policy
-dontwarn dalvik.system.CloseGuard
-dontwarn com.android.org.conscrypt.**
-dontwarn org.apache.harmony.xnet.provider.jsse.**
-dontwarn org.apache.harmony.security.**
-dontwarn libcore.**
-dontwarn sun.security.**
-dontwarn org.conscrypt.**

# libadb-android & spake2-android (native libspake2.so JNI + TLS/pairing reflection)
-keep class io.github.muntashirakon.crypto.spake2.** { *; }
-keep class io.github.muntashirakon.adb.** { *; }
-dontwarn io.github.muntashirakon.adb.**
-dontwarn org.lsposed.hiddenapibypass.**

# Allow R8 to aggressively shrink transitive Bouncy Castle classes from libadb-android
# while suppressing warnings on optional JavaSE/JNDI references
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
