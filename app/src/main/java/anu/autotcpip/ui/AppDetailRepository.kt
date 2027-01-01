package anu.autotcpip.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import anu.autotcpip.AdbCommandResult
import anu.autotcpip.LocalAdbCommandRunner
import anu.autotcpip.getPackageInfoCompat
import java.util.Locale

data class PermItem(
    val name: String,
    val shortName: String,
    val protectionLabel: String,
    val isRuntimeOrDev: Boolean,
    val isGranted: Boolean,
    val nameLower: String = name.lowercase(Locale.ROOT),
    val shortNameLower: String = shortName.lowercase(Locale.ROOT),
    val protectionLower: String = protectionLabel.lowercase(Locale.ROOT)
)

data class AppOpItem(
    val opName: String,
    val mode: String,
    val isExplicitlySet: Boolean,
    val opNameLower: String = opName.lowercase(Locale.ROOT),
    val modeLower: String = mode.lowercase(Locale.ROOT)
)

data class LoadedPkgDetails(
    val label: String,
    val isSystem: Boolean,
    val isEnabled: Boolean,
    val stateLabel: String,
    val metaSummary: String,
    val permissions: List<PermItem>
)

internal object AppDetailRepository {

    fun readPackageDetails(context: Context, packageName: String): LoadedPkgDetails? {
        val pm = context.applicationContext.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS

        val pkgInfo = runCatching {
            pm.getPackageInfoCompat(packageName, flags.toLong())
        }.getOrNull() ?: return null

        val appInfo = pkgInfo.applicationInfo
        val label = appInfo?.let {
            runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull()
        }?.takeIf { it.isNotEmpty() } ?: packageName

        val isSys = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val isUpdatedSys = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        val enabledSetting = runCatching { pm.getApplicationEnabledSetting(packageName) }
            .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        val enabled = (appInfo?.enabled != false) &&
            enabledSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            enabledSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER &&
            enabledSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED

        val stateLabel = when {
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> "Disabled (User)"
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> "Disabled (Until used)"
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED || !enabled -> "Disabled"
            else -> "Enabled"
        }

        val launchable = pm.getLaunchIntentForPackage(packageName) != null
        val typeText = when {
            isUpdatedSys -> "Updated system app"
            isSys -> "System app"
            else -> "User app"
        }
        val verText = buildString {
            pkgInfo.versionName?.takeIf { it.isNotBlank() }?.let { append("v$it ") }
            append("(${pkgInfo.longVersionCode})")
        }
        val metaSummary = buildString {
            appendLine(packageName)
            append("$typeText • $verText • ${if (launchable) "Launchable" else "No launcher"}")
        }

        val requested = pkgInfo.requestedPermissions ?: emptyArray()
        val reqFlags = pkgInfo.requestedPermissionsFlags ?: IntArray(0)
        val perms = ArrayList<PermItem>(requested.size)

        for (i in requested.indices) {
            val permName = requested[i] ?: continue
            val granted = i < reqFlags.size &&
                (reqFlags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0

            var protectionLabel = "Other"
            var isRuntimeOrDev = false
            runCatching {
                val pInfo = pm.getPermissionInfo(permName, 0)
                val baseProt = pInfo.protection
                val pFlags = pInfo.protectionFlags
                val isRuntime = baseProt == PermissionInfo.PROTECTION_DANGEROUS
                val isDev = (pFlags and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0
                val isAppOp = (pFlags and PermissionInfo.PROTECTION_FLAG_APPOP) != 0
                isRuntimeOrDev = isRuntime || isDev
                protectionLabel = when {
                    isRuntime -> "Runtime"
                    isDev && isAppOp -> "Development / AppOp"
                    isDev -> "Development"
                    isAppOp -> "AppOp"
                    baseProt == PermissionInfo.PROTECTION_SIGNATURE -> "Signature"
                    baseProt == PermissionInfo.PROTECTION_NORMAL -> "Normal"
                    else -> "Other"
                }
            }

            perms.add(
                PermItem(
                    name = permName,
                    shortName = permName.substringAfterLast('.'),
                    protectionLabel = protectionLabel,
                    isRuntimeOrDev = isRuntimeOrDev,
                    isGranted = granted
                )
            )
        }

        perms.sortWith(
            compareByDescending<PermItem> { it.isRuntimeOrDev }
                .thenByDescending { it.isGranted }
                .thenBy { it.shortNameLower }
        )

        return LoadedPkgDetails(
            label = label,
            isSystem = isSys,
            isEnabled = enabled,
            stateLabel = stateLabel,
            metaSummary = metaSummary,
            permissions = perms
        )
    }

    suspend fun loadAppOps(
        context: Context,
        packageName: String
    ): Pair<AdbCommandResult, List<AppOpItem>> {
        val (res, liveOps) = LocalAdbCommandRunner.getAppOps(
            context = context.applicationContext,
            packageName = packageName
        )

        val merged = LinkedHashMap<String, AppOpItem>()
        for ((op, mode) in liveOps) {
            merged[op] = AppOpItem(opName = op, mode = mode, isExplicitlySet = true)
        }
        for (common in LocalAdbCommandRunner.COMMON_APPOPS) {
            if (!merged.containsKey(common)) {
                merged[common] = AppOpItem(opName = common, mode = "default", isExplicitlySet = false)
            }
        }

        val sorted = merged.values.sortedWith(
            compareByDescending<AppOpItem> { it.isExplicitlySet && it.mode != "default" }
                .thenByDescending { it.isExplicitlySet }
                .thenBy { it.opName }
        )
        return res to sorted
    }

    fun filterPermissions(items: List<PermItem>, query: String): List<PermItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return items
        return items.filter { item ->
            item.nameLower.contains(q) ||
                item.shortNameLower.contains(q) ||
                item.protectionLower.contains(q)
        }
    }

    fun filterAppOps(items: List<AppOpItem>, query: String): List<AppOpItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return items
        return items.filter { item ->
            item.opNameLower.contains(q) || item.modeLower.contains(q)
        }
    }
}
