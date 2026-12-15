package com.example.autotcpip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class EnableTcpipWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!waitForWifi(timeoutMs = 60_000L)) {
            Log.w(TAG, "Wi-Fi not connected within timeout; retrying.")
            return Result.retry()
        }

        val hasPerm = ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

        if (hasPerm) {
            Settings.Global.putInt(applicationContext.contentResolver, "adb_wifi_enabled", 1)
            delay(4_000L)
        } else {
            Log.w(TAG, "Missing WRITE_SECURE_SETTINGS; proceeding only if Wireless Debugging is already on.")
        }

        val manager = AdbConnectionManager.getInstance(applicationContext)
        return try {
            val connected = manager.autoConnect(applicationContext, 15_000L)
            if (!connected) {
                Log.e(TAG, "Failed to discover or connect to local ADB daemon.")
                return Result.retry()
            }

            manager.openStream("tcpip:5555").use { stream ->
                val response = stream.openInputStream().bufferedReader().readText()
                Log.i(TAG, "adbd response: $response")
            }

            Result.success()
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
    }
}
