package com.example.autotcpip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

data class PostPairingResult(
    val connected: Boolean,
    val writeSecureGranted: Boolean,
    val timeoutDisabled: Boolean,
    val detail: String
)

class AdbConnectionManager private constructor(context: Context) : AbsAdbConnectionManager() {

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)

        val keyFile = File(context.filesDir, KEY_FILE_NAME)
        val certFile = File(context.filesDir, CERT_FILE_NAME)

        if (keyFile.exists() && certFile.exists()) {
            val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
            privateKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
            certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(certFile.inputStream())
        } else {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048, SecureRandom())
            }.generateKeyPair()

            privateKey = keyPair.private
            certificate = generateSelfSignedCert(keyPair.public, keyPair.private)

            keyFile.writeBytes(privateKey.encoded)
            certFile.writeBytes(certificate.encoded)
        }
    }

    private fun generateSelfSignedCert(publicKey: PublicKey, privateKey: PrivateKey): Certificate {
        val now = System.currentTimeMillis()
        val tenYearsMs = 10L * 365 * 24 * 60 * 60 * 1000
        val subject = X500Name("CN=AutoTcpipApp")
        val serial = BigInteger(64, SecureRandom())

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            Date(now),
            Date(now + tenYearsMs),
            subject,
            publicKey
        )

        val signer = JcaContentSignerBuilder("SHA512withRSA").build(privateKey)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "AutoTcpipApp"

    companion object {
        private const val TAG = "AdbConnectionManager"
        private const val PREFS_NAME = "adb_prefs"
        private const val KEY_IS_PAIRED = "is_paired"
        const val KEY_FILE_NAME = "adb_private.key"
        const val CERT_FILE_NAME = "adb_cert.der"
        const val DEFAULT_TCPIP_PORT = 5555

        @Volatile
        private var instance: AbsAdbConnectionManager? = null

        fun getInstance(context: Context): AbsAdbConnectionManager {
            return instance ?: synchronized(this) {
                instance ?: AdbConnectionManager(context.applicationContext).also { instance = it }
            }
        }

        fun hasSavedKeys(context: Context): Boolean {
            return File(context.filesDir, KEY_FILE_NAME).exists() &&
                File(context.filesDir, CERT_FILE_NAME).exists()
        }

        fun isPaired(context: Context): Boolean {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_IS_PAIRED, false)) {
                return true
            }
            return hasSavedKeys(context) && hasWriteSecureSettings(context)
        }

        fun setPaired(context: Context, paired: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IS_PAIRED, paired)
                .apply()
        }

        suspend fun isTcpipPortOpen(
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Int = 300
        ): Boolean = withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
        }

        fun applySelfPermissionsOverConnectedAdb(
            context: Context,
            manager: AbsAdbConnectionManager
        ) {
            val appContext = context.applicationContext
            val commands = buildList {
                add("pm grant ${appContext.packageName} android.permission.WRITE_SECURE_SETTINGS")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add("pm grant ${appContext.packageName} android.permission.POST_NOTIFICATIONS")
                }
                add("settings put global adb_allowed_connection_time 0")
            }

            for (cmd in commands) {
                runCatching {
                    manager.openStream("shell:$cmd").use { stream ->
                        val output = stream.openInputStream().bufferedReader().readText().trim()
                        if (output.isNotEmpty()) {
                            Log.d(TAG, "Command [$cmd] output: $output")
                        }
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Command [$cmd] failed: ${err.message}")
                }
            }

            if (hasWriteSecureSettings(appContext)) {
                runCatching {
                    Settings.Global.putLong(
                        appContext.contentResolver,
                        "adb_allowed_connection_time",
                        0L
                    )
                }
            }
        }

        suspend fun applyPostPairingSetup(context: Context): PostPairingResult {
            val appContext = context.applicationContext
            val manager = getInstance(appContext)
            var connected = false

            // Give adbd a short moment after pairing to accept TLS connections
            for (attempt in 1..3) {
                delay(if (attempt == 1) 800L else 1_500L)
                runCatching { manager.disconnect() }
                connected = runCatching { manager.autoConnect(appContext, 10_000L) }.getOrDefault(false)
                if (connected) break
            }

            if (!connected) {
                return PostPairingResult(
                    connected = false,
                    writeSecureGranted = hasWriteSecureSettings(appContext),
                    timeoutDisabled = isAdbTimeoutDisabled(appContext),
                    detail = "Paired, but auto-connect failed. Keep Wireless Debugging ON and tap Test tcpip 5555."
                )
            }

            return try {
                applySelfPermissionsOverConnectedAdb(appContext, manager)

                val granted = hasWriteSecureSettings(appContext)
                val timeoutDisabled = isAdbTimeoutDisabled(appContext)

                val detail = buildString {
                    append("Paired.")
                    append(if (granted) " Self permissions granted." else " WRITE_SECURE_SETTINGS pending.")
                    append(if (timeoutDisabled) " adb_allowed_connection_time=0." else " Timeout setting pending.")
                }

                PostPairingResult(
                    connected = true,
                    writeSecureGranted = granted,
                    timeoutDisabled = timeoutDisabled,
                    detail = detail
                )
            } finally {
                runCatching { manager.disconnect() }
            }
        }

        fun hasWriteSecureSettings(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun isAdbTimeoutDisabled(context: Context): Boolean {
            return runCatching {
                Settings.Global.getLong(context.contentResolver, "adb_allowed_connection_time", -1L) == 0L
            }.getOrDefault(false)
        }
    }
}
