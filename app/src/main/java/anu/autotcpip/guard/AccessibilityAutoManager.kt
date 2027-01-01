package anu.autotcpip.guard

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import anu.autotcpip.AccessibilityRestoreReceiver
import anu.autotcpip.AccessibilitySyncStatus
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AdbLogStore
import anu.autotcpip.AppNotifications
import anu.autotcpip.R
import anu.autotcpip.WirelessAdbAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object AccessibilityAutoManager {

    private const val ACCESSIBILITY_CHANNEL_ID = "adb_a11y_monitor_channel"
    private const val ACCESSIBILITY_NOTIFICATION_ID = 3901
    private const val REQ_OPEN_ACCESSIBILITY_SETTINGS = 3902
    private const val REQ_ENABLE_ACCESSIBILITY_NOW = 3903
    private const val AUTO_RESTORE_COOLDOWN_MS = 45_000L

    private val accessibilitySyncMutex = Mutex()
    private val accessibilityConnectedFlow = MutableStateFlow(false)

    @Volatile
    private var lastAutoRestoreAttemptMs: Long = 0L

    fun markConnected(connected: Boolean) {
        accessibilityConnectedFlow.value = connected
    }

    suspend fun awaitAccessibilityConnected(timeoutMs: Long): Boolean {
        if (WirelessAdbAccessibilityService.isConnected) {
            accessibilityConnectedFlow.value = true
            return true
        }
        return withTimeoutOrNull(timeoutMs) {
            accessibilityConnectedFlow.first { it }
        } == true || WirelessAdbAccessibilityService.isConnected
    }

    suspend fun syncAccessibilityServiceState(
        context: Context,
        reason: String,
        bypassCooldown: Boolean = false,
        isServiceNeeded: (Context) -> Boolean
    ): AccessibilitySyncStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        accessibilitySyncMutex.withLock {
            val needed = isServiceNeeded(appContext)
            val enabledInSettings = AdbConnectionManager.isAccessibilityServiceEnabled(appContext)
            val isBound = WirelessAdbAccessibilityService.isConnected

            if (!needed) {
                cancelAccessibilityAlertNotification(appContext)
                if (DebuggingGuardPrefs.isAutoManageAccessibilityEnabled(appContext) && enabledInSettings) {
                    val turnedOff = setAccessibilityServiceEnabledLocked(
                        appContext = appContext,
                        enable = false,
                        bounceIfAlreadyListed = false,
                        reason = reason
                    )
                    if (turnedOff) {
                        return@withLock AccessibilitySyncStatus.DISABLED_NOT_NEEDED
                    }
                }
                return@withLock if (enabledInSettings && isBound) {
                    AccessibilitySyncStatus.RUNNING
                } else {
                    AccessibilitySyncStatus.IDLE_OFF
                }
            }

            if (enabledInSettings && isBound) {
                cancelAccessibilityAlertNotification(appContext)
                return@withLock AccessibilitySyncStatus.RUNNING
            }

            val now = SystemClock.elapsedRealtime()
            val canAttemptAutoEnable = DebuggingGuardPrefs.isAutoManageAccessibilityEnabled(appContext) &&
                AdbConnectionManager.hasWriteSecureSettings(appContext) &&
                (bypassCooldown || now - lastAutoRestoreAttemptMs >= AUTO_RESTORE_COOLDOWN_MS)

            if (canAttemptAutoEnable) {
                lastAutoRestoreAttemptMs = now
                val enabledOk = setAccessibilityServiceEnabledLocked(
                    appContext = appContext,
                    enable = true,
                    bounceIfAlreadyListed = enabledInSettings && !isBound,
                    reason = reason
                )
                if (enabledOk && awaitAccessibilityConnected(timeoutMs = 1_500L) &&
                    AdbConnectionManager.isAccessibilityServiceEnabled(appContext)
                ) {
                    cancelAccessibilityAlertNotification(appContext)
                    return@withLock AccessibilitySyncStatus.ENABLED_AUTOMATICALLY
                }
            }

            val status = if (!enabledInSettings) {
                AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL
            } else {
                AccessibilitySyncStatus.NOT_BOUND
            }

            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "sync ($reason)",
                when (status) {
                    AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL ->
                        "Accessibility Service is required but currently disabled."
                    else ->
                        "Accessibility Service is enabled in Android settings but not currently running."
                },
                exitCode = 1
            )

            if (DebuggingGuardPrefs.isAutoManageAccessibilityEnabled(appContext)) {
                postAccessibilityAlertNotification(appContext, status)
            }
            status
        }
    }

    private suspend fun setAccessibilityServiceEnabledLocked(
        appContext: Context,
        enable: Boolean,
        bounceIfAlreadyListed: Boolean,
        reason: String
    ): Boolean {
        if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            if (enable) {
                AdbLogStore.logError(
                    appContext,
                    "Accessibility",
                    "enable ($reason)",
                    "Cannot auto-enable Accessibility Service: WRITE_SECURE_SETTINGS is not granted."
                )
            }
            return false
        }

        val ok = AdbConnectionManager.setAccessibilityServiceEnabledWithBounce(
            context = appContext,
            enable = enable,
            bounceIfAlreadyListed = bounceIfAlreadyListed
        )
        if (ok) {
            AdbLogStore.logInfo(
                appContext,
                "Accessibility",
                "${if (enable) "enable" else "disable"} ($reason)",
                if (enable) {
                    "Enabled WirelessAdbAccessibilityService via WRITE_SECURE_SETTINGS."
                } else {
                    "Disabled WirelessAdbAccessibilityService because no active feature currently requires it."
                },
                exitCode = 0
            )
        } else {
            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "${if (enable) "enable" else "disable"} ($reason)",
                "Failed updating Accessibility Service via WRITE_SECURE_SETTINGS."
            )
        }
        return ok
    }

    private fun postAccessibilityAlertNotification(
        appContext: Context,
        status: AccessibilitySyncStatus
    ) {
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        AppNotifications.ensureChannel(
            nm = nm,
            channelId = ACCESSIBILITY_CHANNEL_ID,
            name = "Accessibility Service Alerts",
            importance = NotificationManager.IMPORTANCE_HIGH,
            description = "Alerts when the Accessibility Service is required but could not be started automatically."
        )

        val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val settingsPi = PendingIntent.getActivity(
            appContext,
            REQ_OPEN_ACCESSIBILITY_SETTINGS,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (status == AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL) {
            "Accessibility Service is off"
        } else {
            "Accessibility Service is not running"
        }
        val body = if (status == AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL) {
            "USB Debugging App Guard needs the Auto TCP/IP Accessibility Service. Tap Enable Now or open Accessibility Settings."
        } else {
            "The Accessibility Service is enabled in Android settings but not currently active. Tap Enable Now to restart it."
        }

        val builder = NotificationCompat.Builder(appContext, ACCESSIBILITY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(settingsPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(android.R.drawable.ic_menu_preferences, "Settings", settingsPi)

        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val restoreIntent = Intent(appContext, AccessibilityRestoreReceiver::class.java).apply {
                action = AccessibilityRestoreReceiver.ACTION_RESTORE_NOW
            }
            val restorePi = PendingIntent.getBroadcast(
                appContext,
                REQ_ENABLE_ACCESSIBILITY_NOW,
                restoreIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_menu_rotate, "Enable Now", restorePi)
        }

        nm.notify(ACCESSIBILITY_NOTIFICATION_ID, builder.build())
    }

    fun cancelAccessibilityAlertNotification(context: Context) {
        val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
        nm?.cancel(ACCESSIBILITY_NOTIFICATION_ID)
    }
}
