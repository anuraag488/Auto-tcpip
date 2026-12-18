package anu.autotcpip

import android.app.Application

class AutoTcpipApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AdbLogStore.installCrashHandler(this)
        DebuggingGuardManager.ensureStarted(this)
    }
}
