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
import android.os.Process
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
            val what = msg.what
            val dataCopy = runCatching {
                (msg.data?.let { Bundle(it) } ?: Bundle()).apply {
                    classLoader = Uri::class.java.classLoader
                }
            }.onFailure { err ->
                Log.w(TAG, "Rejected malformed IPC bundle from uid:$sendingUid: ${err.message}")
            }.getOrElse {
                if (what == MSG_INSTALL) {
                    sendInstallResult(replyTo, "", false, STATUS_ERROR, null, "Malformed IPC payload.")
                }
                return
            }

            when (what) {
                MSG_PING -> {
                    val parsed = runCatching {
                        dataCopy.getString(KEY_REQUEST_ID).orEmpty() to
                            dataCopy.getString(KEY_TARGET_PACKAGE)?.takeIf { it.isNotBlank() }
                    }.onFailure { err ->
                        Log.w(TAG, "Malformed PING bundle from uid:$sendingUid: ${err.message}")
                    }.getOrNull() ?: return
                    val (requestId, targetPkg) = parsed
                    bridgeScope.launch {
                        val callerPackages = resolvePackagesForUid(appContext, sendingUid)
                        val callerLabel = callerPackages.firstOrNull() ?: "uid:$sendingUid"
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
                    val isExternalCaller = sendingUid != Process.myUid()
                    val parsedInstall = runCatching {
                        val reqId = dataCopy.getString(KEY_REQUEST_ID).orEmpty()
                        val uris = extractUris(dataCopy, requireContentScheme = isExternalCaller)
                        val hasShowNotif = dataCopy.containsKey(KEY_SHOW_NOTIFICATIONS)
                        val showNotifArg = dataCopy.getBoolean(KEY_SHOW_NOTIFICATIONS, true)
                        val hasFallback = dataCopy.containsKey(KEY_ALLOW_SESSION_FALLBACK)
                        val fallbackArg = dataCopy.getBoolean(KEY_ALLOW_SESSION_FALLBACK, true)
                        val reportProgress = dataCopy.getBoolean(KEY_REPORT_PROGRESS, false)
                        ParsedInstallArgs(reqId, uris, hasShowNotif, showNotifArg, hasFallback, fallbackArg, reportProgress)
                    }.onFailure { err ->
                        Log.w(TAG, "Malformed INSTALL bundle from uid:$sendingUid: ${err.message}")
                        sendInstallResult(replyTo, "", false, STATUS_ERROR, null, "Malformed IPC install payload.")
                    }.getOrNull() ?: return

                    val requestId = parsedInstall.requestId
                    val uris = parsedInstall.uris
                    val hasShowNotif = parsedInstall.hasShowNotif
                    val showNotifArg = parsedInstall.showNotifArg
                    val hasFallback = parsedInstall.hasFallback
                    val fallbackArg = parsedInstall.fallbackArg
                    val reportProgress = parsedInstall.reportProgress

                    bridgeScope.launch {
                        val callerPackages = resolvePackagesForUid(appContext, sendingUid)
                        val callerLabel = callerPackages.firstOrNull() ?: "uid:$sendingUid"
                        val showNotifications = if (hasShowNotif) {
                            showNotifArg
                        } else {
                            AppPrefs.isInstallerSkipUiShowNotifications(appContext)
                        }
                        val allowFallback = if (hasFallback) {
                            fallbackArg
                        } else {
                            AppPrefs.isInstallerSessionFallbackEnabled(appContext)
                        }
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
                    Log.w(TAG, "Unknown IPC message what=$what from uid:$sendingUid")
                }
            }
        }
    }

    private data class ParsedInstallArgs(
        val requestId: String,
        val uris: List<Uri>,
        val hasShowNotif: Boolean,
        val showNotifArg: Boolean,
        val hasFallback: Boolean,
        val fallbackArg: Boolean,
        val reportProgress: Boolean
    )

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

        private fun extractUris(bundle: Bundle, requireContentScheme: Boolean): List<Uri> {
            val result = ArrayList<Uri>()
            fun addIfAllowed(uri: Uri?) {
                if (uri == null) return
                if (requireContentScheme && !uri.scheme.equals("content", ignoreCase = true)) {
                    Log.w(TAG, "Rejected non-content URI scheme from external IPC caller: ${uri.scheme}")
                    return
                }
                result.add(uri)
            }
            addIfAllowed(BundleCompat.getParcelable(bundle, KEY_URI, Uri::class.java))
            BundleCompat.getParcelableArrayList(bundle, KEY_URIS, Uri::class.java)?.forEach { addIfAllowed(it) }
            bundle.getStringArrayList(KEY_URI_STRINGS)?.forEach { raw ->
                if (raw.isNotBlank()) {
                    addIfAllowed(runCatching { Uri.parse(raw) }.getOrNull())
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
            val enabled = AppPrefs.isInstallerIpcBridgeEnabled(appContext)
            val callerAllowed = AppPrefs.isIpcBridgeCallerAllowed(
                context = appContext,
                callerPackages = callerPackages,
                targetPackageName = targetPkg
            )
            val restricted = AppPrefs.isInstallerSkipUi(appContext) &&
                !AppPrefs.isInstallerSkipUiAllPackages(appContext)
            val portOpen = WifiNetworkHelper.isTcpipPortOpen(
                context = appContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT
            )
            val paired = AppPrefs.isPaired(appContext)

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
            if (!AppPrefs.isInstallerIpcBridgeEnabled(appContext)) {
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

            val callerDirectlyAllowed = AppPrefs.isIpcBridgeCallerAllowed(
                context = appContext,
                callerPackages = callerPackages,
                targetPackageName = null
            )

            if (!callerDirectlyAllowed) {
                val peekedPkg = runCatching {
                    AdbPackageInstaller.peekPackageName(appContext, uris)
                }.getOrNull()
                val allowedByTarget = AppPrefs.isIpcBridgeCallerAllowed(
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

                    if (!callerDirectlyAllowed &&
                        !AppPrefs.isIpcBridgeCallerAllowed(
                            context = appContext,
                            callerPackages = callerPackages,
                            targetPackageName = prepared.packageName
                        )
                    ) {
                        val msg = "Target package '${prepared.packageName ?: "unknown"}' is not allowed by Skip UI policy."
                        AdbLogStore.logError(appContext, LOG_SOURCE, "INSTALL from $callerLabel", msg, exitCode = STATUS_NOT_ALLOWED)
                        sendInstallResult(replyTo, requestId, false, STATUS_NOT_ALLOWED, prepared.packageName, msg)
                        return@withLock
                    }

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

                    val options = AppPrefs.getDefaultInstallOptions(appContext)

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
                        AppNotifications.postInstallOutcome(
                            context = appContext,
                            isSuccess = result.success,
                            isUpdate = isUpdate,
                            packageName = pkgName,
                            fallbackLabel = preLabel,
                            previousSnapshot = existingBefore,
                            targetVersionName = prepared.versionName,
                            targetVersionCode = prepared.versionCode,
                            usedFallbackSession = result.usedFallbackSession,
                            setPlayStoreInstaller = options.setPlayStoreInstaller,
                            failureMessage = result.message,
                            defaultSuccessDetail = if (isUpdate) {
                                "Updated via background bridge"
                            } else {
                                "Installed via background bridge"
                            }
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
