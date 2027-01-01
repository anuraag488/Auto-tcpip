package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val appContext = context.applicationContext
        Log.i(TAG, "MY_PACKAGE_REPLACED received for ${appContext.packageName}")

        val pendingResult = if (DebuggingGuardManager.needsBootOrUpdateSync(appContext)) goAsync() else null
        DebuggingGuardManager.onAppUpdated(appContext, pendingResult)

        // Clean up any staged temp files off the main thread
        AdbPackageInstaller.cleanupTempDirsAsync(appContext, deleteAll = true)

        val currentVersion = appContext.readSelfVersionLabel()
        val selfUpdate = AppPrefs.consumeSelfUpdateInfo(appContext)

        val appName = runCatching { appContext.getString(R.string.app_name) }
            .getOrDefault("Auto TCP/IP 5555")
        val title = "$appName updated"

        val body = if (selfUpdate != null) {
            val prev = selfUpdate.previousVersion
            when {
                !prev.isNullOrBlank() && !currentVersion.isNullOrBlank() && prev != currentVersion ->
                    "Self-update complete: $prev -> $currentVersion. Tap to open."
                !currentVersion.isNullOrBlank() ->
                    "Self-update complete ($currentVersion). Tap to open."
                else ->
                    "Self-update finished successfully. Tap to open."
            }
        } else {
            if (!currentVersion.isNullOrBlank()) {
                "Updated to $currentVersion. Tap to open."
            } else {
                "App updated successfully. Tap to open."
            }
        }

        AdbLogStore.logInfo(appContext, "Installer", "MY_PACKAGE_REPLACED", "$title: $body", exitCode = 0)
        AppNotifications.postSelfUpdateNotification(appContext, title, body)
    }

    companion object {
        private const val TAG = "PackageReplacedReceiver"
    }
}
