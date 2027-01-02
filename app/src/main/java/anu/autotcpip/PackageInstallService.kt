package anu.autotcpip

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

class PackageInstallService : Service() {

    private data class QueuedInstall(
        val uris: List<Uri>,
        val callingPackageName: String?,
        val showNotifications: Boolean
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var notificationManager: NotificationManager

    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<QueuedInstall>()
    private var workerJob: Job? = null
    private var lastStartId: Int = 0
    @Volatile
    private var lastProgressNotifyMs: Long = 0L
    @Volatile
    private var isForegroundActive: Boolean = false
    @Volatile
    private var lastForegroundNotification: Notification? = null
    @Volatile
    private var currentJobShowNotifications: Boolean = true

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(queueLock) { lastStartId = startId }
        when (intent?.action) {
            ACTION_CANCEL -> {
                val shouldNotify = currentJobShowNotifications
                val jobToCancel = synchronized(queueLock) {
                    pendingQueue.clear()
                    workerJob.also { workerJob = null }
                }
                jobToCancel?.cancel()
                if (shouldNotify) {
                    postResultNotification(
                        title = "Installation cancelled",
                        text = "Background package installation was stopped.",
                        launchPackageName = null
                    )
                }
                if (isForegroundActive) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    isForegroundActive = false
                    lastForegroundNotification = null
                }
                stopSelf()
            }
            ACTION_INSTALL -> {
                val showNotifications = intent.getBooleanExtra(
                    EXTRA_SHOW_NOTIFICATIONS,
                    AppPrefs.isInstallerSkipUiShowNotifications(applicationContext)
                )
                val useForeground = intent.getBooleanExtra(EXTRA_USE_FOREGROUND, showNotifications)
                val uris = extractUris(intent)

                if (useForeground) {
                    val activeNotif = if (isForegroundActive && synchronized(queueLock) { workerJob?.isActive == true }) {
                        lastForegroundNotification
                    } else {
                        null
                    }
                    if (activeNotif != null) {
                        promoteForegroundNotification(activeNotif)
                    } else {
                        startForegroundWithNotification(
                            title = if (uris.isEmpty()) "Package installer" else "Preparing package...",
                            text = if (uris.isEmpty()) "No files received." else "Preparing ${uris.size} file(s)...",
                            progress = 0,
                            indeterminate = true
                        )
                    }
                }

                if (uris.isEmpty()) {
                    val idle = synchronized(queueLock) { workerJob?.isActive != true && pendingQueue.isEmpty() }
                    if (idle) {
                        if (isForegroundActive) {
                            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            isForegroundActive = false
                            lastForegroundNotification = null
                        }
                        stopSelf(startId)
                    }
                    return START_NOT_STICKY
                }

                val callerPkg = intent.getStringExtra(EXTRA_CALLING_PACKAGE)
                synchronized(queueLock) {
                    pendingQueue.addLast(QueuedInstall(uris, callerPkg, showNotifications))
                    if (workerJob?.isActive != true) {
                        workerJob = startQueueWorkerLocked()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun extractUris(intent: Intent): List<Uri> {
        val result = ArrayList<Uri>()
        intent.data?.let { result.add(it) }
        IntentCompat.getParcelableArrayListExtra(intent, EXTRA_PACKAGE_URIS, Uri::class.java)
            ?.let { result.addAll(it) }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { result.add(it) }
            }
        }
        return result.distinct()
    }

    private fun startQueueWorkerLocked(): Job {
        return serviceScope.launch {
            var stopIdToFinish: Int? = null
            try {
                AdbPackageInstaller.cleanupStaleTempDirs(applicationContext)
                while (true) {
                    val item = synchronized(queueLock) {
                        if (pendingQueue.isEmpty()) {
                            workerJob = null
                            stopIdToFinish = lastStartId
                            null
                        } else {
                            pendingQueue.removeFirst()
                        }
                    } ?: break
                    processInstallJob(item)
                }
            } catch (e: CancellationException) {
                Log.i(TAG, "Background install queue cancelled.")
                throw e
            } finally {
                val shouldStop = synchronized(queueLock) {
                    if (pendingQueue.isEmpty()) {
                        if (workerJob?.isActive != true) workerJob = null
                        true
                    } else {
                        workerJob = startQueueWorkerLocked()
                        false
                    }
                }
                if (shouldStop) {
                    val targetStopId = stopIdToFinish ?: synchronized(queueLock) { lastStartId }
                    mainHandler.post {
                        val stillIdle = synchronized(queueLock) {
                            pendingQueue.isEmpty() && workerJob?.isActive != true
                        }
                        if (stillIdle) {
                            if (isForegroundActive) {
                                ServiceCompat.stopForeground(
                                    this@PackageInstallService,
                                    ServiceCompat.STOP_FOREGROUND_REMOVE
                                )
                                isForegroundActive = false
                                lastForegroundNotification = null
                            }
                            stopSelf(targetStopId)
                        }
                    }
                }
            }
        }
    }

    private suspend fun processInstallJob(jobItem: QueuedInstall) {
        val uris = jobItem.uris
        val showNotifications = jobItem.showNotifications
        val updateProgressUi = showNotifications || isForegroundActive
        currentJobShowNotifications = showNotifications

        if (!jobItem.callingPackageName.isNullOrBlank()) {
            Log.i(TAG, "Background install requested by ${jobItem.callingPackageName} (notify=$showNotifications)")
        }

        var bundle: PreparedPackageBundle? = null
        try {
            if (updateProgressUi) {
                updateProgressNotification(
                    title = "Preparing package...",
                    text = "Inspecting ${uris.size} file(s)...",
                    progress = 0,
                    indeterminate = true,
                    force = true
                )
            }

            bundle = AdbPackageInstaller.prepareFromUris(
                context = applicationContext,
                uris = uris,
                onLog = { Log.d(TAG, it) }
            )

            // Snapshot existing installed version BEFORE running install so we know whether this is an update
            val existingBeforeInstall = AdbPackageInstaller.getInstalledPackageSnapshot(
                applicationContext,
                bundle.packageName
            )
            val isUpdate = existingBeforeInstall != null
            val verbIng = if (isUpdate) "Updating" else "Installing"
            val verbPast = if (isUpdate) "Updated" else "Installed"
            val verbFail = if (isUpdate) "Update failed" else "Install failed"

            val preInstallLabel = bundle.appLabel
                ?: AdbPackageInstaller.resolveInstalledAppLabel(applicationContext, bundle.packageName)
                ?: bundle.packageName
                ?: bundle.displayTitle

            val options = AppPrefs.getDefaultInstallOptions(applicationContext)

            if (updateProgressUi) {
                updateProgressNotification(
                    title = "$verbIng $preInstallLabel",
                    text = "Connecting to local ADB...",
                    progress = 2,
                    indeterminate = false,
                    force = true
                )
            }

            var result = AdbPackageInstaller.installBundle(
                context = applicationContext,
                bundle = bundle,
                options = options,
                onProgress = { pct, step ->
                    if (updateProgressUi) {
                        updateProgressNotification(
                            title = "$verbIng $preInstallLabel",
                            text = step,
                            progress = pct,
                            indeterminate = false,
                            force = pct >= 94
                        )
                    }
                },
                onLog = { Log.d(TAG, it) },
                isBackgroundInstall = true
            )

            // Fallback to Android PackageInstaller (no root/Shizuku) when ADB isn't available
            if (!result.success &&
                result.adbUnavailable &&
                AppPrefs.isInstallerSessionFallbackEnabled(applicationContext)
            ) {
                if (!packageManager.canRequestPackageInstalls()) {
                    postUnknownSourcesPermissionNotification(preInstallLabel, isUpdate)
                    showToast("Allow 'Install unknown apps' to install without ADB")
                    return
                }

                if (updateProgressUi) {
                    updateProgressNotification(
                        title = "$verbIng $preInstallLabel (No ADB)",
                        text = "ADB unavailable; using Android PackageInstaller...",
                        progress = 5,
                        indeterminate = false,
                        force = true
                    )
                }

                result = SessionPackageInstaller.installBundle(
                    context = applicationContext,
                    bundle = bundle,
                    options = options,
                    onProgress = { pct, step ->
                        if (updateProgressUi) {
                            updateProgressNotification(
                                title = "$verbIng $preInstallLabel (No ADB)",
                                text = step,
                                progress = pct,
                                indeterminate = false,
                                force = pct >= 94
                            )
                        }
                    },
                    onLog = { Log.d(TAG, it) },
                    onUserConfirmation = null,
                    existingSnapshot = existingBeforeInstall,
                    showResultNotification = showNotifications
                )
            }

            if (result.success && result.awaitingUserConfirmation) {
                // Tap-to-confirm notification was posted by SessionInstallResultReceiver
                return
            }

            if (result.success && result.selfUpdateDetached) {
                if (updateProgressUi) {
                    updateProgressNotification(
                        title = "Updating $preInstallLabel...",
                        text = "Finalizing self-update; notification will appear when Android finishes.",
                        progress = 98,
                        indeterminate = true,
                        force = true
                    )
                }
                delay(5_000L)
            } else if (result.success) {
                val pkgName = result.packageName ?: bundle.packageName
                val titleLabel = AdbPackageInstaller.resolveInstalledAppLabel(applicationContext, pkgName)
                    ?: bundle.appLabel?.takeIf { it.isNotBlank() }
                    ?: pkgName
                    ?: bundle.displayTitle

                if (showNotifications) {
                    AppNotifications.postInstallOutcome(
                        context = applicationContext,
                        isSuccess = true,
                        isUpdate = isUpdate,
                        packageName = pkgName,
                        fallbackLabel = preInstallLabel,
                        previousSnapshot = existingBeforeInstall,
                        targetVersionName = bundle.versionName,
                        targetVersionCode = bundle.versionCode,
                        usedFallbackSession = result.usedFallbackSession,
                        setPlayStoreInstaller = options.setPlayStoreInstaller,
                        failureMessage = result.message
                    )
                    if (!AdbConnectionManager.hasNotificationPermission(applicationContext)) {
                        showToast("$verbPast $titleLabel")
                    }
                } else {
                    Log.i(TAG, "Silent Skip-UI complete: $verbPast $titleLabel")
                }
            } else {
                if (showNotifications) {
                    AppNotifications.postInstallOutcome(
                        context = applicationContext,
                        isSuccess = false,
                        isUpdate = isUpdate,
                        packageName = bundle.packageName,
                        fallbackLabel = preInstallLabel,
                        previousSnapshot = existingBeforeInstall,
                        targetVersionName = bundle.versionName,
                        targetVersionCode = bundle.versionCode,
                        usedFallbackSession = result.usedFallbackSession,
                        setPlayStoreInstaller = options.setPlayStoreInstaller,
                        failureMessage = result.message
                    )
                    showToast("$verbFail: $preInstallLabel")
                } else {
                    Log.w(TAG, "Silent Skip-UI failed: $verbFail $preInstallLabel - ${result.message}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Background install failed", e)
            AdbLogStore.logError(applicationContext, "Installer", "background install", e.message ?: e.javaClass.simpleName, exitCode = -1)
            val errText = e.message ?: "Unknown installation error"
            if (showNotifications) {
                postResultNotification(
                    title = "Install failed",
                    text = errText,
                    launchPackageName = null
                )
                showToast("Install failed: $errText")
            }
        } finally {
            bundle?.cleanup()
        }
    }

    private fun postUnknownSourcesPermissionNotification(displayLabel: String, isUpdate: Boolean) {
        if (!AdbConnectionManager.hasNotificationPermission(applicationContext)) return
        val permIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:$packageName")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val notifId = nextResultNotificationId.getAndIncrement()
        val pi = PendingIntent.getActivity(
            this,
            notifId,
            permIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val verbLower = if (isUpdate) "update" else "install"
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle("Permission needed to $verbLower $displayLabel")
            .setContentText("ADB unavailable. Tap to allow 'Install unknown apps' for Android PackageInstaller fallback.")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("ADB unavailable. Tap to allow 'Install unknown apps' for Auto TCP/IP 5555, then retry.")
            )
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(android.R.drawable.ic_menu_preferences, "Allow", pi)
            .build()
        notificationManager.notify(notifId, notification)
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun promoteForegroundNotification(notification: Notification) {
        lastForegroundNotification = notification
        ServiceCompat.startForeground(
            this,
            PROGRESS_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            } else {
                0
            }
        )
        isForegroundActive = true
        lastProgressNotifyMs = SystemClock.elapsedRealtime()
    }

    private fun startForegroundWithNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean
    ) {
        promoteForegroundNotification(buildProgressNotification(title, text, progress, indeterminate))
    }

    private fun updateProgressNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
        force: Boolean = false
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressNotifyMs < 350L) return
        lastProgressNotifyMs = now

        if (!AdbConnectionManager.hasNotificationPermission(applicationContext)) return
        val notif = buildProgressNotification(title, text, progress, indeterminate)
        lastForegroundNotification = notif
        notificationManager.notify(PROGRESS_NOTIFICATION_ID, notif)
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val cancelIntent = Intent(this, PackageInstallService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            REQ_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel",
                cancelPendingIntent
            )
            .build()
    }

    private fun postResultNotification(
        title: String,
        text: String,
        launchPackageName: String?
    ) {
        AppNotifications.postInstallResult(
            context = applicationContext,
            title = title,
            text = text,
            launchPackageName = launchPackageName
        )
    }

    private fun createNotificationChannels() {
        AppNotifications.ensureChannel(
            nm = notificationManager,
            channelId = PROGRESS_CHANNEL_ID,
            name = "ADB Package Installer Progress",
            importance = NotificationManager.IMPORTANCE_LOW,
            description = "Shows progress while installing packages in the background."
        )
        AppNotifications.ensureChannel(
            nm = notificationManager,
            channelId = RESULT_CHANNEL_ID,
            name = "ADB Package Installer Results",
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            description = "Notifies when background package installation succeeds or fails."
        )
    }

    override fun onTimeout(startId: Int) {
        AdbLogStore.logError(applicationContext, "Installer", "PackageInstallService.onTimeout", "Background install exceeded Android short-service time limit.", exitCode = 124)
        val shouldNotify = currentJobShowNotifications
        val jobToCancel = synchronized(queueLock) {
            pendingQueue.clear()
            workerJob.also { workerJob = null }
        }
        jobToCancel?.cancel()
        if (shouldNotify) {
            postResultNotification(
                title = "Installation timed out",
                text = "Background install exceeded Android's short-service time limit.",
                launchPackageName = null
            )
        }
        if (isForegroundActive) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForegroundActive = false
        }
        stopSelf()
    }

