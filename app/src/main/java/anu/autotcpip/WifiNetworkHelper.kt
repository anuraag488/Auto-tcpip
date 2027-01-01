package anu.autotcpip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

sealed class CurrentWifiSsidResult {
    data class Found(val ssid: String) : CurrentWifiSsidResult()
    data object NotOnWifi : CurrentWifiSsidResult()
    data object PermissionRequired : CurrentWifiSsidResult()
    data object LocationDisabled : CurrentWifiSsidResult()
    data class Unavailable(val reason: String) : CurrentWifiSsidResult()
}

object WifiNetworkHelper {

    private val WIFI_STATUS_SSID_REGEX = Regex("""Wifi is connected to "(.+)"""")

    fun isWifiConnected(context: Context): Boolean {
        return runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
    }

    suspend fun waitForWifi(context: Context, timeoutMs: Long): Boolean {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return false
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

    fun getLocalWifiIpv4(context: Context): String? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val network = cm.activeNetwork ?: return@runCatching null
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@runCatching null
            val linkProps = cm.getLinkProperties(network) ?: return@runCatching null
            linkProps.linkAddresses
                .map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()
    }

    suspend fun isTcpipPortOpen(
        context: Context? = null,
        port: Int = AdbConnectionManager.DEFAULT_TCPIP_PORT,
        timeoutMs: Int = 250
    ): Boolean = withContext(Dispatchers.IO) {
        if (port == AdbConnectionManager.DEFAULT_TCPIP_PORT && LocalAdbCommandRunner.isConnectedToTcpip5555()) {
            return@withContext true
        }
        val hosts = buildList {
            add("127.0.0.1")
            add("::1")
            context?.let { getLocalWifiIpv4(it) }?.let { add(it) }
        }.distinct()

        for (host in hosts) {
            val reachable = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
            if (reachable) return@withContext true
        }
        false
    }

    suspend fun waitForTcpipPortOpen(
        context: Context,
        port: Int = AdbConnectionManager.DEFAULT_TCPIP_PORT,
        timeoutMs: Long = 10_000L,
        pollIntervalMs: Long = 400L
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var stepDelay = minOf(150L, pollIntervalMs)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isTcpipPortOpen(context, port)) {
                return true
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            delay(minOf(stepDelay, remaining))
            stepDelay = minOf(pollIntervalMs, stepDelay + 100L)
        }
        return isTcpipPortOpen(context, port)
    }

    private fun cleanSsid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim().removeSurrounding("\"").trim()
        if (trimmed.isEmpty() || trimmed.equals("<unknown ssid>", ignoreCase = true)) {
            return null
        }
        return trimmed
    }

    private suspend fun readSsidViaConnectivityCallback(cm: ConnectivityManager): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return withTimeoutOrNull(2_000L) {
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
                callback = object : ConnectivityManager.NetworkCallback(
                    FLAG_INCLUDE_LOCATION_INFO
                ) {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        val wifiInfo = networkCapabilities.transportInfo as? WifiInfo
                        val ssid = cleanSsid(wifiInfo?.ssid)
                        if (cont.isActive) {
                            unregisterOnce()
                            cont.resume(ssid)
                        }
                    }
                }

                runCatching {
                    cm.registerNetworkCallback(request, callback)
                }.onFailure {
                    unregistered.set(true)
                    if (cont.isActive) cont.resume(null)
                }

                cont.invokeOnCancellation {
                    unregisterOnce()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readSsidViaWifiManager(context: Context): String? {
        return runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            cleanSsid(wm?.connectionInfo?.ssid)
        }.getOrNull()
    }

    private suspend fun readSsidViaLocalAdb5555(context: Context): String? =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!isTcpipPortOpen(appContext, AdbConnectionManager.DEFAULT_TCPIP_PORT)) return@withContext null
            val res = LocalAdbCommandRunner.runShellCommand(
                context = appContext,
                command = "cmd wifi status",
                timeoutMs = 8_000L,
                source = "WiFi"
            )
            if (!res.success) return@withContext null
            val match = WIFI_STATUS_SSID_REGEX.find(res.output)
            cleanSsid(match?.groupValues?.getOrNull(1))
        }

    suspend fun getCurrentWifiSsid(context: Context): CurrentWifiSsidResult =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val cm = appContext.getSystemService(ConnectivityManager::class.java)
                ?: return@withContext CurrentWifiSsidResult.Unavailable("Connectivity service unavailable.")
            val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                return@withContext CurrentWifiSsidResult.NotOnWifi
            }

            val hasFineLocation = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (hasFineLocation) {
                val fromCallback = readSsidViaConnectivityCallback(cm)
                if (fromCallback != null) {
                    return@withContext CurrentWifiSsidResult.Found(fromCallback)
                }
                val fromWifiManager = readSsidViaWifiManager(appContext)
                if (fromWifiManager != null) {
                    return@withContext CurrentWifiSsidResult.Found(fromWifiManager)
                }
            }

            val fromAdb = readSsidViaLocalAdb5555(appContext)
            if (fromAdb != null) {
                return@withContext CurrentWifiSsidResult.Found(fromAdb)
            }

            if (!hasFineLocation) {
                return@withContext CurrentWifiSsidResult.PermissionRequired
            }

            val lm = appContext.getSystemService(LocationManager::class.java)
            if (lm != null && !lm.isLocationEnabled) {
                return@withContext CurrentWifiSsidResult.LocationDisabled
            }

            CurrentWifiSsidResult.Unavailable("Android returned <unknown ssid>. Enter SSID manually.")
        }
}
