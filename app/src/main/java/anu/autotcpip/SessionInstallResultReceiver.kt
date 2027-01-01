package anu.autotcpip

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SessionInstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_INSTALL_RESULT) return

        val appContext = context.applicationContext
        val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val extraPkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        val confirmIntent = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)

        Log.i(TAG, "PackageInstaller callback: token=$token status=$status pkg=$extraPkg msg=$rawMessage")

        val meta = SessionPackageInstaller.getSessionMeta(appContext, token)
        val resolvedPkg = extraPkg?.takeIf { it.isNotBlank() } ?: meta?.packageName
        val isUpdate = meta?.isUpdate == true

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            AdbLogStore.logInfo(appContext, "Installer", "PackageInstaller ($resolvedPkg)", "Awaiting user confirmation (STATUS_PENDING_USER_ACTION).", exitCode = 0)
            if (confirmIntent == null) {
                SessionPackageInstaller.deliverFinalResult(
                    context = appContext,
                    token = token,
                    result = InstallResult(
                        success = false,
                        packageName = resolvedPkg,
                        message = "System requested user confirmation but did not provide a confirmation intent.",
                        usedFallbackSession = true
                    )
                )
                return
            }

            // If interactive UI is waiting, let the Activity launch the confirmation dialog directly
            if (SessionPackageInstaller.dispatchUserConfirmation(token, confirmIntent)) {
                return
            }

            // Headless / Skip-UI background flow: post a high-priority tap-to-confirm notification
            // and finish the short foreground service cleanly while keeping metadata for the final broadcast
            val confirmNotifId = meta?.confirmNotificationId ?: nextConfirmNotifId.getAndIncrement()
            postConfirmInstallNotification(
                context = appContext,
                notifId = confirmNotifId,
                displayLabel = meta?.displayLabel ?: resolvedPkg ?: "Package",
                isUpdate = isUpdate,
                confirmIntent = confirmIntent
            )
            SessionPackageInstaller.deliverFinalResult(
                context = appContext,
                token = token,
                result = InstallResult(
                    success = true,
                    packageName = resolvedPkg,
                    message = "Waiting for user confirmation in notification.",
                    awaitingUserConfirmation = true,
                    usedFallbackSession = true
                ),
                keepMetaForLaterCompletion = true
            )
            return
        }

        // Final status arrived (SUCCESS or FAILURE) — run PM/notification work off main thread
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult.finish() }
            }
        }
        val job = receiverScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                val removedMeta = SessionPackageInstaller.removeSessionMeta(appContext, token)
                removedMeta?.confirmNotificationId?.let { id ->
                    runCatching {
                        appContext.getSystemService(NotificationManager::class.java)?.cancel(id)
                    }
                }

                val finalPkg = extraPkg?.takeIf { it.isNotBlank() } ?: removedMeta?.packageName
                val finalIsUpdate = removedMeta?.isUpdate == true
                val prevSnapshot = removedMeta?.takeIf { it.isUpdate }?.let { m ->
                    InstalledPackageSnapshot(
                        versionName = m.previousVersionName,
                        versionCode = m.previousVersionCode ?: 0L
                    )
                }

                val isSuccess = status == PackageInstaller.STATUS_SUCCESS
                val installedAfter = if (isSuccess) {
                    AdbPackageInstaller.getInstalledPackageSnapshot(appContext, finalPkg)
                } else {
                    null
                }
                val newVerName = installedAfter?.versionName ?: removedMeta?.targetVersionName
                val newVerCode = installedAfter?.versionCode ?: removedMeta?.targetVersionCode
                val versionText = if (isSuccess) {
                    AdbPackageInstaller.formatVersionTransition(prevSnapshot, newVerName, newVerCode)
                } else {
                    null
                }

                val message = if (isSuccess) {
                    val actionWord = if (finalIsUpdate) "Updated" else "Installed"
                    if (!versionText.isNullOrBlank()) {
                        "$actionWord successfully ($versionText) via Android PackageInstaller."
                    } else {
                        "$actionWord successfully via Android PackageInstaller."
                    }
                } else {
                    formatFailureMessage(status, rawMessage)
                }

                if (isSuccess) {
                    AdbLogStore.logInfo(appContext, "Installer", "PackageInstaller ($finalPkg)", message, exitCode = 0)
                } else {
                    AdbLogStore.logError(appContext, "Installer", "PackageInstaller ($finalPkg)", message, exitCode = status)
                }
                val deliveredToActiveCaller = SessionPackageInstaller.deliverFinalResult(
                    context = appContext,
                    token = token,
                    result = InstallResult(
                        success = isSuccess,
                        packageName = finalPkg,
                        message = message,
                        usedFallbackSession = true
                    )
                )

                // If no Activity/Service is still awaiting this token (e.g., user confirmed via notification later),
                // post the final result notification directly from the receiver.
                if (!deliveredToActiveCaller && removedMeta != null && removedMeta.showResultNotification) {
                    AppNotifications.postInstallOutcome(
                        context = appContext,
                        isSuccess = isSuccess,
                        isUpdate = finalIsUpdate,
                        packageName = finalPkg,
                        fallbackLabel = removedMeta.displayLabel,
                        previousSnapshot = prevSnapshot,
                        targetVersionName = removedMeta.targetVersionName,
                        targetVersionCode = removedMeta.targetVersionCode,
                        usedFallbackSession = true,
                        setPlayStoreInstaller = false,
                        failureMessage = message,
                        installedAfterSnapshot = installedAfter
                    )
                }
                }
            } finally {
                finishOnce()
            }
        }
        job.invokeOnCompletion { finishOnce() }
    }

    private fun formatFailureMessage(status: Int, rawMessage: String): String {
        val label = when (status) {
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation cancelled by user"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked by system or policy"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Conflicts with an existing package (signature mismatch or downgrade)"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Package is incompatible with this device"
            PackageInstaller.STATUS_FAILURE_INVALID -> "Invalid APK or split bundle"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Insufficient storage space"
            PackageInstaller.STATUS_FAILURE_TIMEOUT -> "Installation timed out"
            else -> "Installation failed (code $status)"
        }
        return if (rawMessage.isNotBlank()) "$label: $rawMessage" else label
    }

    private fun postConfirmInstallNotification(
        context: Context,
        notifId: Int,
        displayLabel: String,
        isUpdate: Boolean,
        confirmIntent: Intent
    ) {
        if (!AdbConnectionManager.hasNotificationPermission(context)) return
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            AppNotifications.ensureChannel(
                nm = nm,
                channelId = CONFIRM_CHANNEL_ID,
                name = "Package Installer Confirmations",
                importance = NotificationManager.IMPORTANCE_HIGH,
                description = "Prompts to confirm package installation when ADB is unavailable."
            )

            val launchConfirm = Intent(confirmIntent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                context,
                notifId,
                launchConfirm,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = if (isUpdate) "Confirm update: $displayLabel" else "Confirm install: $displayLabel"
            val shortText = if (isUpdate) {
                "ADB unavailable. Tap to confirm updating via Android PackageInstaller."
            } else {
                "ADB unavailable. Tap to confirm installation via Android PackageInstaller."
            }
            val bigText = if (isUpdate) {
                "ADB unavailable. Tap to confirm updating $displayLabel via Android PackageInstaller."
            } else {
                "ADB unavailable. Tap to confirm installing $displayLabel via Android PackageInstaller."
            }
            val actionText = if (isUpdate) "Update" else "Install"

            val notification = NotificationCompat.Builder(context, CONFIRM_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_adb)
                .setContentTitle(title)
                .setContentText(shortText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(android.R.drawable.ic_input_add, actionText, pi)
                .build()

            nm.notify(notifId, notification)
        }.onFailure { err ->
            Log.w(TAG, "Failed posting confirm notification: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "SessionInstallReceiver"
        private const val CONFIRM_CHANNEL_ID = "adb_pkg_install_confirm_channel"

        const val ACTION_INSTALL_RESULT = "anu.autotcpip.action.SESSION_INSTALL_RESULT"
        const val EXTRA_TOKEN = "extra_session_token"

        private val nextConfirmNotifId = AtomicInteger(3500)
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
