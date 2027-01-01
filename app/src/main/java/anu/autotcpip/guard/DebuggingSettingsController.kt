package anu.autotcpip.guard

import android.content.Context
import android.provider.Settings
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AdbLogStore
import anu.autotcpip.LocalAdbCommandRunner
import anu.autotcpip.ToggleActionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object DebuggingSettingsController {

    private const val LOG_SOURCE = "DebugGuard"
    const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    const val SETTING_ADB_AUTH_TIMEOUT = "adb_allowed_connection_time"

    private val debugToggleMutex = Mutex()
    private val authTimeoutMutex = Mutex()

    fun isDeveloperOptionsEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0
        ) == 1
    }.getOrDefault(false)

    fun isUsbDebuggingEnabled(context: Context): Boolean =
        AdbConnectionManager.isAdbEnabled(context.applicationContext)

    fun isWirelessDebuggingEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            SETTING_ADB_WIFI_ENABLED,
            0
        ) == 1
    }.getOrDefault(false)

    fun getAdbAuthTimeoutMs(context: Context): Long = runCatching {
        Settings.Global.getLong(
            context.applicationContext.contentResolver,
            SETTING_ADB_AUTH_TIMEOUT,
            -1L
        )
    }.getOrDefault(-1L)

    fun isAdbAuthTimeoutDisabled(context: Context): Boolean =
        getAdbAuthTimeoutMs(context) == 0L

    fun formatAdbAuthTimeout(context: Context): String {
        val ms = getAdbAuthTimeoutMs(context)
        return when {
            ms == 0L -> "Disabled (0)"
            ms < 0L -> "Enabled (7 days)"
            ms % 86_400_000L == 0L -> "Enabled (${ms / 86_400_000L} days)"
            else -> "Enabled (${ms} ms)"
        }
    }

    suspend fun setDeveloperOptionsEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            if (!enable) {
                if (isUsbDebuggingEnabled(appContext)) {
                    writeGlobalIntSetting(appContext, Settings.Global.ADB_ENABLED, 0, "USB debugging")
                }
                if (isWirelessDebuggingEnabled(appContext)) {
                    writeGlobalIntSetting(appContext, SETTING_ADB_WIFI_ENABLED, 0, "Wireless debugging")
                }
                DebuggingGuardPrefs.setUsbDebugDisabledByGuard(appContext, false)
            }
            val res = writeGlobalIntSetting(
                appContext,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                if (enable) 1 else 0,
                "Developer options"
            )
            if (res.success && enable && DebuggingGuardPrefs.isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "developer-options-enabled")
            }
            res
        }
    }

    suspend fun setUsbDebuggingEnabled(
        context: Context,
        enable: Boolean,
        triggeredByGuard: Boolean = false,
        reason: String = "manual",
        onResetGuardTriggerCooldown: () -> Unit = {}
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            val res = writeGlobalIntSetting(
                appContext,
                Settings.Global.ADB_ENABLED,
                if (enable) 1 else 0,
                "USB debugging"
            )
            if (res.success) {
                if (enable) {
                    onResetGuardTriggerCooldown()
                    DebuggingGuardPrefs.setUsbDebugDisabledByGuard(appContext, false)
                    if (DebuggingGuardPrefs.isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "usb-debugging-enabled:$reason")
                    }
                } else {
                    DebuggingGuardPrefs.setUsbDebugDisabledByGuard(appContext, triggeredByGuard)
                }
            }
            res
        }
    }

    suspend fun setWirelessDebuggingEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            if (enable && !isDeveloperOptionsEnabled(appContext)) {
                writeGlobalIntSetting(
                    appContext,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    1,
                    "Developer options"
                )
            }
            val res = writeGlobalIntSetting(
                appContext,
                SETTING_ADB_WIFI_ENABLED,
                if (enable) 1 else 0,
                "Wireless debugging"
            )
            if (res.success && enable && DebuggingGuardPrefs.isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "wireless-debugging-enabled")
            }
            res
        }
    }

    suspend fun disableAdbAuthTimeoutNow(
        context: Context,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        authTimeoutMutex.withLock {
            if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                val ok = runCatching {
                    Settings.Global.putLong(appContext.contentResolver, SETTING_ADB_AUTH_TIMEOUT, 0L)
                }.getOrDefault(false)
                if (ok && isAdbAuthTimeoutDisabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        LOG_SOURCE,
                        "ADB auth timeout = 0 ($reason)",
                        "Disabled ADB authorization timeout (0).",
                        exitCode = 0
                    )
                    return@withLock ToggleActionResult(
                        success = true,
                        message = "ADB authorization timeout disabled (0)."
                    )
                }
            }

            val adbRes = LocalAdbCommandRunner.runShellCommand(
                appContext,
                "settings put global $SETTING_ADB_AUTH_TIMEOUT 0",
                timeoutMs = 10_000L,
                source = LOG_SOURCE
            )
            if (adbRes.success && isAdbAuthTimeoutDisabled(appContext)) {
                ToggleActionResult(
                    success = true,
                    message = "ADB authorization timeout disabled (0) via local ADB."
                )
            } else {
                val msg = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                    "WRITE_SECURE_SETTINGS is not granted and local ADB is unavailable."
                } else {
                    "Failed to disable ADB authorization timeout: ${adbRes.output}"
                }
                AdbLogStore.logError(appContext, LOG_SOURCE, "ADB auth timeout = 0 ($reason)", msg)
                ToggleActionResult(success = false, message = msg)
            }
        }
    }

    suspend fun enforceDisableAuthTimeoutIfNeeded(
        context: Context,
        reason: String
    ): Boolean {
        val appContext = context.applicationContext
        if (!DebuggingGuardPrefs.isAutoDisableAuthTimeoutEnabled(appContext)) return false
        if (isAdbAuthTimeoutDisabled(appContext)) return false
        return disableAdbAuthTimeoutNow(appContext, reason).success
    }

    private suspend fun writeGlobalIntSetting(
        appContext: Context,
        key: String,
        value: Int,
        label: String
    ): ToggleActionResult {
        val verb = if (value == 1) "Enabled" else "Disabled"
        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val writeOk = runCatching {
                Settings.Global.putInt(appContext.contentResolver, key, value)
            }.getOrDefault(false)
            val actual = runCatching {
                Settings.Global.getInt(appContext.contentResolver, key, -1)
            }.getOrDefault(-1)
            if (writeOk && actual == value) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "settings put global $key $value",
                    "$verb $label.",
                    exitCode = 0
                )
                return ToggleActionResult(success = true, message = "$verb $label.")
            }
        }

        val adbRes = LocalAdbCommandRunner.runShellCommand(
            appContext,
            "settings put global $key $value",
            timeoutMs = 10_000L,
            source = LOG_SOURCE
        )
        val actualAfterAdb = runCatching {
            Settings.Global.getInt(appContext.contentResolver, key, -1)
        }.getOrDefault(-1)
        return if (adbRes.success && actualAfterAdb == value) {
            ToggleActionResult(
                success = true,
                message = "$verb $label via local ADB."
            )
        } else {
            val detail = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                "WRITE_SECURE_SETTINGS is not granted and local ADB failed (${adbRes.output})."
            } else {
                "Unable to update $label (current value: $actualAfterAdb)."
            }
            AdbLogStore.logError(appContext, LOG_SOURCE, "settings put global $key $value", detail)
            ToggleActionResult(success = false, message = detail)
        }
    }
}
