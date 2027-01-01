package anu.autotcpip.adb

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AdbLogStore
import anu.autotcpip.AppPrefs
import anu.autotcpip.DebuggingGuardManager
import anu.autotcpip.WifiNetworkHelper
import anu.autotcpip.WirelessAdbAccessibilityService
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal object AdbSystemSettingsHelper {

    private const val TAG = "AdbSystemSettings"

    const val API_ANDROID_17 = 37
    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    val accessibilitySettingsLock = Any()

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
            AdbTransportCoordinator.execOverConnectedManagerWithTimeout(
                connectedManager,
                "settings put global adb_enabled 1"
            )
            if (isAdbEnabled(appContext)) {
                if (notifyGuardExternalReenable) {
                    DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
                }
                Log.i(TAG, "Enabled adb_enabled=1 over connected ADB.")
                return@withContext true
            }
        }

        if (connectedManager == null &&
            WifiNetworkHelper.isTcpipPortOpen(appContext, AdbConnectionManager.DEFAULT_TCPIP_PORT)
        ) {
            AdbTransportCoordinator.runLocalTcpipExec(appContext, "settings put global adb_enabled 1")
        }

        val enabledNow = isAdbEnabled(appContext)
        if (enabledNow && notifyGuardExternalReenable) {
            DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
        }
        enabledNow
    }

    suspend fun tryReopenTcpipViaUsbDebugging(
        context: Context,
        port: Int = AdbConnectionManager.DEFAULT_TCPIP_PORT,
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

        val defaultPort = AdbConnectionManager.DEFAULT_TCPIP_PORT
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
                    "Turned off Wireless debugging after TCP port $defaultPort opened.",
                    exitCode = 0
                )
                return@withContext true
            }
        }

        if (connectedManager != null && connectedManager.isConnected()) {
            AdbTransportCoordinator.execOverConnectedManagerWithTimeout(
                connectedManager,
                "settings put global adb_wifi_enabled 0"
            )
            if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                AdbLogStore.logInfo(
                    appContext,
                    "TcpipWorker",
                    "adb_wifi_enabled=0",
                    "Turned off Wireless debugging over local ADB after TCP port $defaultPort opened.",
                    exitCode = 0
                )
                return@withContext true
            }
        }

        if (connectedManager == null && WifiNetworkHelper.isTcpipPortOpen(appContext, defaultPort)) {
            AdbTransportCoordinator.runLocalTcpipExec(appContext, "settings put global adb_wifi_enabled 0")
            if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                AdbLogStore.logInfo(
                    appContext,
                    "TcpipWorker",
                    "adb_wifi_enabled=0",
                    "Turned off Wireless debugging over local ADB after TCP port $defaultPort opened.",
                    exitCode = 0
                )
                return@withContext true
            }
        }

        false
    }
}
