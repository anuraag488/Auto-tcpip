package anu.autotcpip

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class AccessibilityMonitorWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        DebuggingGuardManager.ensureStarted(applicationContext)
        if (DebuggingGuardManager.isAutoDisableAuthTimeoutEnabled(applicationContext)) {
            DebuggingGuardManager.enforceDisableAuthTimeoutIfNeeded(applicationContext, "periodic-worker")
        }
        if (DebuggingGuardManager.isAutoManageAccessibilityEnabled(applicationContext)) {
            DebuggingGuardManager.syncAccessibilityServiceState(applicationContext, "periodic-worker")
        }
        return Result.success()
    }
}