    override fun onDestroy() {
        val jobToCancel = synchronized(queueLock) {
            pendingQueue.clear()
            workerJob.also { workerJob = null }
        }
        jobToCancel?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "PackageInstallService"
        private const val PROGRESS_CHANNEL_ID = "adb_pkg_install_progress_channel"
        private const val RESULT_CHANNEL_ID = AppNotifications.INSTALLER_RESULT_CHANNEL_ID
        private const val PROGRESS_NOTIFICATION_ID = 3001
        private const val REQ_CANCEL = 3002

        const val ACTION_INSTALL = "anu.autotcpip.action.INSTALL_PACKAGE_BACKGROUND"
        const val ACTION_CANCEL = "anu.autotcpip.action.CANCEL_PACKAGE_INSTALL"
        const val EXTRA_PACKAGE_URIS = "extra_package_uris"
        const val EXTRA_CALLING_PACKAGE = "extra_calling_package"
        const val EXTRA_SHOW_NOTIFICATIONS = "extra_show_notifications"
        const val EXTRA_USE_FOREGROUND = "extra_use_foreground"

        private val nextResultNotificationId = AtomicInteger(3800)

        fun createInstallIntent(
            context: Context,
            uris: ArrayList<Uri>,
            callingPackageName: String? = null,
            showNotifications: Boolean = true
        ): Intent {
            return Intent(context, PackageInstallService::class.java).apply {
                action = ACTION_INSTALL
                putParcelableArrayListExtra(EXTRA_PACKAGE_URIS, uris)
                if (!callingPackageName.isNullOrBlank()) {
                    putExtra(EXTRA_CALLING_PACKAGE, callingPackageName)
                }
                putExtra(EXTRA_SHOW_NOTIFICATIONS, showNotifications)
                putExtra(EXTRA_USE_FOREGROUND, showNotifications)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (uris.isNotEmpty()) {
                    val clip = ClipData.newRawUri("packages", uris.first())
                    for (i in 1 until uris.size) {
                        clip.addItem(ClipData.Item(uris[i]))
                    }
                    clipData = clip
                }
            }
        }
    }
}
