package anu.autotcpip

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

class AdbPairingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager

    private var adbMdns: AdbMdns? = null
    @Volatile
    private var discoveredHost: String? = null

    @Volatile
    private var discoveredPort: Int = -1

    @Volatile
    private var latestStartId: Int = -1
    private val pairingInProgress = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START -> startDiscovery()
            ACTION_SUBMIT_CODE -> handlePairingCode(intent, startId)
            ACTION_STOP -> stopSelf(startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startDiscovery() {
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else {
            0
        }
        if (pairingInProgress.get()) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildStatusNotification("Pairing...", "Finishing active Wireless ADB pairing..."),
                fgType
            )
            return
        }

        val searchingNotification = buildStatusNotification(
            title = "Searching for Wireless Debugging...",
            text = "Open Developer options - Wireless debugging - Pair device with pairing code."
        )

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            searchingNotification,
            fgType
        )

        runCatching { adbMdns?.stop() }
        adbMdns = null
        discoveredHost = null
        discoveredPort = -1
        val serviceRef = WeakReference(this)
        val started = runCatching {
            AdbMdns(applicationContext, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
                val svc = serviceRef.get() ?: return@AdbMdns
                val host = hostAddress?.hostAddress
                if (host == null || port <= 0) return@AdbMdns
                if (host == svc.discoveredHost && port == svc.discoveredPort) return@AdbMdns

                svc.discoveredHost = host
                svc.discoveredPort = port
                Log.i(TAG, "Discovered ADB pairing service at $host:$port")

                svc.notificationManager.notify(
                    NOTIFICATION_ID,
                    svc.buildPairingInputNotification(host, port)
                )
            }.also {
                adbMdns = it
                it.start()
            }
        }
        if (started.isFailure) {
            val err = started.exceptionOrNull()
            Log.e(TAG, "Failed starting mDNS pairing discovery", err)
            postFinalNotification(
                "Pairing unavailable",
                "Could not start mDNS discovery: ${err?.message ?: "Local network unavailable"}"
            )
            stopSelf(latestStartId)
        }
    }

    private fun handlePairingCode(intent: Intent, startId: Int) {
        if (!pairingInProgress.compareAndSet(false, true)) return
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_PAIRING_CODE)
            ?.toString()
            ?.trim()

        val host = intent.getStringExtra(EXTRA_HOST) ?: discoveredHost
        val port = intent.getIntExtra(EXTRA_PORT, discoveredPort)

        if (code.isNullOrEmpty() || host.isNullOrEmpty() || port <= 0) {
            pairingInProgress.set(false)
            postFinalNotification("Pairing failed", "Missing pairing code or port.")
            stopSelf(startId)
            return
        }

        adbMdns?.stop()
        adbMdns = null

        notificationManager.notify(
            NOTIFICATION_ID,
            buildStatusNotification("Pairing...", "Connecting to $host:$port")
        )

        serviceScope.launch {
            try {
                LocalAdbCommandRunner.withExclusiveAdbAccess(applicationContext) {
                    val paired = AdbConnectionManager.pairWithTimeout(applicationContext, host, port, code)
                    if (!paired) {
                        postFinalNotification("Pairing failed", "Wrong pairing code, timeout, or expired dialog.")
                        return@withExclusiveAdbAccess
                    }

                    AppPrefs.setPaired(applicationContext, true)
                    val setup = AdbConnectionManager.applyPostPairingSetup(applicationContext)
                    val title = if (setup.connected && setup.writeSecureGranted) {
                        "Pairing successful"
                    } else {
                        "Paired (setup partial)"
                    }
                    postFinalNotification(title, setup.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Pairing error", e)
                postFinalNotification("Pairing error", e.message ?: "Unknown error")
            } finally {
                pairingInProgress.set(false)
                stopSelf(latestStartId)
            }
        }
    }

    private fun buildPairingInputNotification(host: String, port: Int): Notification {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("6-digit pairing code")
            .build()

        val replyIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_SUBMIT_CODE
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_PORT, port)
        }

        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

        val replyPendingIntent = PendingIntent.getService(
            this,
            REQ_CODE_REPLY,
            replyIntent,
            pendingFlags
        )

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Enter pairing code",
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setShowsUserInterface(false)
            .build()

        val body = "Tap \"Enter pairing code\" and type the 6-digit code."
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle("Pairing service found (port $port)")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(replyAction)
            .addAction(buildCancelAction())
            .build()
    }

    private fun buildStatusNotification(title: String, text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(buildCancelAction())
            .build()
    }

    private fun postFinalNotification(title: String, text: String) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
        val resultNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(RESULT_NOTIFICATION_ID, resultNotification)
    }

    private fun buildCancelAction(): NotificationCompat.Action {
        val stopIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_CODE_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancel",
            stopPendingIntent
        ).build()
    }

    private fun createNotificationChannel() {
        AppNotifications.ensureChannel(
            nm = notificationManager,
            channelId = CHANNEL_ID,
            name = "ADB Wireless Pairing",
            importance = NotificationManager.IMPORTANCE_HIGH,
            description = "Discovers local Wireless Debugging pairing port and accepts pairing code."
        )
    }

    override fun onTimeout(startId: Int) {
        postFinalNotification("Pairing timed out", "Restart pairing from the app to try again.")
        stopSelf(startId)
    }

    override fun onDestroy() {
        adbMdns?.stop()
        adbMdns = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AdbPairingService"
        private const val CHANNEL_ID = "adb_pairing_channel"
        private const val NOTIFICATION_ID = 1001
        private const val RESULT_NOTIFICATION_ID = 1002
        private const val REQ_CODE_REPLY = 101
        private const val REQ_CODE_STOP = 102

        const val ACTION_START = "action_start_pairing"
        const val ACTION_SUBMIT_CODE = "action_submit_code"
        const val ACTION_STOP = "action_stop_pairing"

        private const val KEY_PAIRING_CODE = "key_pairing_code"
        private const val EXTRA_HOST = "extra_host"
        private const val EXTRA_PORT = "extra_port"

        fun start(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                context.startForegroundService(intent)
            }.onFailure { err ->
                Log.e(TAG, "Failed to start AdbPairingService foreground service", err)
            }
        }
    }
}
