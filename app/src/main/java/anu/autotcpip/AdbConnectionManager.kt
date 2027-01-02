package anu.autotcpip

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.atomic.AtomicReference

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

        val keyFile = File(context.filesDir, KEY_FILE_NAME)
        val certFile = File(context.filesDir, CERT_FILE_NAME)

        val loadedPair = if (keyFile.exists() && certFile.exists()) {
            runCatching {
                val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                val loadedKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                val loadedCert = certFile.inputStream().use { input ->
                    CertificateFactory.getInstance("X.509").generateCertificate(input)
                }
                loadedKey to loadedCert
            }.onFailure { err ->
                Log.w(TAG, "Corrupt ADB key/cert on disk; regenerating: ${err.message}")
                runCatching { keyFile.delete() }
                runCatching { certFile.delete() }
            }.getOrNull()
        } else {
            null
        }

        if (loadedPair != null) {
            privateKey = loadedPair.first
            certificate = loadedPair.second
        } else {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048, SecureRandom())
            }.generateKeyPair()

            privateKey = keyPair.private
            certificate = generateSelfSignedCert(keyPair.public, keyPair.private)

            writeBytesAtomically(keyFile, privateKey.encoded)
            writeBytesAtomically(certFile, certificate.encoded)
            cachedHasSavedKeys = true
        }
    }

    private fun writeBytesAtomically(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(target)) {
            target.writeBytes(data)
            runCatching { tmp.delete() }
        }
    }

    private fun generateSelfSignedCert(publicKey: PublicKey, privateKey: PrivateKey): Certificate {
        return SelfSignedX509Generator.generate(
            keyPair = KeyPair(publicKey, privateKey),
            commonName = "AutoTcpipApp"
        )
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "AutoTcpipApp"

    companion object {
        private const val TAG = "AdbConnectionManager"

        const val API_ANDROID_17 = 37
        const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

        const val KEY_FILE_NAME = "adb_private.key"
        const val CERT_FILE_NAME = "adb_cert.der"
        const val DEFAULT_TCPIP_PORT = 5555

        private val ioWatchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        internal val accessibilitySettingsLock = Any()

        @Volatile
        private var instance: AbsAdbConnectionManager? = null

        @Volatile
        private var cachedHasSavedKeys: Boolean = false

        fun getInstance(context: Context): AbsAdbConnectionManager {
            return instance ?: synchronized(this) {
                instance ?: AdbConnectionManager(context.applicationContext).also { instance = it }
            }
        }

        fun hasSavedKeys(context: Context): Boolean {
            if (cachedHasSavedKeys) return true
            val exists = File(context.filesDir, KEY_FILE_NAME).exists() &&
                File(context.filesDir, CERT_FILE_NAME).exists()
            if (exists) cachedHasSavedKeys = true
            return exists
        }

        fun readStreamText(stream: AdbStream, maxBytes: Int = 256 * 1024): String {
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val input = stream.openInputStream()
            var total = 0
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val read = try {
                    input.read(buf, 0, toRead)
                } catch (e: IOException) {
                    val msg = e.message.orEmpty()
                    if (stream.isClosed || msg.contains("Stream closed", ignoreCase = true)) {
                        break
                    }
                    throw e
                }
                if (read < 0) break
                if (read > 0) {
                    baos.write(buf, 0, read)
                    total += read
                }
            }
            return baos.toString(Charsets.UTF_8.name()).trim()
        }

        fun hasLocalNetworkPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < API_ANDROID_17) return true
            return ContextCompat.checkSelfPermission(
                context,
                PERMISSION_ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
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

        fun isAdbEnabled(context: Context): Boolean {
            return runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
            }.getOrDefault(false)
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val enabledFlag = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }.getOrDefault(0)
            if (enabledFlag != 1) return false

            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()

            val component = ComponentName(context, WirelessAdbAccessibilityService::class.java)
            val full = component.flattenToString()
            val short = component.flattenToShortString()

            return enabledServices.split(':')
                .map { it.trim() }
                .any { it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true) }
        }

        private fun readOtherAccessibilityServices(appContext: Context, full: String, short: String): MutableList<String> {
            val current = Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return current.split(':')
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() &&
                        !it.equals(full, ignoreCase = true) &&
                        !it.equals(short, ignoreCase = true)
                }
                .toMutableList()
        }

        fun setAccessibilityServiceEnabledViaSecureSettings(
            context: Context,
            enable: Boolean
        ): Boolean {
            val appContext = context.applicationContext
            if (!hasWriteSecureSettings(appContext)) return false

            return synchronized(accessibilitySettingsLock) {
                runCatching {
                    val component = ComponentName(appContext, WirelessAdbAccessibilityService::class.java)
                    val full = component.flattenToString()
                    val short = component.flattenToShortString()
                    val services = readOtherAccessibilityServices(appContext, full, short)

                    if (enable) {
                        services.add(full)
                    }

                    Settings.Secure.putString(
                        appContext.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        services.joinToString(":")
                    )
                    if (enable) {
                        Settings.Secure.putInt(
                            appContext.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            1
                        )
                    } else if (services.isEmpty()) {
                        Settings.Secure.putInt(
                            appContext.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            0
                        )
                    }
                    true
                }.onFailure { err ->
                    Log.w(TAG, "Failed updating accessibility service setting: ${err.message}")
                }.getOrDefault(false)
            }
        }

        suspend fun setAccessibilityServiceEnabledWithBounce(
            context: Context,
            enable: Boolean,
            bounceIfAlreadyListed: Boolean = false
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!hasWriteSecureSettings(appContext)) return@withContext false

            if (enable && bounceIfAlreadyListed) {
                synchronized(accessibilitySettingsLock) {
                    runCatching {
                        val component = ComponentName(appContext, WirelessAdbAccessibilityService::class.java)
                        val others = readOtherAccessibilityServices(
                            appContext,
                            component.flattenToString(),
                            component.flattenToShortString()
                        )
                        Settings.Secure.putString(
                            appContext.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            others.joinToString(":")
                        )
                    }
                }
                delay(400L)
            }
            setAccessibilityServiceEnabledViaSecureSettings(appContext, enable)
        }

        internal suspend fun execOverConnectedManagerWithTimeout(
            manager: AbsAdbConnectionManager,
            command: String,
            timeoutMs: Long = 3_500L
        ): String? {
            val stream = openStreamWithTimeout(manager, "exec:$command", timeoutMs) ?: return null
            val readJob = ioWatchdogScope.async {
                runCatching { stream.use { readStreamText(it) } }.getOrNull()
            }
            return try {
                val res = withTimeoutOrNull(timeoutMs) { readJob.await() }
                if (res == null) {
                    runCatching { stream.close() }
                    readJob.cancel()
                }
                res
            } catch (e: CancellationException) {
                runCatching { stream.close() }
                readJob.cancel()
                throw e
            }
        }

        suspend fun ensureAdbEnabled(
            context: Context,
            connectedManager: AbsAdbConnectionManager? = null,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (isAdbEnabled(appContext)) {
                return@withContext true
            }

            if (hasWriteSecureSettings(appContext)) {
                runCatching {
                    Settings.Global.putInt(
                        appContext.contentResolver,
                        Settings.Global.ADB_ENABLED,
                        1
                    )
                }.onFailure { err ->
                    Log.w(TAG, "Failed writing Settings.Global.ADB_ENABLED=1: ${err.message}")
                }
                if (isAdbEnabled(appContext)) {
                    if (notifyGuardExternalReenable) {
                        DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
                    }
                    Log.i(TAG, "Enabled adb_enabled=1 via WRITE_SECURE_SETTINGS.")
                    return@withContext true
                }
            }

            if (connectedManager != null && connectedManager.isConnected()) {
                execOverConnectedManagerWithTimeout(connectedManager, "settings put global adb_enabled 1")
                if (isAdbEnabled(appContext)) {
                    if (notifyGuardExternalReenable) {
                        DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
                    }
                    Log.i(TAG, "Enabled adb_enabled=1 over connected ADB.")
                    return@withContext true
                }
            }

            if (connectedManager == null && WifiNetworkHelper.isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) {
                runLocalTcpipExec(appContext, "settings put global adb_enabled 1")
            }

            val enabledNow = isAdbEnabled(appContext)
            if (enabledNow && notifyGuardExternalReenable) {
                DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
            }
            enabledNow
        }

        suspend fun tryReopenTcpipViaUsbDebugging(
            context: Context,
            port: Int = DEFAULT_TCPIP_PORT,
            waitTimeoutMs: Long = 3_500L,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (WifiNetworkHelper.isTcpipPortOpen(appContext, port)) return@withContext true
            if (isAdbEnabled(appContext)) return@withContext false
            if (!hasWriteSecureSettings(appContext)) return@withContext false

            runCatching {
                Settings.Global.putLong(
                    appContext.contentResolver,
                    "adb_allowed_connection_time",
                    0L
                )
                Settings.Global.putInt(
                    appContext.contentResolver,
                    Settings.Global.ADB_ENABLED,
                    1
                )
            }.onFailure { err ->
                Log.w(TAG, "Failed enabling USB debugging for offline tcpip:$port reopen: ${err.message}")
            }

            if (!isAdbEnabled(appContext)) return@withContext false
            if (notifyGuardExternalReenable) {
                DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
            }
            WifiNetworkHelper.waitForTcpipPortOpen(
                context = appContext,
                port = port,
                timeoutMs = waitTimeoutMs,
                pollIntervalMs = 200L
            )
        }

        fun restoreUsbDebuggingOffAfterTemporaryEnable(context: Context): Boolean {
            val appContext = context.applicationContext
            if (!hasWriteSecureSettings(appContext)) return !isAdbEnabled(appContext)

            runCatching {
                if (isAdbEnabled(appContext)) {
                    Settings.Global.putInt(
                        appContext.contentResolver,
                        Settings.Global.ADB_ENABLED,
                        0
                    )
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed restoring USB debugging back off: ${err.message}")
            }
            return !isAdbEnabled(appContext)
        }

        suspend fun disableWirelessDebuggingAfterTcpipIfEnabled(
            context: Context,
            connectedManager: AbsAdbConnectionManager? = null
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!AppPrefs.isAutoDisableWirelessAfterTcpipEnabled(appContext)) return@withContext false
            if (AppPrefs.isAutoPairingActive(appContext)) return@withContext false
            if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) return@withContext false

            if (hasWriteSecureSettings(appContext)) {
                runCatching {
                    Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 0)
                }.onFailure { err ->
                    Log.w(TAG, "Failed disabling adb_wifi_enabled via WRITE_SECURE_SETTINGS: ${err.message}")
                }
                if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        "TcpipWorker",
                        "adb_wifi_enabled=0",
                        "Turned off Wireless debugging after TCP port $DEFAULT_TCPIP_PORT opened.",
                        exitCode = 0
                    )
                    return@withContext true
                }
            }

            if (connectedManager != null && connectedManager.isConnected()) {
                execOverConnectedManagerWithTimeout(connectedManager, "settings put global adb_wifi_enabled 0")
                if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        "TcpipWorker",
                        "adb_wifi_enabled=0",
                        "Turned off Wireless debugging over local ADB after TCP port $DEFAULT_TCPIP_PORT opened.",
                        exitCode = 0
                    )
                    return@withContext true
                }
            }

            if (connectedManager == null && WifiNetworkHelper.isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) {
                runLocalTcpipExec(appContext, "settings put global adb_wifi_enabled 0")
                if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        "TcpipWorker",
                        "adb_wifi_enabled=0",
                        "Turned off Wireless debugging over local ADB after TCP port $DEFAULT_TCPIP_PORT opened.",
                        exitCode = 0
                    )
                    return@withContext true
                }
            }

            false
        }

        suspend fun sendTcpipSafely(
            context: Context,
            manager: AbsAdbConnectionManager,
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Long = 3_500L
        ): String {
            val appContext = context.applicationContext
            val streamRef = AtomicReference<AdbStream?>(null)
            val sendDone = CompletableDeferred<String>()
            val sendJob = ioWatchdogScope.launch {
                val result = runCatching {
                    val stream = manager.openStream("tcpip:$port")
                    streamRef.set(stream)
                    stream.use { s -> readStreamText(s) }
                }.getOrDefault("")
                sendDone.complete(result)
            }

            return try {
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                val initialWait = minOf(500L, timeoutMs)
                val quickResult = withTimeoutOrNull(initialWait) { sendDone.await() }
                if (quickResult != null) return quickResult

                while (SystemClock.elapsedRealtime() < deadline) {
                    if (WifiNetworkHelper.isTcpipPortOpen(appContext, port, timeoutMs = 200)) break
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) break
                    val finished = withTimeoutOrNull(minOf(350L, remaining)) { sendDone.await() }
                    if (finished != null) return finished
                }

                if (!sendDone.isCompleted) {
                    runCatching { streamRef.get()?.close() }
                    runCatching { manager.disconnect() }
                    sendJob.cancel()
                    ""
                } else {
                    sendDone.await()
                }
            } catch (e: CancellationException) {
                runCatching { streamRef.get()?.close() }
                runCatching { manager.disconnect() }
                sendJob.cancel()
                throw e
            }
        }

        private suspend fun runLocalTcpipExec(appContext: Context, command: String) {
            LocalAdbCommandRunner.withExclusiveAdbAccess(appContext) {
                val manager = getInstance(appContext)
                try {
                    val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", DEFAULT_TCPIP_PORT)
                    if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs = 4_000L, mdnsDiscoveryTimeoutMs = 4_000L)) {
                        execOverConnectedManagerWithTimeout(manager, command, timeoutMs = 3_000L)
                    }
                } finally {
                    runCatching { manager.disconnect() }
                }
            }
        }

        suspend fun pairWithTimeout(
            context: Context,
            host: String,
            port: Int,
            code: String,
            timeoutMs: Long = 15_000L
        ): Boolean {
            val appContext = context.applicationContext
            val manager = getInstance(appContext)
            runCatching { manager.disconnect() }
            val pairJob = ioWatchdogScope.async {
                runCatching { manager.pair(host, port, code) }.getOrDefault(false)
            }
            return try {
                val paired = withTimeoutOrNull(timeoutMs) { pairJob.await() } == true
                if (!paired) {
                    pairJob.cancel()
                }
                paired
            } catch (e: CancellationException) {
                pairJob.cancel()
                throw e
            } finally {
                runCatching { manager.disconnect() }
            }
        }

        suspend fun connectToEndpoint(
            context: Context,
            manager: AbsAdbConnectionManager,
            endpoint: LocalAdbEndpoint,
            connectTimeoutMs: Long = 10_000L,
            mdnsDiscoveryTimeoutMs: Long = 9_000L
        ): Boolean {
            runCatching { manager.disconnect() }
            val connectJob = ioWatchdogScope.async {
                when (endpoint) {
                    is LocalAdbEndpoint.Tcp -> {
                        runCatching { manager.connect(endpoint.host, endpoint.port) }.getOrDefault(false) ||
                            manager.isConnected()
                    }
                    LocalAdbEndpoint.AutoMdns -> {
                        runCatching { manager.autoConnect(context.applicationContext, mdnsDiscoveryTimeoutMs) }
                            .getOrDefault(false) || manager.isConnected()
                    }
                }
            }
            return try {
                val ok = withTimeoutOrNull(connectTimeoutMs) { connectJob.await() }
                if (ok == true) {
                    true
                } else {
                    runCatching { manager.disconnect() }
                    connectJob.cancel()
                    false
                }
            } catch (e: CancellationException) {
                runCatching { manager.disconnect() }
                connectJob.cancel()
                throw e
            }
        }

        suspend fun openStreamWithTimeout(
            manager: AbsAdbConnectionManager,
            service: String,
            timeoutMs: Long
        ): AdbStream? {
            val lock = Any()
            var callerAbandoned = false
            var openedStream: AdbStream? = null

            val openJob = ioWatchdogScope.async {
                val stream = runCatching { manager.openStream(service) }.getOrNull() ?: return@async null
                val shouldClose = synchronized(lock) {
                    if (callerAbandoned) {
                        true
                    } else {
                        openedStream = stream
                        false
                    }
                }
                if (shouldClose) {
                    runCatching { stream.close() }
                    null
                } else {
                    stream
                }
            }

            fun abandonAndCleanup() {
                val toClose = synchronized(lock) {
                    callerAbandoned = true
                    openedStream.also { openedStream = null }
                }
                if (toClose != null) {
                    runCatching { toClose.close() }
                }
                runCatching { manager.disconnect() }
                openJob.cancel()
            }

            return try {
                val stream = withTimeoutOrNull(timeoutMs) { openJob.await() }
                if (stream != null) {
                    synchronized(lock) { openedStream = null }
                    stream
                } else {
                    abandonAndCleanup()
                    null
                }
            } catch (e: CancellationException) {
                abandonAndCleanup()
                throw e
            }
        }

        suspend fun connectLocalAdb(
            context: Context,
            manager: AbsAdbConnectionManager,
            connectTimeoutMs: Long = 10_000L,
            mdnsTimeoutMs: Long = 9_000L,
            wifiEnableDelayMs: Long = 250L,
            tcpipWaitTimeoutMs: Long = 6_000L,
            notifyGuardExternalReenable: Boolean = true,
            onStep: ((String) -> Unit)? = null
        ): LocalAdbEndpoint? {
            val appContext = context.applicationContext
            var portOpen = WifiNetworkHelper.isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)
            if (!portOpen && !isAdbEnabled(appContext) && hasWriteSecureSettings(appContext)) {
                onStep?.invoke("Port 5555 is closed and USB debugging is off; enabling USB debugging to reopen port 5555 offline...")
                portOpen = tryReopenTcpipViaUsbDebugging(
                    context = appContext,
                    port = DEFAULT_TCPIP_PORT,
                    notifyGuardExternalReenable = notifyGuardExternalReenable
                )
            }

            if (portOpen) {
                onStep?.invoke("Port 5555 is open; connecting to 127.0.0.1:$DEFAULT_TCPIP_PORT...")
                val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", DEFAULT_TCPIP_PORT)
                if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs, mdnsTimeoutMs)) {
                    ensureAdbEnabled(
                        context = appContext,
                        connectedManager = manager,
                        notifyGuardExternalReenable = notifyGuardExternalReenable
                    )
                    disableWirelessDebuggingAfterTcpipIfEnabled(appContext, manager)
                    return tcp
                }
                onStep?.invoke("TCP $DEFAULT_TCPIP_PORT probe open, but ADB handshake failed; checking Wireless ADB fallback.")
            }

            if (!AppPrefs.isPaired(appContext)) {
                onStep?.invoke("Port 5555 is closed and Wireless ADB is not paired.")
                return null
            }
            if (!WifiNetworkHelper.isWifiConnected(appContext)) {
                onStep?.invoke("Port 5555 is closed and Wi-Fi is disconnected; Wireless ADB unavailable.")
                return null
            }
            if (!hasLocalNetworkPermission(appContext)) {
                onStep?.invoke("Port 5555 is closed and Local Network permission is not granted.")
                return null
            }

            if (hasWriteSecureSettings(appContext)) {
                val wirelessOn = runCatching {
                    Settings.Global.getInt(appContext.contentResolver, "adb_wifi_enabled", 0) == 1
                }.getOrDefault(false)
                if (!wirelessOn) {
                    onStep?.invoke("Port 5555 is closed; enabling Wireless Debugging...")
                    runCatching {
                        Settings.Global.putLong(appContext.contentResolver, "adb_allowed_connection_time", 0L)
                        Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 1)
                    }
                    delay(wifiEnableDelayMs)
                }
            }

            onStep?.invoke("Connecting to Wireless Debugging via mDNS...")
            if (!connectToEndpoint(appContext, manager, LocalAdbEndpoint.AutoMdns, connectTimeoutMs, mdnsTimeoutMs)) {
                return null
            }

            onStep?.invoke("Connected via Wireless Debugging. Opening TCP port $DEFAULT_TCPIP_PORT...")
            sendTcpipSafely(appContext, manager, DEFAULT_TCPIP_PORT, 3_500L)
            runCatching { manager.disconnect() }

            if (WifiNetworkHelper.waitForTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT, tcpipWaitTimeoutMs)) {
                val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", DEFAULT_TCPIP_PORT)
                if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs, mdnsTimeoutMs)) {
                    ensureAdbEnabled(
                        context = appContext,
                        connectedManager = manager,
                        notifyGuardExternalReenable = notifyGuardExternalReenable
                    )
                    disableWirelessDebuggingAfterTcpipIfEnabled(appContext, manager)
                    onStep?.invoke("Connected to 127.0.0.1:$DEFAULT_TCPIP_PORT (adb_enabled verified).")
                    return tcp
                }
            }

            return if (connectToEndpoint(appContext, manager, LocalAdbEndpoint.AutoMdns, connectTimeoutMs, mdnsTimeoutMs)) {
                LocalAdbEndpoint.AutoMdns
            } else {
                null
            }
        }

        suspend fun applySelfPermissionsOverConnectedAdb(
            context: Context,
            manager: AbsAdbConnectionManager
        ) {
            val appContext = context.applicationContext
            val commands = buildList {
                add("pm grant ${appContext.packageName} android.permission.WRITE_SECURE_SETTINGS")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add("pm grant ${appContext.packageName} android.permission.POST_NOTIFICATIONS")
                }
                if (Build.VERSION.SDK_INT >= API_ANDROID_17) {
                    add("pm grant ${appContext.packageName} $PERMISSION_ACCESS_LOCAL_NETWORK")
                }
                add("settings put global adb_allowed_connection_time 0")
            }

            for (cmd in commands) {
                val output = execOverConnectedManagerWithTimeout(manager, cmd, timeoutMs = 5_000L)
                if (output != null) {
                    AdbLogStore.logDebug(appContext, "Pairing", cmd, output.ifEmpty { "OK" }, exitCode = 0)
                    if (output.isNotEmpty()) {
                        Log.d(TAG, "Command [$cmd] output: $output")
                    }
                } else {
                    Log.w(TAG, "Command [$cmd] timed out or failed")
                    AdbLogStore.logError(appContext, "Pairing", cmd, "Command timed out or stream failed")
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
            return LocalAdbCommandRunner.withExclusiveAdbAccess(appContext) {
                val manager = getInstance(appContext)
                var connected = false

                for (attempt in 1..3) {
                    delay(if (attempt == 1) 300L else 1_200L)
                    connected = connectToEndpoint(
                        context = appContext,
                        manager = manager,
                        endpoint = LocalAdbEndpoint.AutoMdns,
                        connectTimeoutMs = 11_000L,
                        mdnsDiscoveryTimeoutMs = 10_000L
                    )
                    if (connected) break
                }

                if (!connected) {
                    return@withExclusiveAdbAccess PostPairingResult(
                        connected = false,
                        writeSecureGranted = hasWriteSecureSettings(appContext),
                        timeoutDisabled = isAdbTimeoutDisabled(appContext),
                        detail = "Paired, but auto-connect failed. Keep Wireless Debugging ON and tap Test tcpip 5555."
                    ).also { AdbLogStore.logError(appContext, "Pairing", "applyPostPairingSetup", it.detail) }
                }

                try {
                    applySelfPermissionsOverConnectedAdb(appContext, manager)

                    val granted = hasWriteSecureSettings(appContext)
                    val timeoutDisabled = isAdbTimeoutDisabled(appContext)

                    val detail = buildString {
                        append("Paired.")
                        append(if (granted) " Self permissions granted." else " WRITE_SECURE_SETTINGS pending.")
                        append(if (timeoutDisabled) " adb_allowed_connection_time=0." else " Timeout setting pending.")
                    }

                    AdbLogStore.logInfo(appContext, "Pairing", "applyPostPairingSetup", detail, exitCode = 0)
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
        }
    }
}
