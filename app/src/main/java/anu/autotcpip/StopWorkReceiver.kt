package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.work.WorkManager

class StopWorkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP_WORK) return
        Log.i(TAG, "Stop action tapped from notification; cancelling background work.")

        val appContext = context.applicationContext
        val wasAutoPairing = AdbConnectionManager.isAutoPairingActive(appContext)

        // 1. Always stop any active Accessibility Auto-Pairing session
        AdbConnectionManager.stopAutoPairingSession(appContext)
        WirelessAdbAccessibilityService.cancelActiveAutoPairing()
        if (wasAutoPairing) {
            AdbConnectionManager.setLastAccessibilityAction(appContext, "Auto-pairing stopped by user")
        }

        // 2. Cancel queued or running EnableTcpipWorker jobs
        val wm = WorkManager.getInstance(appContext)
        wm.cancelAllWorkByTag(EnableTcpipWorker.WORK_TAG)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_BOOT_WORK)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_MANUAL_WORK)

        // 3. Dismiss ongoing notifications immediately
        AdbConnectionManager.cancelAutoPairingNotification(appContext)
        AdbConnectionManager.cancelProgressNotification(appContext)

        Handler(Looper.getMainLooper()).post {
            val toastMsg = if (wasAutoPairing) {
                "Auto-pairing stopped"
            } else {
                "Auto TCP/IP work stopped"
            }
            Toast.makeText(appContext, toastMsg, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAG = "StopWorkReceiver"
        const val ACTION_STOP_WORK = "anu.autotcpip.action.STOP_BACKGROUND_WORK"
    }
}
