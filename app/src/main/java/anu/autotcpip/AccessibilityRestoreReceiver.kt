package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AccessibilityRestoreReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RESTORE_NOW) return
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                DebuggingGuardManager.syncAccessibilityServiceState(
                    context = appContext,
                    reason = "notification-action",
                    bypassCooldown = true
                )
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_RESTORE_NOW = "anu.autotcpip.action.RESTORE_ACCESSIBILITY_NOW"
    }
}
