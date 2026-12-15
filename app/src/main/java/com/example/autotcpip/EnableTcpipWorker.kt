package com.example.autotcpip

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Settings
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class EnableTcpipWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val hasPerm = AdbConnectionManager.hasWriteSecureSettings(applicationContext)

        // 1. Check if adbd is already listening on TCP port 5555 before toggling Wireless Debugging
        if (AdbConnectionManager.isTcpipPortOpen(AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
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
                // Attempt to self-grant permissions directly over already-open 127.0.0.1:5555
                val manager = AdbConnectionManager.getInstance(applicationContext)
                try {
                    val connected = runCatching {
                        manager.connect("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
                    }.getOrDefault(false)
                    if (connected) {
                        AdbConnectionManager.applySelfPermissionsOverConnectedAdb(
                            applicationContext,
                            manager
                        )
                    }
                } finally {
                    runCatching { manager.disconnect() }
                }
            }

            return Result.success(
                workDataOf(
                    KEY_RESULT_MESSAGE to "Port 5555 is already open. Skipped adbd restart."
                )
            )
        }

        // 2. Wait for Wi-Fi before enabling Wireless Debugging
        if (!waitForWifi(timeoutMs = 60_000L)) {
            Log.w(TAG, "Wi-Fi not connected within timeout; retrying.")
            return Result.retry()
        }

        if (hasPerm) {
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
            delay(4_000L)
        } else {
            Log.w(TAG, "Missing WRITE_SECURE_SETTINGS; proceeding only if Wireless Debugging is already on.")
        }

        // 3. Connect locally via mDNS and switch adbd to tcpip:5555
        val manager = AdbConnectionManager.getInstance(applicationContext)
        return try {
            val connected = manager.autoConnect(applicationContext, 15_000L)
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

            manager.openStream("tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}").use { stream ->
                val response = stream.openInputStream().bufferedReader().readText()
                Log.i(TAG, "adbd response: $response")
            }

            Result.success(
                workDataOf(
                    KEY_RESULT_MESSAGE to "Switched adbd to TCP port 5555."
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error switching ADB to tcpip 5555", e)
            Result.retry()
        } finally {
            runCatching { manager.disconnect() }
        }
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
        const val KEY_RESULT_MESSAGE = "result_message"
    }
}
