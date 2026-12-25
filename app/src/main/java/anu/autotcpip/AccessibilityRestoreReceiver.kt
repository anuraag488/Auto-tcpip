package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AccessibilityRestoreReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RESTORE_NOW) return
        DebuggingGuardManager.runBroadcastSync(
            context = context,
            pendingResult = goAsync(),
            reason = "notification-action"
        )
    }

    companion object {
        const val ACTION_RESTORE_NOW = "anu.autotcpip.action.RESTORE_ACCESSIBILITY_NOW"
    }
}
