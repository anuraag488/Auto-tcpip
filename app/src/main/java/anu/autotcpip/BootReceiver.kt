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

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!AdbConnectionManager.isStartOnBootEnabled(context)) return

        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkRequest(wifiRequest, NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<EnableTcpipWorker>()
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            "enable_adb_tcpip_on_boot",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}
