package anu.autotcpip

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.PowerManager
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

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

/**
 * Shows a MaterialAlertDialog and binds it to [owner]'s lifecycle so the dialog is
 * automatically dismissed on ON_DESTROY, preventing WindowLeaked crashes on rotation/finish.
 */
fun MaterialAlertDialogBuilder.showLifecycleAware(owner: LifecycleOwner?): AlertDialog {
    val dialog = show()
    if (owner != null) {
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (dialog.isShowing) {
                    runCatching { dialog.dismiss() }
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        dialog.setOnDismissListener {
            owner.lifecycle.removeObserver(observer)
        }
    }
    return dialog
}

enum class StatusPillState {
    OK,
    OFF,
    NEUTRAL
}

fun TextView.applyStatusPill(label: String, state: StatusPillState) {
    text = label
    when (state) {
        StatusPillState.OK -> {
            setBackgroundResource(R.drawable.bg_status_pill_ok)
            setTextColor(ContextCompat.getColor(context, R.color.status_ok_fg))
        }
        StatusPillState.OFF -> {
            setBackgroundResource(R.drawable.bg_status_pill_off)
            setTextColor(ContextCompat.getColor(context, R.color.status_off_fg))
        }
        StatusPillState.NEUTRAL -> {
            setBackgroundResource(R.drawable.bg_status_pill_neutral)
            setTextColor(ContextCompat.getColor(context, R.color.status_neutral_fg))
        }
    }
}

fun createOutlinedTextInput(
    context: Context,
    hint: String
): Pair<TextInputLayout, TextInputEditText> {
    val layout = TextInputLayout(
        context,
        null,
        com.google.android.material.R.attr.textInputOutlinedDenseStyle
    ).apply {
        this.hint = hint
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    val editText = TextInputEditText(layout.context).apply {
        isSingleLine = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    layout.addView(editText)
    return layout to editText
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

/**
 * Shared notification helper for background package installs (PackageInstallService & SilentInstallBridgeService).
 */
object InstallNotificationHelper {
    private val nextResultNotificationId = AtomicInteger(3100)

    fun postInstallResult(
        context: Context,
        title: String,
        text: String,
        launchPackageName: String? = null
    ) {
        val appContext = context.applicationContext
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return

        nm.createNotificationChannel(
            NotificationChannel(
                AdbConnectionManager.INSTALLER_RESULT_CHANNEL_ID,
                "ADB Package Installer Results",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when background package installation succeeds or fails."
            }
        )

        val notifId = nextResultNotificationId.getAndIncrement()
        val launchIntent = launchPackageName?.takeIf { it.isNotBlank() }?.let { pkg ->
            appContext.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val tapIntent = launchIntent ?: Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(
            appContext,
            AdbConnectionManager.INSTALLER_RESULT_CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        if (launchIntent != null) {
            val openPendingIntent = PendingIntent.getActivity(
                appContext,
                notifId + 10_000,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_play, "Open", openPendingIntent)
        }

        nm.notify(notifId, builder.build())
    }

    fun postInstallOutcome(
        context: Context,
        isSuccess: Boolean,
        isUpdate: Boolean,
        packageName: String?,
        fallbackLabel: String,
        previousSnapshot: InstalledPackageSnapshot?,
        targetVersionName: String?,
        targetVersionCode: Long?,
        usedFallbackSession: Boolean,
        setPlayStoreInstaller: Boolean,
        failureMessage: String,
        defaultSuccessDetail: String? = null
    ) {
        val appContext = context.applicationContext
        val titleLabel = if (isSuccess) {
            AdbPackageInstaller.resolveInstalledAppLabel(appContext, packageName)
                ?: fallbackLabel.takeIf { it.isNotBlank() }
                ?: packageName
                ?: "Package"
        } else {
            fallbackLabel.ifBlank { packageName ?: "Package" }
        }

        val title = when {
            isSuccess && isUpdate -> "Updated $titleLabel"
            isSuccess -> "Installed $titleLabel"
            isUpdate -> "Update failed: $titleLabel"
            else -> "Install failed: $titleLabel"
        }

        val detail = if (isSuccess) {
            val installedAfter = AdbPackageInstaller.getInstalledPackageSnapshot(appContext, packageName)
            val versionText = AdbPackageInstaller.formatVersionTransition(
                previous = previousSnapshot,
                newVersionName = installedAfter?.versionName ?: targetVersionName,
                newVersionCode = installedAfter?.versionCode ?: targetVersionCode
            )
            buildString {
                if (!packageName.isNullOrBlank() && !titleLabel.equals(packageName, ignoreCase = true)) {
                    append(packageName)
                }
                if (!versionText.isNullOrBlank()) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append(versionText)
                }
                if (usedFallbackSession) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append("Android PackageInstaller")
                } else if (setPlayStoreInstaller) {
                    if (isNotEmpty()) append(" \u2022 ")
                    append("Play Store")
                }
                if (isEmpty()) {
                    append(
                        defaultSuccessDetail
                            ?: if (isUpdate) "Updated successfully" else "Installed successfully"
                    )
                }
            }
        } else {
            failureMessage
        }

        postInstallResult(
            context = appContext,
            title = title,
            text = detail,
            launchPackageName = if (isSuccess) packageName else null
        )
    }
}

/**
 * Shared searchable multi-select app/package picker dialog with a single reused ArrayAdapter,
 * equal-width single-line action buttons (Select All / Clear / Add Typed), ApplicationContext IO,
 * and automatic Lifecycle-bound dismissal to prevent WindowLeaked errors.
 */
object AppPackagePickerDialog {

    private data class InstalledAppEntry(
        val packageName: String,
        val label: String,
        val isSystemApp: Boolean,
        val labelLower: String = label.lowercase(Locale.getDefault()),
        val packageLower: String = packageName.lowercase(Locale.ROOT)
    )

    fun show(
        activity: Activity,
        scope: CoroutineScope,
        title: String,
        initialSelected: Set<String>,
        excludeSelf: Boolean = false,
        itemUnit: String = "app(s)",
        invalidPackageHint: String = "Enter a valid package name (for example, com.example.app).",
        onLoadingChanged: ((Boolean) -> Unit)? = null,
        onSave: (Set<String>) -> Unit
    ) {
        val appContext = activity.applicationContext
        onLoadingChanged?.invoke(true)
        scope.launch {
            val selectedSet = initialSelected.toMutableSet()
            val allApps = withContext(Dispatchers.IO) {
                loadInstalledApps(appContext, selectedSet, excludeSelf)
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            onLoadingChanged?.invoke(false)

            val dp = activity.resources.displayMetrics.density
            fun dpPx(v: Int): Int = (v * dp).toInt()

            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpPx(20), dpPx(12), dpPx(20), dpPx(4))
            }

            val (searchInputLayout, etSearch) = createOutlinedTextInput(
                activity,
                "Search apps or type a package name"
            )
            container.addView(searchInputLayout)

            val cbShowSystem = MaterialCheckBox(activity).apply {
                text = "Show system apps"
                isChecked = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpPx(4)
                }
            }
            container.addView(cbShowSystem)

            val actionsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpPx(4), 0, dpPx(4))
            }
            fun makeRowButton(label: String): MaterialButton {
                return MaterialButton(
                    activity,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = label
                    isAllCaps = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = dpPx(40)
                    minimumHeight = dpPx(40)
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = dpPx(12)
                    setPadding(dpPx(6), dpPx(4), dpPx(6), dpPx(4))
                    TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                        this,
                        10,
                        12,
                        1,
                        TypedValue.COMPLEX_UNIT_SP
                    )
                }
            }
            val btnSelectVisible = makeRowButton("Select All")
            val btnClearAll = makeRowButton("Clear")
            val btnAddCustom = makeRowButton("Add Typed")
            fun rowLp(addEndMargin: Boolean): LinearLayout.LayoutParams {
                return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (addEndMargin) marginEnd = dpPx(6)
                }
            }
            actionsRow.addView(btnSelectVisible, rowLp(addEndMargin = true))
            actionsRow.addView(btnClearAll, rowLp(addEndMargin = true))
            actionsRow.addView(btnAddCustom, rowLp(addEndMargin = false))
            container.addView(
                actionsRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )

            val tvCount = TextView(activity).apply {
                textSize = 12f
                setTextColor(
                    MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        currentTextColor
                    )
                )
                setPadding(0, dpPx(4), 0, dpPx(6))
            }
            container.addView(tvCount)

            val displayStrings = ArrayList<String>()
            val listAdapter = ArrayAdapter(
                activity,
                android.R.layout.simple_list_item_multiple_choice,
                displayStrings
            )
            val listView = ListView(activity).apply {
                choiceMode = ListView.CHOICE_MODE_MULTIPLE
                adapter = listAdapter
            }
            val listHeightPx = (activity.resources.displayMetrics.heightPixels * 0.42f)
                .toInt()
                .coerceIn(dpPx(160), dpPx(320))
            container.addView(
                listView,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listHeightPx)
            )

            val workingApps = allApps.toMutableList()
            var displayedEntries: List<InstalledAppEntry> = emptyList()

            fun updateCountLabel() {
                tvCount.text = "Selected: ${selectedSet.size} $itemUnit"
            }

            fun refreshList() {
                val query = etSearch.text.toString().trim().lowercase(Locale.getDefault())
                val includeSystem = cbShowSystem.isChecked

                displayedEntries = workingApps
                    .filter { entry ->
                        val visibleByType = includeSystem || !entry.isSystemApp || entry.packageName in selectedSet
                        val visibleByQuery = query.isEmpty() ||
                            entry.labelLower.contains(query) ||
                            entry.packageLower.contains(query)
                        visibleByType && visibleByQuery
                    }
                    .sortedWith(
                        compareByDescending<InstalledAppEntry> { it.packageName in selectedSet }
                            .thenBy { it.labelLower }
                            .thenBy { it.packageName }
                    )

                displayStrings.clear()
                for (entry in displayedEntries) {
                    val sysTag = if (entry.isSystemApp) " [system]" else ""
                    displayStrings.add(
                        if (entry.label.equals(entry.packageName, ignoreCase = true)) {
                            "${entry.packageName}$sysTag"
                        } else {
                            "${entry.label}$sysTag\n${entry.packageName}"
                        }
                    )
                }

                listView.clearChoices()
                listAdapter.notifyDataSetChanged()
                displayedEntries.forEachIndexed { idx, entry ->
                    listView.setItemChecked(idx, entry.packageName in selectedSet)
                }
                updateCountLabel()
            }

            listView.setOnItemClickListener { _, _, position, _ ->
                val entry = displayedEntries.getOrNull(position) ?: return@setOnItemClickListener
                if (listView.isItemChecked(position)) {
                    selectedSet.add(entry.packageName)
                } else {
                    selectedSet.remove(entry.packageName)
                }
                updateCountLabel()
            }

            btnSelectVisible.setOnClickListener {
                displayedEntries.forEachIndexed { idx, entry ->
                    selectedSet.add(entry.packageName)
                    listView.setItemChecked(idx, true)
                }
                updateCountLabel()
            }

            btnClearAll.setOnClickListener {
                selectedSet.clear()
                for (idx in displayedEntries.indices) {
                    listView.setItemChecked(idx, false)
                }
                updateCountLabel()
            }

            btnAddCustom.setOnClickListener {
                val typed = etSearch.text.toString().trim()
                if (!typed.contains('.') || typed.any { it.isWhitespace() }) {
                    appContext.showAppToast(invalidPackageHint, longDuration = false)
                    return@setOnClickListener
                }
                selectedSet.add(typed)
                if (workingApps.none { it.packageName == typed }) {
                    workingApps.add(InstalledAppEntry(typed, typed, isSystemApp = false))
                }
                etSearch.setText("")
                refreshList()
            }

            cbShowSystem.setOnCheckedChangeListener { _, _ -> refreshList() }
            etSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = refreshList()
            })

            refreshList()

            MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    onSave(selectedSet.toSet())
                }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(activity as? LifecycleOwner)
        }
    }

    private fun loadInstalledApps(
        appContext: Context,
        existingSelected: Set<String>,
        excludeSelf: Boolean
    ): List<InstalledAppEntry> {
        val pm = appContext.packageManager
        val flags = (PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong()
        val apps = runCatching { pm.getInstalledApplicationsCompat(flags) }.getOrDefault(emptyList())
        val map = LinkedHashMap<String, InstalledAppEntry>(apps.size + existingSelected.size)
        for (app in apps) {
            if (excludeSelf && app.packageName == appContext.packageName) continue
            val isSys = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { pm.getApplicationLabel(app).toString().trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: app.packageName
            map[app.packageName] = InstalledAppEntry(app.packageName, label, isSys)
        }
        for (pkg in existingSelected) {
            if (pkg !in map) {
                map[pkg] = InstalledAppEntry(pkg, pkg, isSystemApp = false)
            }
        }
        return map.values.toList()
    }
}
