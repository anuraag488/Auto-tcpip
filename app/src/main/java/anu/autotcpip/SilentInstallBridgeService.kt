package anu.autotcpip

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.os.BundleCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exported bound Messenger service for silent background package installations from
 * third-party updaters (such as Obtainium) without Background Activity Launch (BAL),
 * SYSTEM_ALERT_WINDOW, or background foreground-service start restrictions.
 *
 * Caller identity is cryptographically verified via Message.sendingUid.
 */
class SilentInstallBridgeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installMutex = Mutex()
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        AdbLogStore.installCrashHandler(applicationContext)
        messenger = Messenger(IncomingHandler(Looper.getMainLooper()))
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != ACTION_BIND_SILENT_INSTALLER) {
            Log.w(TAG, "Rejected bind with unexpected action: ${intent?.action}")
            return null
        }
        return messenger.binder
    }

    private inner class IncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            val sendingUid = msg.sendingUid
            val replyTo = msg.replyTo
            val callerPackages = resolvePackagesForUid(sendingUid)
            val callerLabel = callerPackages.firstOrNull() ?: "uid:$sendingUid"

            // Copy data immediately because Message instances are recycled after handleMessage returns
            val dataCopy = msg.data?.let { Bundle(it) } ?: Bundle()

            when (msg.what) {
                MSG_PING -> {
                    val requestId = dataCopy.getString(KEY_REQUEST_ID).orEmpty()
                    serviceScope.launch {
                        val enabled = AdbConnectionManager.isInstallerIpcBridgeEnabled(applicationContext)
                        val callerAllowed = AdbConnectionManager.isIpcBridgeCallerAllowed(
                            context = applicationContext,
                            callerPackages = callerPackages
                        )
                        val portOpen = AdbConnectionManager.isTcpipPortOpen(
                            context = applicationContext,
                            port = AdbConnectionManager.DEFAULT_TCPIP_PORT
                        )
                        val paired = AdbConnectionManager.isPaired(applicationContext)

                        val replyBundle = Bundle().apply {
                            putString(KEY_REQUEST_ID, requestId)
                            putInt(KEY_PROTOCOL_VERSION, PROTOCOL_VERSION)
                            putBoolean(KEY_ENABLED, enabled)
                            putBoolean(KEY_CALLER_ALLOWED, callerAllowed)
                            putBoolean(KEY_ADB_PORT_OPEN, portOpen)
                            putBoolean(KEY_ADB_PAIRED, paired)
                            putString(KEY_CALLER_PACKAGE, callerLabel)
                        }
                        sendReply(replyTo, MSG_PONG, replyBundle)
                        AdbLogStore.logDebug(
                            applicationContext,
                            LOG_SOURCE,
                            "PING from $callerLabel",
                            "enabled=$enabled allowed=$callerAllowed port5555=$portOpen paired=$paired"
                        )
                    }
                }

                MSG_INSTALL -> {
                    dataCopy.classLoader = Uri::class.java.classLoader
                    val requestId = dataCopy.getString(KEY_REQUEST_ID).orEmpty()
                    val uris = extractUris(dataCopy)
                    val showNotifications = if (dataCopy.containsKey(KEY_SHOW_NOTIFICATIONS)) {
                        dataCopy.getBoolean(KEY_SHOW_NOTIFICATIONS)
                    } else {
                        AdbConnectionManager.isInstallerSkipUiShowNotifications(applicationContext)
                    }
                    val allowFallback = if (dataCopy.containsKey(KEY_ALLOW_SESSION_FALLBACK)) {
                        dataCopy.getBoolean(KEY_ALLOW_SESSION_FALLBACK)
                    } else {
                        AdbConnectionManager.isInstallerSessionFallbackEnabled(applicationContext)
                    }

                    serviceScope.launch {
                        handleInstallRequest(
                            requestId = requestId,
                            callerPackages = callerPackages,
                            callerLabel = callerLabel,
                            uris = uris,
                            showNotifications = showNotifications,
                            allowFallback = allowFallback,
                            replyTo = replyTo
                        )
                    }
                }

                else -> {
                    Log.w(TAG, "Unknown IPC message what=${msg.what} from $callerLabel")
                }
            }
        }
    }

    private fun resolvePackagesForUid(uid: Int): List<String> {
        if (uid < 0) return emptyList()
        return runCatching {
            packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun extractUris(bundle: Bundle): List<Uri> {
        val result = ArrayList<Uri>()
        BundleCompat.getParcelable(bundle, KEY_URI, Uri::class.java)?.let { result.add(it) }
        BundleCompat.getParcelableArrayList(bundle, KEY_URIS, Uri::class.java)?.let { result.addAll(it) }
        bundle.getStringArrayList(KEY_URI_STRINGS)?.forEach { raw ->
            if (raw.isNotBlank()) {
                runCatching { Uri.parse(raw) }.getOrNull()?.let { result.add(it) }
            }
        }
        return result.distinct()
    }

    private suspend fun handleInstallRequest(
        requestId: String,
        callerPackages: List<String>,
        callerLabel: String,
        uris: List<Uri>,
        showNotifications: Boolean,
        allowFallback: Boolean,
        replyTo: Messenger?
    ) {
        if (!AdbConnectionManager.isInstallerIpcBridgeEnabled(applicationContext)) {
            val msg = "Background IPC bridge is disabled in Auto TCP/IP 5555 → Package Installer Settings."
            AdbLogStore.logError(applicationContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_NOT_ALLOWED)
            sendInstallResult(replyTo, requestId, false, STATUS_NOT_ALLOWED, null, msg)
            return
        }

        if (uris.isEmpty()) {
            val msg = "No package URIs supplied in IPC install request."
            AdbLogStore.logError(applicationContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_ERROR)
            sendInstallResult(replyTo, requestId, false, STATUS_ERROR, null, msg)
            return
        }

        val callerDirectlyAllowed = AdbConnectionManager.isIpcBridgeCallerAllowed(
            context = applicationContext,
            callerPackages = callerPackages,
            targetPackageName = null
        )

        if (!callerDirectlyAllowed) {
            val peekedPkg = runCatching {
                AdbPackageInstaller.peekPackageName(applicationContext, uris)
            }.getOrNull()
            val allowedByTarget = AdbConnectionManager.isIpcBridgeCallerAllowed(
                context = applicationContext,
                callerPackages = callerPackages,
                targetPackageName = peekedPkg
            )
            if (!allowedByTarget) {
                val msg = "Caller '$callerLabel' is not allowed by Skip UI selected-packages policy."
                AdbLogStore.logError(applicationContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_NOT_ALLOWED)
                sendInstallResult(replyTo, requestId, false, STATUS_NOT_ALLOWED, peekedPkg, msg)
                return
            }
        }

        installMutex.withLock {
            var prepared: PreparedPackageBundle? = null
            try {
                AdbPackageInstaller.cleanupStaleTempDirs(applicationContext)
                sendInstallProgress(replyTo, requestId, 1, "Inspecting ${uris.size} file(s)...")

                prepared = AdbPackageInstaller.prepareFromUris(
                    context = applicationContext,
                    uris = uris,
                    onLog = { Log.d(TAG, "[$callerLabel] $it") }
                )

                val existingBefore = AdbPackageInstaller.getInstalledPackageSnapshot(
                    applicationContext,
                    prepared.packageName
                )
                val isUpdate = existingBefore != null
                val preLabel = prepared.appLabel
                    ?: AdbPackageInstaller.resolveInstalledAppLabel(applicationContext, prepared.packageName)
                    ?: prepared.packageName
                    ?: prepared.displayTitle

                AdbLogStore.logInfo(
                    applicationContext,
                    LOG_SOURCE,
                    "INSTALL ${prepared.packageName ?: preLabel} (caller=$callerLabel)",
                    "Prepared ${prepared.filteredApks.size} APK(s), format=${prepared.formatSummary}",
                    exitCode = 0
                )

                val options = InstallOptions(
                    setPlayStoreInstaller = AdbConnectionManager.isInstallerUsePlayStore(applicationContext),
                    allowDowngrade = AdbConnectionManager.isInstallerAllowDowngrade(applicationContext),
                    allowTestOnly = AdbConnectionManager.isInstallerAllowTest(applicationContext),
                    grantRuntimePermissions = AdbConnectionManager.isInstallerGrantPerms(applicationContext),
                    bypassLowTargetSdk = AdbConnectionManager.isInstallerBypassLowSdk(applicationContext),
                    installAllSplits = false
                )

                var result = AdbPackageInstaller.installBundle(
                    context = applicationContext,
                    bundle = prepared,
                    options = options,
                    onProgress = { pct, step ->
                        sendInstallProgress(replyTo, requestId, pct, step)
                    },
                    onLog = { Log.d(TAG, "[$callerLabel] $it") }
                )

                if (!result.success && result.adbUnavailable && allowFallback) {
                    if (packageManager.canRequestPackageInstalls()) {
                        sendInstallProgress(replyTo, requestId, 5, "ADB unavailable; falling back to Android PackageInstaller...")
                        result = SessionPackageInstaller.installBundle(
                            context = applicationContext,
                            bundle = prepared,
                            options = options,
                            onProgress = { pct, step ->
                                sendInstallProgress(replyTo, requestId, pct, step)
                            },
                            onLog = { Log.d(TAG, "[$callerLabel] $it") },
                            onUserConfirmation = null,
                            existingSnapshot = existingBefore,
                            showResultNotification = showNotifications
                        )
                    }
                }

                val pkgName = result.packageName ?: prepared.packageName
                val statusCode = when {
                    result.success && result.awaitingUserConfirmation -> STATUS_PENDING_USER_ACTION
                    result.success -> STATUS_SUCCESS
                    result.adbUnavailable -> STATUS_ADB_UNAVAILABLE
                    else -> STATUS_ERROR
                }

                sendInstallResult(
                    replyTo = replyTo,
                    requestId = requestId,
                    success = result.success && !result.awaitingUserConfirmation,
                    statusCode = statusCode,
                    packageName = pkgName,
                    message = result.message,
                    usedFallback = result.usedFallbackSession,
                    awaitingUserAction = result.awaitingUserConfirmation,
                    selfUpdateDetached = result.selfUpdateDetached
                )

                if (showNotifications && !result.awaitingUserConfirmation && !result.selfUpdateDetached) {
                    postBridgeResultNotification(
                        isSuccess = result.success,
                        isUpdate = isUpdate,
                        pkgName = pkgName,
                        fallbackLabel = preLabel,
                        existingBefore = existingBefore,
                        prepared = prepared,
                        result = result,
                        options = options
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "IPC install failed for $callerLabel", e)
                val errText = e.message ?: e.javaClass.simpleName
                AdbLogStore.logError(applicationContext, LOG_SOURCE, "INSTALL from $callerLabel", errText, exitCode = STATUS_ERROR)
                sendInstallResult(replyTo, requestId, false, STATUS_ERROR, prepared?.packageName, errText)
            } finally {
                prepared?.cleanup()
            }
        }
    }

    private fun postBridgeResultNotification(
        isSuccess: Boolean,
        isUpdate: Boolean,
        pkgName: String?,
        fallbackLabel: String,
        existingBefore: InstalledPackageSnapshot?,
        prepared: PreparedPackageBundle,
        result: InstallResult,
        options: InstallOptions
    ) {
        if (!AdbConnectionManager.hasNotificationPermission(applicationContext)) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                AdbConnectionManager.INSTALLER_RESULT_CHANNEL_ID,
                "ADB Package Installer Results",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )

        val titleLabel = if (isSuccess) {
            AdbPackageInstaller.resolveInstalledAppLabel(applicationContext, pkgName)
                ?: prepared.appLabel?.takeIf { it.isNotBlank() }
                ?: fallbackLabel
        } else {
            fallbackLabel
        }

        val title = when {
            isSuccess && isUpdate -> "Updated $titleLabel"
            isSuccess -> "Installed $titleLabel"
            isUpdate -> "Update failed: $titleLabel"
            else -> "Install failed: $titleLabel"
        }

        val detail = if (isSuccess) {
            val after = AdbPackageInstaller.getInstalledPackageSnapshot(applicationContext, pkgName)
            val versionText = AdbPackageInstaller.formatVersionTransition(
                previous = existingBefore,
                newVersionName = after?.versionName ?: prepared.versionName,
                newVersionCode = after?.versionCode ?: prepared.versionCode
            )
            buildString {
                if (!pkgName.isNullOrBlank() && !titleLabel.equals(pkgName, ignoreCase = true)) {
                    append(pkgName)
                }
                if (!versionText.isNullOrBlank()) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append(versionText)
                }
                if (result.usedFallbackSession) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append("Android PackageInstaller")
                } else if (options.setPlayStoreInstaller) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append("Play Store")
                }
                if (isEmpty()) {
                    append(if (isUpdate) "Updated via background bridge" else "Installed via background bridge")
                }
            }
        } else {
            result.message
        }

        val notifId = nextBridgeNotifId.getAndIncrement()
        val launchIntent = if (isSuccess && !pkgName.isNullOrBlank()) {
            packageManager.getLaunchIntentForPackage(pkgName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            null
        }
        val tapIntent = launchIntent ?: Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, AdbConnectionManager.INSTALLER_RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        if (launchIntent != null) {
            val openPi = PendingIntent.getActivity(
                this,
                notifId + 10_000,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_play, "Open", openPi)
        }

        nm.notify(notifId, builder.build())
    }

    private fun sendInstallProgress(replyTo: Messenger?, requestId: String, percent: Int, step: String) {
        if (replyTo == null) return
        val b = Bundle().apply {
            putString(KEY_REQUEST_ID, requestId)
            putInt(KEY_PROGRESS, percent.coerceIn(0, 100))
            putString(KEY_STEP, step)
        }
        sendReply(replyTo, MSG_INSTALL_PROGRESS, b)
    }

    private fun sendInstallResult(
        replyTo: Messenger?,
        requestId: String,
        success: Boolean,
        statusCode: Int,
        packageName: String?,
        message: String,
        usedFallback: Boolean = false,
        awaitingUserAction: Boolean = false,
        selfUpdateDetached: Boolean = false
    ) {
        if (replyTo == null) return
        val b = Bundle().apply {
            putString(KEY_REQUEST_ID, requestId)
            putBoolean(KEY_SUCCESS, success)
            putInt(KEY_STATUS_CODE, statusCode)
            if (!packageName.isNullOrBlank()) putString(KEY_PACKAGE_NAME, packageName)
            putString(KEY_MESSAGE, message)
            putBoolean(KEY_USED_FALLBACK, usedFallback)
            putBoolean(KEY_AWAITING_USER_ACTION, awaitingUserAction)
            putBoolean(KEY_SELF_UPDATE_DETACHED, selfUpdateDetached)
        }
        sendReply(replyTo, MSG_INSTALL_RESULT, b)
    }

    private fun sendReply(replyTo: Messenger?, what: Int, data: Bundle) {
        if (replyTo == null) return
        runCatching {
            val msg = Message.obtain(null, what).apply {
                this.data = data
            }
            replyTo.send(msg)
        }.onFailure { err ->
            Log.w(TAG, "Failed sending IPC reply what=$what: ${err.message}")
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SilentInstallBridgeSvc"
        private const val LOG_SOURCE = "IPCBridge"

        const val ACTION_BIND_SILENT_INSTALLER = "anu.autotcpip.action.BIND_SILENT_INSTALLER"
        const val PROTOCOL_VERSION = 1

        // Client -> Service message codes
        const val MSG_PING = 1
        const val MSG_INSTALL = 10

        // Service -> Client message codes
        const val MSG_PONG = 2
        const val MSG_INSTALL_PROGRESS = 11
        const val MSG_INSTALL_RESULT = 12

        // Result status codes
        const val STATUS_SUCCESS = 0
        const val STATUS_ERROR = 1
        const val STATUS_PENDING_USER_ACTION = 2
        const val STATUS_NOT_ALLOWED = 3
        const val STATUS_ADB_UNAVAILABLE = 4

        // Bundle keys
        const val KEY_REQUEST_ID = "request_id"
        const val KEY_PROTOCOL_VERSION = "protocol_version"
        const val KEY_ENABLED = "enabled"
        const val KEY_CALLER_ALLOWED = "caller_allowed"
        const val KEY_ADB_PORT_OPEN = "adb_port_open"
        const val KEY_ADB_PAIRED = "adb_paired"
        const val KEY_CALLER_PACKAGE = "caller_package"

        const val KEY_URI = "uri"
        const val KEY_URIS = "uris"
        const val KEY_URI_STRINGS = "uri_strings"
        const val KEY_SHOW_NOTIFICATIONS = "show_notifications"
        const val KEY_ALLOW_SESSION_FALLBACK = "allow_session_fallback"

        const val KEY_PROGRESS = "progress"
        const val KEY_STEP = "step"
        const val KEY_SUCCESS = "success"
        const val KEY_STATUS_CODE = "status_code"
        const val KEY_PACKAGE_NAME = "package_name"
        const val KEY_MESSAGE = "message"
        const val KEY_USED_FALLBACK = "used_fallback"
        const val KEY_AWAITING_USER_ACTION = "awaiting_user_action"
        const val KEY_SELF_UPDATE_DETACHED = "self_update_detached"

        private val nextBridgeNotifId = AtomicInteger(3800)
    }
}
