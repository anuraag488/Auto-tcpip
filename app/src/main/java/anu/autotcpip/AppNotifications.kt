package anu.autotcpip

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object AppNotifications {

    private const val TAG = "AppNotifications"

    private const val STATUS_CHANNEL_ID = "adb_tcpip_status_channel"
    private const val PROGRESS_CHANNEL_ID = "adb_background_work_channel"
    private const val AUTO_PAIRING_CHANNEL_ID = "adb_auto_pairing_channel"
    const val INSTALLER_RESULT_CHANNEL_ID = "adb_pkg_install_result_channel"

    private const val STATUS_NOTIFICATION_ID = 2001
    private const val PROGRESS_NOTIFICATION_ID = 2002
    private const val PROGRESS_STOP_REQ_CODE = 2003
    private const val AUTO_PAIRING_NOTIFICATION_ID = 2004
    private const val AUTO_PAIRING_STOP_REQ_CODE = 2005
    private const val INSTALLER_PROGRESS_NOTIFICATION_ID = 3001
    private const val SELF_UPDATE_NOTIFICATION_ID = 3099

    private val createdChannels = ConcurrentHashMap.newKeySet<String>()
    private const val RESULT_NOTIFICATION_ID_BASE = 10_000
    private const val RESULT_NOTIFICATION_ID_SPAN = 10_000
    private val nextResultNotificationId = AtomicInteger(0)

    fun ensureChannel(
        nm: NotificationManager,
        channelId: String,
        name: String,
        importance: Int,
        description: String,
        silent: Boolean = false
    ) {
        if (!createdChannels.add(channelId)) return
        val channel = NotificationChannel(channelId, name, importance).apply {
            this.description = description
            if (silent) {
                setSound(null, null)
                enableVibration(false)
            }
        }
        nm.createNotificationChannel(channel)
    }

    private fun mainActivityPendingIntent(appContext: Context, requestCode: Int): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun showAutoPairingNotification(context: Context, text: String) {
        val appContext = context.applicationContext
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return

        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(
                nm = nm,
                channelId = AUTO_PAIRING_CHANNEL_ID,
                name = "ADB Auto-Pairing Control",
                importance = NotificationManager.IMPORTANCE_HIGH,
                description = "Shows active Accessibility auto-pairing progress with a Stop button.",
                silent = true
            )

            val stopIntent = Intent(appContext, StopWorkReceiver::class.java).apply {
                action = StopWorkReceiver.ACTION_STOP_WORK
            }
            val stopPendingIntent = PendingIntent.getBroadcast(
                appContext,
                AUTO_PAIRING_STOP_REQ_CODE,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(appContext, AUTO_PAIRING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_adb)
                .setContentTitle("Auto-pairing via Accessibility")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(mainActivityPendingIntent(appContext, AUTO_PAIRING_NOTIFICATION_ID))
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setProgress(0, 0, true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Stop",
                    stopPendingIntent
                )
                .build()

            nm.notify(AUTO_PAIRING_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Failed posting auto-pairing notification: ${err.message}")
        }
    }

    fun cancelAutoPairingNotification(context: Context) {
        runCatching {
            context.applicationContext.getSystemService(NotificationManager::class.java)
                ?.cancel(AUTO_PAIRING_NOTIFICATION_ID)
        }
    }

    fun showProgressNotification(context: Context, title: String, text: String) {
        val appContext = context.applicationContext
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return

        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(
                nm = nm,
                channelId = PROGRESS_CHANNEL_ID,
                name = "ADB Background Work",
                importance = NotificationManager.IMPORTANCE_LOW,
                description = "Shows ongoing status when background ADB automation is running, with a Stop button."
            )

            val stopIntent = Intent(appContext, StopWorkReceiver::class.java).apply {
                action = StopWorkReceiver.ACTION_STOP_WORK
            }
            val stopPendingIntent = PendingIntent.getBroadcast(
                appContext,
                PROGRESS_STOP_REQ_CODE,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(appContext, PROGRESS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_adb)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(mainActivityPendingIntent(appContext, PROGRESS_NOTIFICATION_ID))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(0, 0, true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Stop",
                    stopPendingIntent
                )
                .build()

            nm.notify(PROGRESS_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Failed posting background progress notification: ${err.message}")
        }
    }

    fun cancelProgressNotification(context: Context) {
        runCatching {
            context.applicationContext.getSystemService(NotificationManager::class.java)
                ?.cancel(PROGRESS_NOTIFICATION_ID)
        }
    }

    fun postStatusNotification(context: Context, title: String, text: String) {
        val appContext = context.applicationContext
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return

        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(
                nm = nm,
                channelId = STATUS_CHANNEL_ID,
                name = "ADB TCP/IP 5555 Status",
                importance = NotificationManager.IMPORTANCE_DEFAULT,
                description = "Notifies when ADB TCP/IP port 5555 or auto-pairing finishes."
            )

            val notification = NotificationCompat.Builder(appContext, STATUS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_adb)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(mainActivityPendingIntent(appContext, STATUS_NOTIFICATION_ID))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()

            nm.notify(STATUS_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Failed posting status notification: ${err.message}")
        }
    }

    fun notifyTcpipDoneIfUiClosed(context: Context, alreadyOpen: Boolean = false) {
        val appContext = context.applicationContext
        if (!AppPrefs.isNotifyWhenDoneEnabled(appContext)) return
        if (AutoTcpipApp.isUiOpen) return

        val ip = WifiNetworkHelper.getLocalWifiIpv4(appContext)
        val endpoint = if (ip != null) {
            "$ip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
        } else {
            "port ${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
        }
        val contentText = if (alreadyOpen) {
            "ADB TCP/IP is already active on $endpoint."
        } else {
            "ADB is now listening on $endpoint."
        }
        postStatusNotification(appContext, "ADB TCP/IP 5555 ready", contentText)
    }

    fun postSelfUpdateNotification(context: Context, title: String, text: String) {
        val appContext = context.applicationContext
        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(INSTALLER_PROGRESS_NOTIFICATION_ID)

            if (!AdbConnectionManager.hasNotificationPermission(appContext)) return

            ensureChannel(
                nm = nm,
                channelId = INSTALLER_RESULT_CHANNEL_ID,
                name = "ADB Package Installer Results",
                importance = NotificationManager.IMPORTANCE_DEFAULT,
                description = "Notifies when background package installation or self-update succeeds or fails."
            )

            val contentPi = mainActivityPendingIntent(appContext, SELF_UPDATE_NOTIFICATION_ID)
            val actionPi = mainActivityPendingIntent(appContext, SELF_UPDATE_NOTIFICATION_ID + 10_000)

            val notification = NotificationCompat.Builder(appContext, INSTALLER_RESULT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_adb)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(contentPi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .addAction(android.R.drawable.ic_media_play, "Open", actionPi)
                .build()

            nm.notify(SELF_UPDATE_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Failed posting self-update notification: ${err.message}")
        }
    }

    fun postInstallResult(
        context: Context,
        title: String,
        text: String,
        launchPackageName: String? = null
    ) {
        val appContext = context.applicationContext
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return

        ensureChannel(
            nm = nm,
            channelId = INSTALLER_RESULT_CHANNEL_ID,
            name = "ADB Package Installer Results",
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            description = "Notifies when background package installation succeeds or fails."
        )

        val notifId = RESULT_NOTIFICATION_ID_BASE +
            ((nextResultNotificationId.getAndIncrement() and Int.MAX_VALUE) % RESULT_NOTIFICATION_ID_SPAN)
        val launchIntent = launchPackageName?.takeIf { it.isNotBlank() }?.let { pkg ->
            appContext.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val tapIntent = launchIntent ?: Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appContext, INSTALLER_RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        if (launchIntent != null) {
            val openPendingIntent = PendingIntent.getActivity(
                appContext,
                notifId + 10_000,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_play, "Open", openPendingIntent)
        }

        nm.notify(notifId, builder.build())
    }

    fun postInstallOutcome(
        context: Context,
        isSuccess: Boolean,
        isUpdate: Boolean,
        packageName: String?,
        fallbackLabel: String,
        previousSnapshot: InstalledPackageSnapshot?,
        targetVersionName: String?,
        targetVersionCode: Long?,
        usedFallbackSession: Boolean,
        setPlayStoreInstaller: Boolean,
        failureMessage: String,
        defaultSuccessDetail: String? = null,
        installedAfterSnapshot: InstalledPackageSnapshot? = null
    ) {
        val appContext = context.applicationContext
        val titleLabel = if (isSuccess) {
            AdbPackageInstaller.resolveInstalledAppLabel(appContext, packageName)
                ?: fallbackLabel.takeIf { it.isNotBlank() }
                ?: packageName
                ?: "Package"
        } else {
            fallbackLabel.ifBlank { packageName ?: "Package" }
        }

        val title = when {
            isSuccess && isUpdate -> "Updated $titleLabel"
            isSuccess -> "Installed $titleLabel"
            isUpdate -> "Update failed: $titleLabel"
            else -> "Install failed: $titleLabel"
        }

        val detail = if (isSuccess) {
            val installedAfter = installedAfterSnapshot ?: AdbPackageInstaller.getInstalledPackageSnapshot(appContext, packageName)
            val versionText = AdbPackageInstaller.formatVersionTransition(
                previous = previousSnapshot,
                newVersionName = installedAfter?.versionName ?: targetVersionName,
                newVersionCode = installedAfter?.versionCode ?: targetVersionCode
            )
            buildString {
                if (!packageName.isNullOrBlank() && !titleLabel.equals(packageName, ignoreCase = true)) {
                    append(packageName)
                }
                if (!versionText.isNullOrBlank()) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append(versionText)
                }
                if (usedFallbackSession) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append("Android PackageInstaller")
                } else if (setPlayStoreInstaller) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append("Play Store")
                }
                if (isEmpty()) {
                    append(
                        defaultSuccessDetail
                            ?: if (isUpdate) "Updated successfully" else "Installed successfully"
                    )
                }
            }
        } else {
            failureMessage
        }

        postInstallResult(
            context = appContext,
            title = title,
            text = detail,
            launchPackageName = if (isSuccess) packageName else null
        )
    }
}
