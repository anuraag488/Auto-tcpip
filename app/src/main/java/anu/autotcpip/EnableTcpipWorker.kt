package anu.autotcpip

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

class EnableTcpipWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private fun updateProgress(stepText: String) {
        val isAutoBackground = inputData.getBoolean(KEY_IS_BACKGROUND_AUTO, false)
        if (isAutoBackground || !MainActivity.isUiOpen) {
            AdbConnectionManager.showProgressNotification(
                context = applicationContext,
                title = "Auto TCP/IP 5555 running",
                text = stepText
            )
        }
    }

    override suspend fun doWork(): Result {
        var hasPerm = AdbConnectionManager.hasWriteSecureSettings(applicationContext)
        var enabledAccessibilityInThisRun = false
        var disabledA11yAfterSuccess = false
        val manager = AdbConnectionManager.getInstance(applicationContext)

        return try {
            updateProgress("Checking if ADB TCP port 5555 is already open...")

            // 1. Check if adbd is already listening on TCP port 5555 before toggling Wireless Debugging
            if (AdbConnectionManager.isTcpipPortOpen(applicationContext, AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
                Log.i(TAG, "TCP port 5555 is already open; skipping adbd tcpip restart.")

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
                        runCatching { manager.disconnect() }
                        val connected = runCatching {
                            manager.connect("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
                        }.getOrDefault(false) || manager.isConnected()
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

                // Make sure adb_enabled=1 after confirming port 5555 is open
                val wasAdbEnabled = AdbConnectionManager.isAdbEnabled(applicationContext)
                val adbEnabledNow = AdbConnectionManager.ensureAdbEnabled(applicationContext)
                if (!wasAdbEnabled && adbEnabledNow) {
                    AdbConnectionManager.waitForTcpipPortOpen(
                        context = applicationContext,
                        port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                        timeoutMs = 5_000L
                    )
                }

                val disabledA11y = disableAccessibilityHelperIfEnabled()
                disabledA11yAfterSuccess = disabledA11y
                AdbConnectionManager.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = true)

                val msg = buildString {
                    append("Port 5555 is already open. Skipped adbd restart.")
                    if (adbEnabledNow) append(" adb_enabled=1.")
                    if (disabledA11y) append(" Accessibility helper disabled.")
                }

                return Result.success(workDataOf(KEY_RESULT_MESSAGE to msg))
            }

            // 2. Wait for Wi-Fi before enabling Wireless Debugging
            updateProgress("Waiting for Wi-Fi connection...")
            if (!waitForWifi(timeoutMs = 60_000L)) {
                Log.w(TAG, "Wi-Fi not connected within timeout; retrying.")
                return Result.retry()
            }

            coroutineContext.ensureActive()

            if (hasPerm) {
                // 2a. Enable accessibility helper BEFORE enabling Wireless Debugging if auto-allow is enabled
                if (AdbConnectionManager.isAutoAllowDialogEnabled(applicationContext)) {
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

                // 2b. Disable auth timeout and turn on Wireless Debugging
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

            coroutineContext.ensureActive()

            // 3. Connect locally via mDNS and switch adbd to tcpip:5555
            updateProgress("Connecting to local Wireless ADB via mDNS...")
            runCatching { manager.disconnect() }
            val connected = manager.autoConnect(applicationContext, 15_000L)
            coroutineContext.ensureActive()

            if (!connected) {
                Log.e(TAG, "Failed to discover or connect to local ADB daemon.")
                return Result.retry()
            }

            if (!hasPerm || !AdbConnectionManager.isAdbTimeoutDisabled(applicationContext)) {
                AdbConnectionManager.applySelfPermissionsOverConnectedAdb(
                    applicationContext,
                    manager
                )
            }

            updateProgress("Switching adbd to TCP port 5555...")
            var adbdResponse = ""
            manager.openStream("tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}").use { stream ->
                adbdResponse = runCatching {
                    stream.openInputStream().bufferedReader().readText().trim()
                }.getOrDefault("")
                Log.i(TAG, "adbd response: $adbdResponse")
            }

            runCatching { manager.disconnect() }

            // 4. Wait for adbd to finish restarting and actually open TCP port 5555
            updateProgress("Verifying TCP port 5555 is listening...")
            var portOpen = AdbConnectionManager.waitForTcpipPortOpen(
                context = applicationContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                timeoutMs = 10_000L
            )

            // 5. Ensure adb_enabled=1 once port 5555 is open, then confirm 5555 stays open
            var adbEnabledNow = AdbConnectionManager.isAdbEnabled(applicationContext)
            if (portOpen) {
                val wasAdbEnabled = adbEnabledNow
                if (!wasAdbEnabled) {
                    updateProgress("Ensuring USB debugging (adb_enabled=1) is enabled...")
                }
                adbEnabledNow = AdbConnectionManager.ensureAdbEnabled(applicationContext)
                if (!wasAdbEnabled && adbEnabledNow) {
                    portOpen = AdbConnectionManager.waitForTcpipPortOpen(
                        context = applicationContext,
                        port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                        timeoutMs = 5_000L
                    )
                }
            }

            // 6. Disable Accessibility helper and post notification if UI is not open
            if (portOpen) {
                disabledA11yAfterSuccess = disableAccessibilityHelperIfEnabled()
                AdbConnectionManager.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = false)
            }

            val resultMsg = if (portOpen) {
                buildString {
                    append("Switched adbd to TCP port 5555 (verified open).")
                    append(if (adbEnabledNow) " adb_enabled=1." else " adb_enabled=0.")
                    if (disabledA11yAfterSuccess) append(" Accessibility helper disabled.")
                }
            } else {
                "Sent tcpip:5555 (${adbdResponse.ifEmpty { "no output" }}), but port 5555 did not open within 10s."
            }

            Result.success(workDataOf(KEY_RESULT_MESSAGE to resultMsg))
        } catch (e: CancellationException) {
            Log.i(TAG, "EnableTcpipWorker cancelled.")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error switching ADB to tcpip 5555", e)
            Result.retry()
        } finally {
            runCatching { manager.disconnect() }
            AdbConnectionManager.cancelProgressNotification(applicationContext)
            if (enabledAccessibilityInThisRun && !disabledA11yAfterSuccess) {
                disableAccessibilityHelperIfEnabled()
            }
        }
    }

    private fun disableAccessibilityHelperIfEnabled(): Boolean {
        if (!AdbConnectionManager.hasWriteSecureSettings(applicationContext)) return false
        if (!AdbConnectionManager.isAccessibilityServiceEnabled(applicationContext)) return false

        val disabledOk = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
            applicationContext,
            false
        )
        Log.i(TAG, "Disabled Accessibility helper after tcpip 5555: $disabledOk")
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

                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) {
                            cm.unregisterNetworkCallback(this)
                            cont.resume(true)
                        }
                    }
                }

                cm.registerNetworkCallback(request, callback)
                cont.invokeOnCancellation {
                    runCatching { cm.unregisterNetworkCallback(callback) }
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
