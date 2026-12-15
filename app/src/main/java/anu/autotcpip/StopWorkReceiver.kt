package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.WorkManager

class StopWorkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP_WORK) return
        Log.i(TAG, "Stop action tapped from notification; cancelling background work.")

        val appContext = context.applicationContext

        // 1. Stop any active Accessibility Auto-Pairing session
        if (AdbConnectionManager.isAutoPairingActive(appContext)) {
            AdbConnectionManager.stopAutoPairingSession(appContext)
            WirelessAdbAccessibilityService.cancelActiveAutoPairing()
            AdbConnectionManager.setLastAccessibilityAction(appContext, "Auto-pairing stopped by user")
        }

        // 2. Cancel queued or running EnableTcpipWorker jobs
        val wm = WorkManager.getInstance(appContext)
        wm.cancelAllWorkByTag(EnableTcpipWorker.WORK_TAG)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_BOOT_WORK)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_MANUAL_WORK)

        // 3. Dismiss ongoing progress notification immediately
        AdbConnectionManager.cancelProgressNotification(appContext)
    }

    companion object {
        private const val TAG = "StopWorkReceiver"
        const val ACTION_STOP_WORK = "anu.autotcpip.action.STOP_BACKGROUND_WORK"
    }
}
