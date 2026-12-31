package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val appContext = context.applicationContext
        val pendingResult = if (DebuggingGuardManager.needsBootOrUpdateSync(appContext)) goAsync() else null
        DebuggingGuardManager.onBootCompleted(appContext, pendingResult)
        if (!AppPrefs.isStartOnBootEnabled(appContext)) return
        AdbLogStore.logDebug(appContext, "Boot", "ACTION_BOOT_COMPLETED", "Enqueuing EnableTcpipWorker (wifiConnected=${WifiNetworkHelper.isWifiConnected(appContext)}).")

        if (!WifiNetworkHelper.isWifiConnected(appContext)) {
            AppNotifications.showProgressNotification(
                context = appContext,
                title = "Auto TCP/IP 5555 waiting",
                text = "Waiting for Wi-Fi connection to enable TCP port 5555..."
            )
        }

        val wifiNetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkRequest(wifiNetworkRequest, NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<EnableTcpipWorker>()
            .addTag(EnableTcpipWorker.WORK_TAG)
            .setInputData(workDataOf(EnableTcpipWorker.KEY_IS_BACKGROUND_AUTO to true))
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            EnableTcpipWorker.UNIQUE_BOOT_WORK,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}
