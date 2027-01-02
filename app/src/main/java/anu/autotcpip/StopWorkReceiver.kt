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
        val wasAutoPairing = AppPrefs.isAutoPairingActive(appContext)

        // 1. Always stop any active Accessibility Auto-Pairing session
        AppPrefs.stopAutoPairingSession(appContext)
        WirelessAdbAccessibilityService.cancelActiveAutoPairing()
        if (wasAutoPairing) {
            AppPrefs.setLastAccessibilityAction(appContext, "Auto-pairing stopped by user")
        }

        // 2. Cancel queued or running EnableTcpipWorker jobs
        val wm = WorkManager.getInstance(appContext)
        wm.cancelAllWorkByTag(EnableTcpipWorker.WORK_TAG)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_BOOT_WORK)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_MANUAL_WORK)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_GUARD_RESTORE_WORK)
        DebuggingGuardManager.cancelPendingTcpipRestoreOnUnlock(appContext)

        // 3. Dismiss ongoing notifications immediately
        AppNotifications.cancelAutoPairingNotification(appContext)
        AppNotifications.cancelProgressNotification(appContext)

        val toastMsg = if (wasAutoPairing) {
            "Auto-pairing stopped"
        } else {
            "Auto TCP/IP work stopped"
        }
        appContext.showAppToast(toastMsg, longDuration = false)
    }

    companion object {
        private const val TAG = "StopWorkReceiver"
        const val ACTION_STOP_WORK = "anu.autotcpip.action.STOP_BACKGROUND_WORK"
    }
}
