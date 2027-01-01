package anu.autotcpip

import android.content.Context
import android.os.Build
import anu.autotcpip.adb.AdbKeyStore
import anu.autotcpip.adb.AdbSystemSettingsHelper
import anu.autotcpip.adb.AdbTransportCoordinator
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import java.security.PrivateKey
import java.security.cert.Certificate

data class PostPairingResult(
    val connected: Boolean,
    val writeSecureGranted: Boolean,
    val timeoutDisabled: Boolean,
    val detail: String
)

sealed class LocalAdbEndpoint {
    data class Tcp(val host: String, val port: Int) : LocalAdbEndpoint()
    data object AutoMdns : LocalAdbEndpoint()

    fun describe(): String = when (this) {
        is Tcp -> "$host:$port"
        AutoMdns -> "Wireless ADB (mDNS)"
    }
}

class AdbConnectionManager private constructor(context: Context) : AbsAdbConnectionManager() {

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val keyMaterial = AdbKeyStore.loadOrCreate(context)
        privateKey = keyMaterial.privateKey
        certificate = keyMaterial.certificate
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = AdbKeyStore.DEVICE_NAME

    companion object {
        const val API_ANDROID_17 = AdbSystemSettingsHelper.API_ANDROID_17
        const val PERMISSION_ACCESS_LOCAL_NETWORK = AdbSystemSettingsHelper.PERMISSION_ACCESS_LOCAL_NETWORK

        const val KEY_FILE_NAME = AdbKeyStore.KEY_FILE_NAME
        const val CERT_FILE_NAME = AdbKeyStore.CERT_FILE_NAME
        const val DEFAULT_TCPIP_PORT = 5555

        internal val accessibilitySettingsLock: Any
            get() = AdbSystemSettingsHelper.accessibilitySettingsLock

        @Volatile
        private var instance: AbsAdbConnectionManager? = null

        fun getInstance(context: Context): AbsAdbConnectionManager {
            return instance ?: synchronized(this) {
                instance ?: AdbConnectionManager(context.applicationContext).also { instance = it }
            }
        }

        fun hasSavedKeys(context: Context): Boolean = AdbKeyStore.hasSavedKeys(context)

        fun readStreamText(stream: AdbStream, maxBytes: Int = 256 * 1024): String =
            AdbTransportCoordinator.readStreamText(stream, maxBytes)

        fun hasLocalNetworkPermission(context: Context): Boolean =
            AdbSystemSettingsHelper.hasLocalNetworkPermission(context)

        fun hasNotificationPermission(context: Context): Boolean =
            AdbSystemSettingsHelper.hasNotificationPermission(context)

        fun hasWriteSecureSettings(context: Context): Boolean =
            AdbSystemSettingsHelper.hasWriteSecureSettings(context)

        fun isAdbTimeoutDisabled(context: Context): Boolean =
            AdbSystemSettingsHelper.isAdbTimeoutDisabled(context)

        fun isAdbEnabled(context: Context): Boolean =
            AdbSystemSettingsHelper.isAdbEnabled(context)

        fun isAccessibilityServiceEnabled(context: Context): Boolean =
            AdbSystemSettingsHelper.isAccessibilityServiceEnabled(context)

        fun setAccessibilityServiceEnabledViaSecureSettings(
            context: Context,
            enable: Boolean
        ): Boolean = AdbSystemSettingsHelper.setAccessibilityServiceEnabledViaSecureSettings(context, enable)

        suspend fun setAccessibilityServiceEnabledWithBounce(
            context: Context,
            enable: Boolean,
            bounceIfAlreadyListed: Boolean = false
        ): Boolean = AdbSystemSettingsHelper.setAccessibilityServiceEnabledWithBounce(
            context,
            enable,
            bounceIfAlreadyListed
        )

        internal suspend fun execOverConnectedManagerWithTimeout(
            manager: AbsAdbConnectionManager,
            command: String,
            timeoutMs: Long = 3_500L
        ): String? = AdbTransportCoordinator.execOverConnectedManagerWithTimeout(manager, command, timeoutMs)

        suspend fun ensureAdbEnabled(
            context: Context,
            connectedManager: AbsAdbConnectionManager? = null,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = AdbSystemSettingsHelper.ensureAdbEnabled(
            context,
            connectedManager,
            notifyGuardExternalReenable
        )

        suspend fun tryReopenTcpipViaUsbDebugging(
            context: Context,
            port: Int = DEFAULT_TCPIP_PORT,
            waitTimeoutMs: Long = 3_500L,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = AdbSystemSettingsHelper.tryReopenTcpipViaUsbDebugging(
            context,
            port,
            waitTimeoutMs,
            notifyGuardExternalReenable
        )

        fun restoreUsbDebuggingOffAfterTemporaryEnable(context: Context): Boolean =
            AdbSystemSettingsHelper.restoreUsbDebuggingOffAfterTemporaryEnable(context)

        suspend fun disableWirelessDebuggingAfterTcpipIfEnabled(
            context: Context,
            connectedManager: AbsAdbConnectionManager? = null
        ): Boolean = AdbSystemSettingsHelper.disableWirelessDebuggingAfterTcpipIfEnabled(
            context,
            connectedManager
        )

        suspend fun sendTcpipSafely(
            context: Context,
            manager: AbsAdbConnectionManager,
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Long = 3_500L
        ): String = AdbTransportCoordinator.sendTcpipSafely(context, manager, port, timeoutMs)

        suspend fun pairWithTimeout(
            context: Context,
            host: String,
            port: Int,
            code: String,
            timeoutMs: Long = 15_000L
        ): Boolean = AdbTransportCoordinator.pairWithTimeout(context, host, port, code, timeoutMs)

        suspend fun connectToEndpoint(
            context: Context,
            manager: AbsAdbConnectionManager,
            endpoint: LocalAdbEndpoint,
            connectTimeoutMs: Long = 10_000L,
            mdnsDiscoveryTimeoutMs: Long = 9_000L
        ): Boolean = AdbTransportCoordinator.connectToEndpoint(
            context,
            manager,
            endpoint,
            connectTimeoutMs,
            mdnsDiscoveryTimeoutMs
        )

        suspend fun openStreamWithTimeout(
            manager: AbsAdbConnectionManager,
            service: String,
            timeoutMs: Long
        ): AdbStream? = AdbTransportCoordinator.openStreamWithTimeout(manager, service, timeoutMs)

        suspend fun connectLocalAdb(
            context: Context,
            manager: AbsAdbConnectionManager,
            connectTimeoutMs: Long = 10_000L,
            mdnsTimeoutMs: Long = 9_000L,
            wifiEnableDelayMs: Long = 800L,
            tcpipWaitTimeoutMs: Long = 6_000L,
            notifyGuardExternalReenable: Boolean = true,
            onStep: ((String) -> Unit)? = null
        ): LocalAdbEndpoint? = AdbTransportCoordinator.connectLocalAdb(
            context,
            manager,
            connectTimeoutMs,
            mdnsTimeoutMs,
            wifiEnableDelayMs,
            tcpipWaitTimeoutMs,
            notifyGuardExternalReenable,
            onStep
        )

        suspend fun applySelfPermissionsOverConnectedAdb(
            context: Context,
            manager: AbsAdbConnectionManager
        ) = AdbTransportCoordinator.applySelfPermissionsOverConnectedAdb(context, manager)

        suspend fun applyPostPairingSetup(context: Context): PostPairingResult =
            AdbTransportCoordinator.applyPostPairingSetup(context)
    }
}
