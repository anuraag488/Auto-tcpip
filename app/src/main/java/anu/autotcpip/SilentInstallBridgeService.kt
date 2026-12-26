package anu.autotcpip

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import androidx.core.os.BundleCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Exported bound Messenger service for silent background package installations from
 * third-party updaters (such as Obtainium) without Background Activity Launch (BAL),
 * SYSTEM_ALERT_WINDOW, or background foreground-service start restrictions.
 *
 * The IncomingHandler and install pipeline are static/process-scoped and capture only
 * applicationContext, so unbinding never cancels an in-flight install and never leaks
 * a destroyed Service instance. Caller identity is verified via Message.sendingUid.
 */
class SilentInstallBridgeService : Service() {

    private var messenger: Messenger? = null

    override fun onCreate() {
        super.onCreate()
        val appContext = applicationContext
        AdbLogStore.installCrashHandler(appContext)
        messenger = Messenger(StaticIncomingHandler(appContext, Looper.getMainLooper()))
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != ACTION_BIND_SILENT_INSTALLER) {
            Log.w(TAG, "Rejected bind with unexpected action: ${intent?.action}")
            return null
        }
        return messenger?.binder
    }

    override fun onDestroy() {
        messenger = null
        super.onDestroy()
    }

    private class StaticIncomingHandler(
        private val appContext: Context,
        looper: Looper
    ) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            val sendingUid = msg.sendingUid
            val replyTo = msg.replyTo
            val callerPackages = resolvePackagesForUid(appContext, sendingUid)
            val callerLabel = callerPackages.firstOrNull() ?: "uid:$sendingUid"

            val dataCopy = msg.data?.let { Bundle(it) } ?: Bundle()

            when (msg.what) {
                MSG_PING -> {
                    val requestId = dataCopy.getString(KEY_REQUEST_ID).orEmpty()
                    val targetPkg = dataCopy.getString(KEY_TARGET_PACKAGE)?.takeIf { it.isNotBlank() }
                    bridgeScope.launch {
                        handlePingRequest(
                            appContext = appContext,
                            requestId = requestId,
                            callerPackages = callerPackages,
                            callerLabel = callerLabel,
                            targetPkg = targetPkg,
                            replyTo = replyTo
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
                        AdbConnectionManager.isInstallerSkipUiShowNotifications(appContext)
                    }
                    val allowFallback = if (dataCopy.containsKey(KEY_ALLOW_SESSION_FALLBACK)) {
                        dataCopy.getBoolean(KEY_ALLOW_SESSION_FALLBACK)
                    } else {
                        AdbConnectionManager.isInstallerSessionFallbackEnabled(appContext)
                    }
                    val reportProgress = dataCopy.getBoolean(KEY_REPORT_PROGRESS, false)

                    bridgeScope.launch {
                        handleInstallRequest(
                            appContext = appContext,
                            requestId = requestId,
                            callerPackages = callerPackages,
                            callerLabel = callerLabel,
                            uris = uris,
                            showNotifications = showNotifications,
                            allowFallback = allowFallback,
                            reportProgress = reportProgress,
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

    companion object {
        private const val TAG = "SilentInstallBridgeSvc"
        private const val LOG_SOURCE = "IPCBridge"

        private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val installMutex = Mutex()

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
        const val KEY_TARGET_PACKAGE = "target_package"
        const val KEY_PROTOCOL_VERSION = "protocol_version"
        const val KEY_ENABLED = "enabled"
        const val KEY_CALLER_ALLOWED = "caller_allowed"
        const val KEY_ALLOWLIST_RESTRICTED = "allowlist_restricted"
        const val KEY_ADB_PORT_OPEN = "adb_port_open"
        const val KEY_ADB_PAIRED = "adb_paired"
        const val KEY_CALLER_PACKAGE = "caller_package"

        const val KEY_URI = "uri"
        const val KEY_URIS = "uris"
        const val KEY_URI_STRINGS = "uri_strings"
        const val KEY_SHOW_NOTIFICATIONS = "show_notifications"
        const val KEY_ALLOW_SESSION_FALLBACK = "allow_session_fallback"
        const val KEY_REPORT_PROGRESS = "report_progress"

        const val KEY_PROGRESS = "progress"
        const val KEY_STEP = "step"
        const val KEY_SUCCESS = "success"
        const val KEY_STATUS_CODE = "status_code"
        const val KEY_PACKAGE_NAME = "package_name"
        const val KEY_MESSAGE = "message"
        const val KEY_USED_FALLBACK = "used_fallback"
        const val KEY_AWAITING_USER_ACTION = "awaiting_user_action"
        const val KEY_SELF_UPDATE_DETACHED = "self_update_detached"

        private fun resolvePackagesForUid(appContext: Context, uid: Int): List<String> {
            if (uid < 0) return emptyList()
            return runCatching {
                appContext.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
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

        private suspend fun handlePingRequest(
            appContext: Context,
            requestId: String,
            callerPackages: List<String>,
            callerLabel: String,
            targetPkg: String?,
            replyTo: Messenger?
        ) {
            val enabled = AdbConnectionManager.isInstallerIpcBridgeEnabled(appContext)
            val callerAllowed = AdbConnectionManager.isIpcBridgeCallerAllowed(
                context = appContext,
                callerPackages = callerPackages,
                targetPackageName = targetPkg
            )
            val restricted = AdbConnectionManager.isInstallerSkipUi(appContext) &&
                !AdbConnectionManager.isInstallerSkipUiAllPackages(appContext)
            val portOpen = AdbConnectionManager.isTcpipPortOpen(
                context = appContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT
            )
            val paired = AdbConnectionManager.isPaired(appContext)

            val replyBundle = Bundle().apply {
                putString(KEY_REQUEST_ID, requestId)
                putInt(KEY_PROTOCOL_VERSION, PROTOCOL_VERSION)
                putBoolean(KEY_ENABLED, enabled)
                putBoolean(KEY_CALLER_ALLOWED, callerAllowed)
                putBoolean(KEY_ADB_PORT_OPEN, portOpen)
                putBoolean(KEY_ADB_PAIRED, paired)
                putString(KEY_CALLER_PACKAGE, callerLabel)
                putBoolean(KEY_ALLOWLIST_RESTRICTED, restricted)
            }
            sendReply(replyTo, MSG_PONG, replyBundle)
            AdbLogStore.logDebug(
                appContext,
                LOG_SOURCE,
                "PING from $callerLabel${targetPkg?.let { " (target=$it)" }.orEmpty()}",
                "enabled=$enabled allowed=$callerAllowed port5555=$portOpen paired=$paired"
            )
        }

        private suspend fun handleInstallRequest(
            appContext: Context,
            requestId: String,
            callerPackages: List<String>,
            callerLabel: String,
            uris: List<Uri>,
            showNotifications: Boolean,
            allowFallback: Boolean,
            reportProgress: Boolean,
            replyTo: Messenger?
        ) {
            if (!AdbConnectionManager.isInstallerIpcBridgeEnabled(appContext)) {
                val msg = "Background IPC bridge is disabled in Auto TCP/IP 5555 → Package Installer Settings."
                AdbLogStore.logError(appContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_NOT_ALLOWED)
                sendInstallResult(replyTo, requestId, false, STATUS_NOT_ALLOWED, null, msg)
                return
            }

            if (uris.isEmpty()) {
                val msg = "No package URIs supplied in IPC install request."
                AdbLogStore.logError(appContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_ERROR)
                sendInstallResult(replyTo, requestId, false, STATUS_ERROR, null, msg)
                return
            }

            val callerDirectlyAllowed = AdbConnectionManager.isIpcBridgeCallerAllowed(
                context = appContext,
                callerPackages = callerPackages,
                targetPackageName = null
            )

            if (!callerDirectlyAllowed) {
                val peekedPkg = runCatching {
                    AdbPackageInstaller.peekPackageName(appContext, uris)
                }.getOrNull()
                val allowedByTarget = AdbConnectionManager.isIpcBridgeCallerAllowed(
                    context = appContext,
                    callerPackages = callerPackages,
                    targetPackageName = peekedPkg
                )
                if (!allowedByTarget) {
                    val msg = "Caller '$callerLabel' is not allowed by Skip UI selected-packages policy."
                    AdbLogStore.logError(appContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_NOT_ALLOWED)
                    sendInstallResult(replyTo, requestId, false, STATUS_NOT_ALLOWED, peekedPkg, msg)
                    return
                }
            }

            installMutex.withLock {
                var prepared: PreparedPackageBundle? = null
                try {
                    AdbPackageInstaller.cleanupStaleTempDirs(appContext)
                    if (reportProgress) sendInstallProgress(replyTo, requestId, 1, "Inspecting ${uris.size} file(s)...")

                    prepared = AdbPackageInstaller.prepareFromUris(
                        context = appContext,
                        uris = uris,
                        onLog = { Log.d(TAG, "[$callerLabel] $it") }
                    )

                    val existingBefore = AdbPackageInstaller.getInstalledPackageSnapshot(
                        appContext,
                        prepared.packageName
                    )
                    val isUpdate = existingBefore != null
                    val preLabel = prepared.appLabel
                        ?: AdbPackageInstaller.resolveInstalledAppLabel(appContext, prepared.packageName)
                        ?: prepared.packageName
                        ?: prepared.displayTitle

                    AdbLogStore.logInfo(
                        appContext,
                        LOG_SOURCE,
                        "INSTALL ${prepared.packageName ?: preLabel} (caller=$callerLabel)",
                        "Prepared ${prepared.filteredApks.size} APK(s), format=${prepared.formatLabel}",
                        exitCode = 0
                    )

                    val options = AdbConnectionManager.getDefaultInstallOptions(appContext)

                    var result = AdbPackageInstaller.installBundle(
                        context = appContext,
                        bundle = prepared,
                        options = options,
                        onProgress = { pct, step ->
                            if (reportProgress) sendInstallProgress(replyTo, requestId, pct, step)
                        },
                        onLog = { Log.d(TAG, "[$callerLabel] $it") },
                        isBackgroundInstall = true
                    )

                    if (!result.success && result.adbUnavailable && allowFallback) {
                        if (appContext.packageManager.canRequestPackageInstalls()) {
                            if (reportProgress) {
                                sendInstallProgress(replyTo, requestId, 5, "ADB unavailable; falling back to Android PackageInstaller...")
                            }
                            result = SessionPackageInstaller.installBundle(
                                context = appContext,
                                bundle = prepared,
                                options = options,
                                onProgress = { pct, step ->
                                    if (reportProgress) sendInstallProgress(replyTo, requestId, pct, step)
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

                    if (showNotifications &&
                        !result.awaitingUserConfirmation &&
                        !result.selfUpdateDetached
                    ) {
                        postBridgeResultNotification(
                            appContext = appContext,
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
                    AdbLogStore.logError(appContext, LOG_SOURCE, "INSTALL from $callerLabel", errText, exitCode = STATUS_ERROR)
                    sendInstallResult(replyTo, requestId, false, STATUS_ERROR, prepared?.packageName, errText)
                } finally {
                    prepared?.cleanup()
                }
            }
        }

        private fun postBridgeResultNotification(
            appContext: Context,
            isSuccess: Boolean,
            isUpdate: Boolean,
            pkgName: String?,
            fallbackLabel: String,
            existingBefore: InstalledPackageSnapshot?,
            prepared: PreparedPackageBundle,
            result: InstallResult,
            options: InstallOptions
        ) {
            val titleLabel = if (isSuccess) {
                AdbPackageInstaller.resolveInstalledAppLabel(appContext, pkgName)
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
                val after = AdbPackageInstaller.getInstalledPackageSnapshot(appContext, pkgName)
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

            InstallNotificationHelper.postInstallResult(
                context = appContext,
                title = title,
                text = detail,
                launchPackageName = if (isSuccess) pkgName else null
            )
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
    }
}

