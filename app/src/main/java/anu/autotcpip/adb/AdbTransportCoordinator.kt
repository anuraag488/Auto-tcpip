package anu.autotcpip.adb

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AdbLogStore
import anu.autotcpip.AppPrefs
import anu.autotcpip.LocalAdbCommandRunner
import anu.autotcpip.LocalAdbEndpoint
import anu.autotcpip.PostPairingResult
import anu.autotcpip.WifiNetworkHelper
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

internal object AdbTransportCoordinator {

    private const val TAG = "AdbTransportCoord"
    private val ioWatchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    suspend fun execOverConnectedManagerWithTimeout(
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

    suspend fun sendTcpipSafely(
        context: Context,
        manager: AbsAdbConnectionManager,
        port: Int = AdbConnectionManager.DEFAULT_TCPIP_PORT,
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
            while (SystemClock.elapsedRealtime() < deadline) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                val finished = withTimeoutOrNull(minOf(250L, remaining)) { sendDone.await() }
                if (finished != null) return finished
                if (WifiNetworkHelper.isTcpipPortOpen(appContext, port, timeoutMs = 200)) break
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

    suspend fun runLocalTcpipExec(appContext: Context, command: String) {
        LocalAdbCommandRunner.withExclusiveAdbAccess(appContext) {
            val manager = AdbConnectionManager.getInstance(appContext)
            try {
                val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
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
        val manager = AdbConnectionManager.getInstance(appContext)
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
        wifiEnableDelayMs: Long = 800L,
        tcpipWaitTimeoutMs: Long = 6_000L,
        notifyGuardExternalReenable: Boolean = true,
        onStep: ((String) -> Unit)? = null
    ): LocalAdbEndpoint? {
        val appContext = context.applicationContext
        val defaultPort = AdbConnectionManager.DEFAULT_TCPIP_PORT
        var portOpen = WifiNetworkHelper.isTcpipPortOpen(appContext, defaultPort)
        if (!portOpen &&
            !AdbSystemSettingsHelper.isAdbEnabled(appContext) &&
            AdbSystemSettingsHelper.hasWriteSecureSettings(appContext)
        ) {
            onStep?.invoke("Port 5555 is closed and USB debugging is off; enabling USB debugging to reopen port 5555 offline...")
            portOpen = AdbSystemSettingsHelper.tryReopenTcpipViaUsbDebugging(
                context = appContext,
                port = defaultPort,
                notifyGuardExternalReenable = notifyGuardExternalReenable
            )
        }

        if (portOpen) {
            onStep?.invoke("Port 5555 is open; connecting to 127.0.0.1:$defaultPort...")
            val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", defaultPort)
            if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs, mdnsTimeoutMs)) {
                AdbSystemSettingsHelper.ensureAdbEnabled(
                    context = appContext,
                    connectedManager = manager,
                    notifyGuardExternalReenable = notifyGuardExternalReenable
                )
                AdbSystemSettingsHelper.disableWirelessDebuggingAfterTcpipIfEnabled(appContext, manager)
                return tcp
            }
            onStep?.invoke("TCP $defaultPort probe open, but ADB handshake failed; checking Wireless ADB fallback.")
        }

        if (!AppPrefs.isPaired(appContext)) {
            onStep?.invoke("Port 5555 is closed and Wireless ADB is not paired.")
            return null
        }
        if (!WifiNetworkHelper.isWifiConnected(appContext)) {
            onStep?.invoke("Port 5555 is closed and Wi-Fi is disconnected; Wireless ADB unavailable.")
            return null
        }
        if (!AdbSystemSettingsHelper.hasLocalNetworkPermission(appContext)) {
            onStep?.invoke("Port 5555 is closed and Local Network permission is not granted.")
            return null
        }

        if (AdbSystemSettingsHelper.hasWriteSecureSettings(appContext)) {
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

        onStep?.invoke("Connected via Wireless Debugging. Opening TCP port $defaultPort...")
        sendTcpipSafely(appContext, manager, defaultPort, 3_500L)
        runCatching { manager.disconnect() }

        if (WifiNetworkHelper.waitForTcpipPortOpen(appContext, defaultPort, tcpipWaitTimeoutMs)) {
            val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", defaultPort)
            if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs, mdnsTimeoutMs)) {
                AdbSystemSettingsHelper.ensureAdbEnabled(
                    context = appContext,
                    connectedManager = manager,
                    notifyGuardExternalReenable = notifyGuardExternalReenable
                )
                AdbSystemSettingsHelper.disableWirelessDebuggingAfterTcpipIfEnabled(appContext, manager)
                onStep?.invoke("Connected to 127.0.0.1:$defaultPort (adb_enabled verified).")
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
            if (Build.VERSION.SDK_INT >= AdbSystemSettingsHelper.API_ANDROID_17) {
                add("pm grant ${appContext.packageName} ${AdbSystemSettingsHelper.PERMISSION_ACCESS_LOCAL_NETWORK}")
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

        if (AdbSystemSettingsHelper.hasWriteSecureSettings(appContext)) {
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
            val manager = AdbConnectionManager.getInstance(appContext)
            var connected = false

            for (attempt in 1..3) {
                delay(if (attempt == 1) 800L else 1_500L)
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
                    writeSecureGranted = AdbSystemSettingsHelper.hasWriteSecureSettings(appContext),
                    timeoutDisabled = AdbSystemSettingsHelper.isAdbTimeoutDisabled(appContext),
                    detail = "Paired, but auto-connect failed. Keep Wireless Debugging ON and tap Test tcpip 5555."
                ).also { AdbLogStore.logError(appContext, "Pairing", "applyPostPairingSetup", it.detail) }
            }

            try {
                applySelfPermissionsOverConnectedAdb(appContext, manager)

                val granted = AdbSystemSettingsHelper.hasWriteSecureSettings(appContext)
                val timeoutDisabled = AdbSystemSettingsHelper.isAdbTimeoutDisabled(appContext)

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
