package com.example.autotcpip

import android.app.Notification
import android.app.NotificationChannel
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AdbPairingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager

    private var adbMdns: AdbMdns? = null
    private var discoveredHost: String? = null
    private var discoveredPort: Int = -1

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startDiscovery()
            ACTION_SUBMIT_CODE -> handlePairingCode(intent)
            ACTION_STOP -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startDiscovery() {
        val searchingNotification = buildStatusNotification(
            title = "Searching for Wireless Debugging...",
            text = "Open Developer options - Wireless debugging - Pair device with pairing code."
        )

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            searchingNotification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            } else {
                0
            }
        )

        adbMdns?.stop()
        adbMdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
            val host = hostAddress?.hostAddress
            if (host == null || port <= 0) return@AdbMdns
            if (host == discoveredHost && port == discoveredPort) return@AdbMdns

            discoveredHost = host
            discoveredPort = port
            Log.i(TAG, "Discovered ADB pairing service at $host:$port")

            notificationManager.notify(
                NOTIFICATION_ID,
                buildPairingInputNotification(host, port)
            )
        }.also { it.start() }
    }

    private fun handlePairingCode(intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_PAIRING_CODE)
            ?.toString()
            ?.trim()

        val host = intent.getStringExtra(EXTRA_HOST) ?: discoveredHost
        val port = intent.getIntExtra(EXTRA_PORT, discoveredPort)

        if (code.isNullOrEmpty() || host.isNullOrEmpty() || port <= 0) {
            postFinalNotification("Pairing failed", "Missing pairing code or port.")
            stopSelf()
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
                val manager = AdbConnectionManager.getInstance(applicationContext)
                val paired = manager.pair(host, port, code)
                if (!paired) {
                    postFinalNotification("Pairing failed", "Wrong pairing code or expired dialog.")
                    stopSelf()
                    return@launch
                }

                val connected = manager.autoConnect(applicationContext, 10_000L)
                if (connected) {
                    val grantCmd =
                        "shell:pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
                    manager.openStream(grantCmd).use { stream ->
                        stream.openInputStream().bufferedReader().readText()
                    }
                    manager.disconnect()
                    postFinalNotification(
                        "Pairing successful",
                        "ADB paired and WRITE_SECURE_SETTINGS granted."
                    )
                } else {
                    postFinalNotification(
                        "Paired (permission pending)",
                        "Paired, but auto-connect failed. Retry once Wireless Debugging is enabled."
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Pairing error", e)
                postFinalNotification("Pairing error", e.message ?: "Unknown error")
            } finally {
                stopSelf()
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Pairing service found (port $port)")
            .setContentText("Tap \"Enter pairing code\" and type the 6-digit code.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(replyAction)
            .addAction(buildCancelAction())
            .build()
    }

    private fun buildStatusNotification(title: String, text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(buildCancelAction())
            .build()
    }

    private fun postFinalNotification(title: String, text: String) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        val resultNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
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
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ADB Wireless Pairing",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Discovers local Wireless Debugging pairing port and accepts pairing code."
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onTimeout(startId: Int) {
        postFinalNotification("Pairing timed out", "Restart pairing from the app to try again.")
        stopSelf()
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
            context.startForegroundService(intent)
        }
    }
}
