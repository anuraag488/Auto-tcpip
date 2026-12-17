package anu.autotcpip

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.PowerManager
import android.view.View
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

fun View.applyEdgeToEdgeInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, windowInsets ->
        val systemBars = windowInsets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
        view.setPadding(
            systemBars.left,
            systemBars.top,
            systemBars.right,
            maxOf(systemBars.bottom, ime.bottom)
        )
        windowInsets
    }
    ViewCompat.requestApplyInsets(this)
}

fun Context.showAppToast(message: String, longDuration: Boolean = true) {
    Toast.makeText(
        applicationContext,
        message,
        if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
    ).show()
}

fun Context.isIgnoringBatteryOptimizationsCompat(): Boolean {
    val pm = getSystemService(PowerManager::class.java) ?: return false
    return pm.isIgnoringBatteryOptimizations(packageName)
}

fun formatVersionLabel(versionName: String?, versionCode: Long?): String? {
    val cleanName = versionName?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        cleanName != null && versionCode != null -> "v$cleanName ($versionCode)"
        cleanName != null -> "v$cleanName"
        versionCode != null -> "build $versionCode"
        else -> null
    }
}

fun Context.readSelfVersionLabel(): String? {
    return runCatching {
        val info = packageManager.getPackageInfoCompat(packageName, 0L)
        formatVersionLabel(info.versionName, info.longVersionCode)
    }.getOrNull()
}

fun PackageManager.getPackageInfoCompat(packageName: String, flags: Long = 0L): PackageInfo {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags))
    } else {
        @Suppress("DEPRECATION")
        getPackageInfo(packageName, flags.toInt())
    }
}

fun PackageManager.getApplicationInfoCompat(packageName: String, flags: Long = 0L): ApplicationInfo {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(flags))
    } else {
        @Suppress("DEPRECATION")
        getApplicationInfo(packageName, flags.toInt())
    }
}

fun PackageManager.getInstalledApplicationsCompat(flags: Long = 0L): List<ApplicationInfo> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getInstalledApplications(PackageManager.ApplicationInfoFlags.of(flags))
    } else {
        @Suppress("DEPRECATION")
        getInstalledApplications(flags.toInt())
    }
}

fun PackageManager.getPackageArchiveInfoCompat(archiveFilePath: String, flags: Long = 0L): PackageInfo? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(archiveFilePath, PackageManager.PackageInfoFlags.of(flags))
    } else {
        @Suppress("DEPRECATION")
        getPackageArchiveInfo(archiveFilePath, flags.toInt())
    }
}

fun PackageManager.queryIntentActivitiesCompat(intent: Intent, flags: Long = 0L): List<ResolveInfo> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags))
    } else {
        @Suppress("DEPRECATION")
        queryIntentActivities(intent, flags.toInt())
    }
}
