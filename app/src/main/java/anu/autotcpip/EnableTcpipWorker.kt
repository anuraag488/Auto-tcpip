package anu.autotcpip

import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class EnableTcpipWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private fun updateProgress(
        stepText: String,
        title: String = "Auto TCP/IP 5555 running",
        alwaysShow: Boolean = false
    ) {
        val isAutoBackground = inputData.getBoolean(KEY_IS_BACKGROUND_AUTO, false)
        if (alwaysShow || isAutoBackground || !AutoTcpipApp.isUiOpen) {
            AppNotifications.showProgressNotification(
                context = applicationContext,
                title = title,
                text = stepText
            )
        }
    }

    private fun isScreenOffOrLocked(): Boolean {
        val pm = applicationContext.getSystemService(PowerManager::class.java)
        val km = applicationContext.getSystemService(KeyguardManager::class.java)
        val screenOff = pm != null && !pm.isInteractive
        val locked = km != null && km.isKeyguardLocked
        return screenOff || locked
    }

    override suspend fun doWork(): Result {
        return LocalAdbCommandRunner.withExclusiveAdbAccess(applicationContext) {
            doWorkInternal()
        }
    }

    private suspend fun doWorkInternal(): Result {
        var hasPerm = AdbConnectionManager.hasWriteSecureSettings(applicationContext)
        var promptAssistActivated = false
        var enabledAccessibilityInThisRun = false
        var disabledA11yAfterSuccess = false
        var keepProgressNotificationOnExit = false
        val manager = AdbConnectionManager.getInstance(applicationContext)

        val isAutoBackground = inputData.getBoolean(KEY_IS_BACKGROUND_AUTO, false)

        return try {
            if (isAutoBackground && !AdbConnectionManager.isAdbEnabled(applicationContext)) {
                val guardedPkg = DebuggingGuardManager.getActiveGuardedForegroundPackage(applicationContext)
                if (guardedPkg != null) {
                    val skipMsg = "Skipped background TCP/IP reopen: guarded app '$guardedPkg' is in the foreground."
                    Log.i(TAG, skipMsg)
                    AdbLogStore.logInfo(applicationContext, "TcpipWorker", "skip (App Guard)", skipMsg, exitCode = 0)
                    return Result.success(workDataOf(KEY_RESULT_MESSAGE to skipMsg))
                }
            }

            updateProgress("Checking if ADB TCP port 5555 is already open...")

            if (WifiNetworkHelper.isTcpipPortOpen(applicationContext, AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
                Log.i(TAG, "TCP port 5555 is already open; skipping adbd tcpip restart.")
                AdbLogStore.logInfo(applicationContext, "TcpipWorker", "check port 5555", "TCP port 5555 already open; skipped adbd restart.", exitCode = 0)

                if (hasPerm) {
                    runCatching {
                        Settings.Global.putLong(
                            applicationContext.contentResolver,
                            "adb_allowed_connection_time",
                            0L
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Failed updating adb_allowed_connection_time: ${err.message}")
                    }
                } else {
                    try {
                        val connected = AdbConnectionManager.connectToEndpoint(
                            context = applicationContext,
                            manager = manager,
                            endpoint = LocalAdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT),
                            connectTimeoutMs = 6_000L
                        )
                        if (connected) {
                            AdbConnectionManager.applySelfPermissionsOverConnectedAdb(
                                applicationContext,
                                manager
                            )
                            hasPerm = AdbConnectionManager.hasWriteSecureSettings(applicationContext)
                        }
                    } finally {
                        runCatching { manager.disconnect() }
                    }
                }

                val wasAdbEnabled = AdbConnectionManager.isAdbEnabled(applicationContext)
                val adbEnabledNow = AdbConnectionManager.ensureAdbEnabled(applicationContext)
                if (!wasAdbEnabled && adbEnabledNow) {
                    WifiNetworkHelper.waitForTcpipPortOpen(
                        context = applicationContext,
                        port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                        timeoutMs = 5_000L
                    )
                }

                val disabledWireless = AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(
                    applicationContext
                )
                val disabledA11y = disableAccessibilityHelperIfUnneeded(enabledAccessibilityInThisRun)
                disabledA11yAfterSuccess = disabledA11y
                AppNotifications.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = true)

                val msg = buildString {
                    append("Port 5555 is already open. Skipped adbd restart.")
                    if (adbEnabledNow) append(" adb_enabled=1.")
                    if (disabledWireless) append(" Wireless debugging turned off.")
                    if (disabledA11y) append(" Accessibility helper disabled.")
                }

                return Result.success(workDataOf(KEY_RESULT_MESSAGE to msg))
            }

            // Fast offline reopen: if USB debugging was turned off after port 5555 was already set
            // in this boot session, turning USB debugging back on reopens port 5555 without Wi-Fi.
            if (hasPerm && !AdbConnectionManager.isAdbEnabled(applicationContext)) {
                updateProgress("Re-enabling USB debugging to reopen port 5555...")
                val reopenedOffline = AdbConnectionManager.tryReopenTcpipViaUsbDebugging(
                    context = applicationContext,
                    port = AdbConnectionManager.DEFAULT_TCPIP_PORT
                )
                if (reopenedOffline) {
                    Log.i(TAG, "Re-enabled USB debugging; TCP port 5555 reopened offline without Wi-Fi.")
                    AdbLogStore.logInfo(
                        applicationContext,
                        "TcpipWorker",
                        "adb_enabled=1 (offline reopen)",
                        "Re-enabled USB debugging; TCP port 5555 reopened without Wi-Fi.",
                        exitCode = 0,
                        endpoint = "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
                    )
                    val disabledWireless = AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(
                        applicationContext
                    )
                    AppNotifications.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = false)

                    val msg = buildString {
                        append("Re-enabled USB debugging. Port 5555 reopened without Wi-Fi.")
                        if (disabledWireless) append(" Wireless debugging turned off.")
                    }
                    return Result.success(workDataOf(KEY_RESULT_MESSAGE to msg))
                }
            }

            // Always show a visible notification with Stop button while waiting for Wi-Fi
            if (!WifiNetworkHelper.isWifiConnected(applicationContext)) {
                updateProgress(
                    stepText = "Waiting for Wi-Fi connection to enable TCP port 5555...",
                    title = "Auto TCP/IP 5555 waiting",
                    alwaysShow = true
                )
            }
            if (!waitForWifi(timeoutMs = 60_000L)) {
                Log.w(TAG, "Wi-Fi not connected within timeout; retrying.")
                AdbLogStore.logWarn(applicationContext, "TcpipWorker", "waitForWifi", "Wi-Fi not connected within 60s; retrying.")
                keepProgressNotificationOnExit = true
                updateProgress(
                    stepText = "Still waiting for Wi-Fi connection (retrying)...",
                    title = "Auto TCP/IP 5555 waiting",
                    alwaysShow = true
                )
                return Result.retry()
            }

            currentCoroutineContext().ensureActive()

            if (isAutoBackground && !AdbConnectionManager.isAdbEnabled(applicationContext)) {
                val guardedPkg = DebuggingGuardManager.getActiveGuardedForegroundPackage(applicationContext)
                if (guardedPkg != null) {
                    val skipMsg = "Skipped background TCP/IP reopen after Wi-Fi connect: guarded app '$guardedPkg' is in the foreground."
                    Log.i(TAG, skipMsg)
                    AdbLogStore.logInfo(applicationContext, "TcpipWorker", "skip (App Guard)", skipMsg, exitCode = 0)
                    return Result.success(workDataOf(KEY_RESULT_MESSAGE to skipMsg))
                }
            }

            val needsPromptAssist = AppPrefs.isAutoAllowDialogEnabled(applicationContext) &&
                (AppPrefs.isAllowAnyWifi(applicationContext) ||
                    AppPrefs.getTrustedWifiEntries(applicationContext).isNotEmpty())
            if (needsPromptAssist) {
                DebuggingGuardManager.setTcpipPromptAssistActive(applicationContext, true)
                promptAssistActivated = true
            }

            if (hasPerm) {
                if (AppPrefs.isAutoAllowDialogEnabled(applicationContext)) {
                    updateProgress("Enabling Accessibility helper for trusted Wi-Fi prompt...")
                    val alreadyEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(applicationContext)
                    if (!alreadyEnabled) {
                        val enabledOk = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
                            applicationContext,
                            true
                        )
                        enabledAccessibilityInThisRun = enabledOk
                        Log.i(TAG, "Enabled Accessibility helper before Wireless Debugging: $enabledOk")
                    }
                    val bindDeadline = SystemClock.elapsedRealtime() + 2_000L
                    while (!WirelessAdbAccessibilityService.isConnected &&
                        SystemClock.elapsedRealtime() < bindDeadline
                    ) {
                        delay(150L)
                    }
                }

                updateProgress("Enabling Wireless Debugging...")
                runCatching {
                    Settings.Global.putLong(
                        applicationContext.contentResolver,
                        "adb_allowed_connection_time",
                        0L
                    )
                    Settings.Global.putInt(applicationContext.contentResolver, "adb_wifi_enabled", 1)
                }.onFailure { err ->
                    Log.w(TAG, "Failed writing global ADB settings: ${err.message}")
                }
                delay(4_500L)
            } else {
                Log.w(TAG, "Missing WRITE_SECURE_SETTINGS; proceeding only if Wireless Debugging is already on.")
            }

            currentCoroutineContext().ensureActive()

            updateProgress("Connecting to local Wireless ADB via mDNS...")
            val connected = AdbConnectionManager.connectToEndpoint(
                context = applicationContext,
                manager = manager,
                endpoint = LocalAdbEndpoint.AutoMdns,
                connectTimeoutMs = 16_000L,
                mdnsDiscoveryTimeoutMs = 15_000L
            )
            currentCoroutineContext().ensureActive()

            if (!connected) {
                if (isScreenOffOrLocked()) {
                    Log.w(TAG, "Wireless ADB connect failed while screen is off/locked; retrying.")
                    AdbLogStore.logWarn(applicationContext, "TcpipWorker", "autoConnect (Wireless ADB)", "Screen is off/locked; waiting for unlock to allow Wireless Debugging prompt.")
                    keepProgressNotificationOnExit = true
                    updateProgress(
                        stepText = "Waiting for screen unlock to allow Wireless Debugging prompt...",
                        title = "Auto TCP/IP 5555 waiting",
                        alwaysShow = true
                    )
                } else {
                    Log.e(TAG, "Failed to discover or connect to local ADB daemon.")
                    AdbLogStore.logError(applicationContext, "TcpipWorker", "autoConnect (Wireless ADB)", "Failed to discover or connect to local Wireless ADB daemon.", exitCode = -1)
                }
                return Result.retry()
            }

            if (!hasPerm || !AdbConnectionManager.isAdbTimeoutDisabled(applicationContext)) {
                AdbConnectionManager.applySelfPermissionsOverConnectedAdb(
                    applicationContext,
                    manager
                )
            }

            updateProgress("Switching adbd to TCP port 5555...")
            val adbdResponse = AdbConnectionManager.sendTcpipSafely(applicationContext, manager, AdbConnectionManager.DEFAULT_TCPIP_PORT)
            Log.i(TAG, "adbd tcpip response: ${adbdResponse.ifEmpty { "(restarted)" }}")

            runCatching { manager.disconnect() }

            updateProgress("Verifying TCP port 5555 is listening...")
            var portOpen = WifiNetworkHelper.waitForTcpipPortOpen(
                context = applicationContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                timeoutMs = 10_000L
            )

            var adbEnabledNow = AdbConnectionManager.isAdbEnabled(applicationContext)
            if (portOpen) {
                val wasAdbEnabled = adbEnabledNow
                if (!wasAdbEnabled) {
                    updateProgress("Ensuring USB debugging (adb_enabled=1) is enabled...")
                }
                adbEnabledNow = AdbConnectionManager.ensureAdbEnabled(applicationContext)
                if (!wasAdbEnabled && adbEnabledNow) {
                    portOpen = WifiNetworkHelper.waitForTcpipPortOpen(
                        context = applicationContext,
                        port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                        timeoutMs = 5_000L
                    )
                }
            }

            var disabledWirelessAfterSuccess = false
            if (portOpen) {
                disabledWirelessAfterSuccess = AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(
                    applicationContext
                )
                disabledA11yAfterSuccess = disableAccessibilityHelperIfUnneeded(enabledAccessibilityInThisRun)
                AppNotifications.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = false)
            }

            if (portOpen) {
                AdbLogStore.logInfo(applicationContext, "TcpipWorker", "tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}", adbdResponse.ifEmpty { "Switched adbd to TCP port 5555 (verified open)." }, exitCode = 0, endpoint = "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}")
            } else {
                AdbLogStore.logError(applicationContext, "TcpipWorker", "tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}", "Sent tcpip:5555 (${adbdResponse.ifEmpty { "no output" }}), but port 5555 did not open within 10s.", exitCode = 1)
            }
            val resultMsg = if (portOpen) {
                buildString {
                    append("Switched adbd to TCP port 5555 (verified open).")
                    append(if (adbEnabledNow) " adb_enabled=1." else " adb_enabled=0.")
                    if (disabledWirelessAfterSuccess) append(" Wireless debugging turned off.")
                    if (disabledA11yAfterSuccess) append(" Accessibility helper disabled.")
                }
            } else {
                "Sent tcpip:5555 (${adbdResponse.ifEmpty { "no output" }}), but port 5555 did not open within 10s."
            }

            Result.success(workDataOf(KEY_RESULT_MESSAGE to resultMsg))
        } catch (e: CancellationException) {
            keepProgressNotificationOnExit = false
            Log.i(TAG, "EnableTcpipWorker cancelled.")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error switching ADB to tcpip 5555", e)
            AdbLogStore.logShellCrash(applicationContext, "TcpipWorker", "tcpip:5555", e.message ?: e.javaClass.simpleName, throwable = e)
            Result.retry()
        } finally {
            runCatching { manager.disconnect() }
            if (promptAssistActivated) {
                withContext(NonCancellable) {
                    DebuggingGuardManager.setTcpipPromptAssistActive(applicationContext, false)
                }
            }
            if (!keepProgressNotificationOnExit) {
                AppNotifications.cancelProgressNotification(applicationContext)
            }
            if (enabledAccessibilityInThisRun && !disabledA11yAfterSuccess && !keepProgressNotificationOnExit) {
                disableAccessibilityHelperIfUnneeded(enabledByThisRun = true)
            }
        }
    }

    private fun disableAccessibilityHelperIfUnneeded(enabledByThisRun: Boolean): Boolean {
        if (!enabledByThisRun) return false
        if (DebuggingGuardManager.isAutoManageAccessibilityEnabled(applicationContext)) return false
        if (DebuggingGuardManager.isAccessibilityServiceNeeded(applicationContext)) return false
        if (!AdbConnectionManager.hasWriteSecureSettings(applicationContext)) return false
        if (!AdbConnectionManager.isAccessibilityServiceEnabled(applicationContext)) return false

        val disabledOk = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
            applicationContext,
            false
        )
        Log.i(TAG, "Disabled temporary Accessibility helper after tcpip 5555: $disabledOk")
        return disabledOk
    }

    private suspend fun waitForWifi(timeoutMs: Long): Boolean {
        val cm = applicationContext.getSystemService(ConnectivityManager::class.java)
        val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return true
        }

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()

                val unregistered = AtomicBoolean(false)
                lateinit var callback: ConnectivityManager.NetworkCallback
                fun unregisterOnce() {
                    if (unregistered.compareAndSet(false, true)) {
                        runCatching { cm.unregisterNetworkCallback(callback) }
                    }
                }
                callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) {
                            unregisterOnce()
                            cont.resume(true)
                        }
                    }
                }

                runCatching {
                    cm.registerNetworkCallback(request, callback)
                }.onFailure {
                    unregistered.set(true)
                    if (cont.isActive) cont.resume(false)
                }
                cont.invokeOnCancellation {
                    unregisterOnce()
                }
            }
        } ?: false
    }

    companion object {
        private const val TAG = "EnableTcpipWorker"
        const val WORK_TAG = "auto_tcpip_5555_work"
        const val UNIQUE_BOOT_WORK = "enable_adb_tcpip_on_boot"
        const val UNIQUE_MANUAL_WORK = "manual_test_tcpip_5555"
        const val KEY_RESULT_MESSAGE = "result_message"
        const val KEY_IS_BACKGROUND_AUTO = "is_background_auto"
    }
}
