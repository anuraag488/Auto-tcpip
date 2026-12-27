package anu.autotcpip

import android.app.Application
import com.google.android.material.color.DynamicColors

class AutoTcpipApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        AdbLogStore.installCrashHandler(this)
        DebuggingGuardManager.ensureStarted(this)
    }
}
