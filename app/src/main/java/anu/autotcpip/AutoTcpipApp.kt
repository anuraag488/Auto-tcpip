package anu.autotcpip

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.google.android.material.color.DynamicColors
import java.util.concurrent.atomic.AtomicInteger

class AutoTcpipApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        AdbLogStore.installCrashHandler(this)
        AdbLogStore.preloadAsync(this)
        DebuggingGuardManager.ensureStarted(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                isUiOpen = startedActivityCount.incrementAndGet() > 0
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivityCount.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                isUiOpen = remaining > 0
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    companion object {
        private val startedActivityCount = AtomicInteger(0)

        @Volatile
        var isUiOpen: Boolean = false
            private set
    }
}
