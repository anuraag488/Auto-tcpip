package anu.autotcpip

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class AppDetailActivity : AppCompatActivity() {

    private data class PermItem(
        val name: String,
        val shortName: String,
        val protectionLabel: String,
        val isRuntimeOrDev: Boolean,
        val isGranted: Boolean,
        val nameLower: String = name.lowercase(Locale.ROOT),
        val shortNameLower: String = shortName.lowercase(Locale.ROOT),
        val protectionLower: String = protectionLabel.lowercase(Locale.ROOT)
    )

    private data class AppOpItem(
        val opName: String,
        val mode: String,
        val isExplicitlySet: Boolean,
        val opNameLower: String = opName.lowercase(Locale.ROOT),
        val modeLower: String = mode.lowercase(Locale.ROOT)
    )

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAppDetail: MaterialToolbar
    private lateinit var tvDetailAppName: TextView
    private lateinit var tvDetailEnabledBadge: TextView
    private lateinit var tvDetailAppMeta: TextView
    private lateinit var btnDetailToggleEnable: Button
    private lateinit var btnDetailSystemInfo: Button
    private lateinit var btnDetailForceStop: Button
    private lateinit var btnDetailClear: Button
    private lateinit var btnDetailUninstall: Button
    private lateinit var tabDetailMode: TabLayout
    private lateinit var etDetailSearch: EditText
    private lateinit var btnDetailCustomAction: Button
    private lateinit var btnDetailResetAppOps: Button
    private lateinit var btnDetailRefresh: Button
    private lateinit var pbDetailLoading: LinearProgressIndicator
    private lateinit var tvDetailEmpty: TextView
    private lateinit var lvDetailItems: ListView
    private lateinit var tvDetailStatus: TextView

    private var targetPackageName: String = ""
    private var appLabel: String = ""
    private var isSystemApp: Boolean = false
    private var isAppEnabled: Boolean = true
    private var showingAppOps: Boolean = false
    private var appOpsLoadedOnce: Boolean = false
    private var lastFullStatusText: String = "Status: Ready"

    private val allPerms = ArrayList<PermItem>()
    private val filteredPerms = ArrayList<PermItem>()
    private val allAppOps = ArrayList<AppOpItem>()
    private val filteredAppOps = ArrayList<AppOpItem>()
    private val busyKeys = HashSet<String>()
    private var loadPkgJob: Job? = null
    private var loadAppOpsJob: Job? = null
    private val pendingFilterRunnable = Runnable {
        if (!isFinishing && !isDestroyed) applyFilter()
    }

    private lateinit var listAdapter: DetailListAdapter
    private var pendingActionAfterPerm: (() -> Unit)? = null

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingActionAfterPerm
        pendingActionAfterPerm = null
        if (granted && action != null) {
            action()
        } else if (!granted) {
            setStatus("Error: ACCESS_LOCAL_NETWORK permission denied.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_detail)

        targetPackageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty().trim()
        if (targetPackageName.isEmpty()) {
            showAppToast("Missing package name", longDuration = false)
            finish()
            return
        }

        rootContainer = findViewById(R.id.appDetailRootContainer)
        toolbarAppDetail = findViewById(R.id.toolbarAppDetail)
        tvDetailAppName = findViewById(R.id.tvDetailAppName)
        tvDetailEnabledBadge = findViewById(R.id.tvDetailEnabledBadge)
        tvDetailAppMeta = findViewById(R.id.tvDetailAppMeta)
        btnDetailToggleEnable = findViewById(R.id.btnDetailToggleEnable)
        btnDetailSystemInfo = findViewById(R.id.btnDetailSystemInfo)
        btnDetailForceStop = findViewById(R.id.btnDetailForceStop)
        btnDetailClear = findViewById(R.id.btnDetailClear)
        btnDetailUninstall = findViewById(R.id.btnDetailUninstall)
        tabDetailMode = findViewById(R.id.tabDetailMode)
        etDetailSearch = findViewById(R.id.etDetailSearch)
        btnDetailCustomAction = findViewById(R.id.btnDetailCustomAction)
        btnDetailResetAppOps = findViewById(R.id.btnDetailResetAppOps)
        btnDetailRefresh = findViewById(R.id.btnDetailRefresh)
        pbDetailLoading = findViewById(R.id.pbDetailLoading)
        tvDetailEmpty = findViewById(R.id.tvDetailEmpty)
        lvDetailItems = findViewById(R.id.lvDetailItems)
        tvDetailStatus = findViewById(R.id.tvDetailStatus)

        toolbarAppDetail.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        listAdapter = DetailListAdapter()
        lvDetailItems.adapter = listAdapter

        btnDetailToggleEnable.setOnClickListener { onToggleEnableClicked() }
        btnDetailSystemInfo.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$targetPackageName")
            )
            runCatching { startActivity(intent) }
        }
        btnDetailForceStop.setOnClickListener { onForceStopClicked() }
        btnDetailClear.setOnClickListener { onClearClicked() }
        btnDetailUninstall.setOnClickListener { onUninstallClicked() }

        tabDetailMode.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                showingAppOps = tab.position == 1
                updateTabControls()
                if (showingAppOps && !appOpsLoadedOnce) {
                    loadAppOpsFromAdb()
                } else {
                    applyFilter()
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        etDetailSearch.dismissKeyboardOnSearchAction()
        etDetailSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                etDetailSearch.removeCallbacks(pendingFilterRunnable)
                etDetailSearch.postDelayed(pendingFilterRunnable, 90L)
            }
        })

        btnDetailCustomAction.setOnClickListener {
            if (showingAppOps) showCustomAppOpDialog() else showCustomPermissionDialog()
        }
        btnDetailResetAppOps.setOnClickListener { confirmResetAllAppOps() }
        btnDetailRefresh.setOnClickListener {
            loadPackageAndPermissions()
            if (showingAppOps) loadAppOpsFromAdb()
        }
        tvDetailStatus.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Last ADB Output")
                .setMessage(lastFullStatusText)
                .setPositiveButton("Close", null)
                .showLifecycleAware(this)
        }

        updateTabControls()
        loadPackageAndPermissions()
    }


    private fun setStatus(text: String) {
        lastFullStatusText = text
        tvDetailStatus.text = text
    }

    private fun updateTabControls() {
        if (showingAppOps) {
            btnDetailCustomAction.text = "Custom AppOp"
            btnDetailResetAppOps.visibility = View.VISIBLE
        } else {
            btnDetailCustomAction.text = "Custom Permission"
            btnDetailResetAppOps.visibility = View.GONE
        }
    }

    private fun ensureLocalNetAndRun(action: () -> Unit) {
        if (AdbConnectionManager.hasLocalNetworkPermission(this)) {
            action()
        } else {
            pendingActionAfterPerm = action
            requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    private fun loadPackageAndPermissions() {
        loadPkgJob?.cancel()
        pbDetailLoading.visibility = View.VISIBLE
        loadPkgJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { readPackageDetails() }
            if (isFinishing || isDestroyed) return@launch
            pbDetailLoading.visibility = View.GONE

            if (result == null) {
                setStatus("Error: Package $targetPackageName not found.")
                return@launch
            }

            appLabel = result.label
            isSystemApp = result.isSystem
            isAppEnabled = result.isEnabled

            toolbarAppDetail.title = appLabel
            toolbarAppDetail.subtitle = targetPackageName
            tvDetailAppName.text = appLabel
            tvDetailAppMeta.text = result.metaSummary

            if (isAppEnabled) {
                tvDetailEnabledBadge.applyStatusPill("ENABLED", StatusPillState.OK)
                btnDetailToggleEnable.text = "Disable App"
            } else {
                tvDetailEnabledBadge.applyStatusPill(result.stateLabel.uppercase(Locale.ROOT), StatusPillState.OFF)
                btnDetailToggleEnable.text = "Enable App"
            }

            allPerms.clear()
            allPerms.addAll(result.permissions)
            applyFilter()
        }
    }

    private data class LoadedPkgDetails(
        val label: String,
        val isSystem: Boolean,
        val isEnabled: Boolean,
        val stateLabel: String,
        val metaSummary: String,
        val permissions: List<PermItem>
    )

    private fun readPackageDetails(): LoadedPkgDetails? {
        val pm = applicationContext.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS

        val pkgInfo = runCatching {
            pm.getPackageInfoCompat(targetPackageName, flags.toLong())
        }.getOrNull() ?: return null

        val appInfo = pkgInfo.applicationInfo
        val label = appInfo?.let {
            runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull()
        }?.takeIf { it.isNotEmpty() } ?: targetPackageName

        val isSys = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val isUpdatedSys = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        val enabledSetting = runCatching { pm.getApplicationEnabledSetting(targetPackageName) }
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

        val launchable = pm.getLaunchIntentForPackage(targetPackageName) != null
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
            appendLine(targetPackageName)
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

    private fun loadAppOpsFromAdb() {
        ensureLocalNetAndRun {
            loadAppOpsJob?.cancel()
            pbDetailLoading.visibility = View.VISIBLE
            setStatus("Loading AppOps via local ADB...")
            loadAppOpsJob = lifecycleScope.launch {
                val (res, liveOps) = LocalAdbCommandRunner.getAppOps(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName
                )
                if (isFinishing || isDestroyed) return@launch
                pbDetailLoading.visibility = View.GONE

                if (!res.success) {
                    setStatus("AppOps load failed: ${res.output}")
                } else {
                    appOpsLoadedOnce = true
                    setStatus("Loaded ${liveOps.size} active AppOp(s) (${res.endpointLabel ?: "ADB"}). Tap any op to change mode.")
                }

                val merged = LinkedHashMap<String, AppOpItem>()
                for ((op, mode) in liveOps) {
                    merged[op] = AppOpItem(opName = op, mode = mode, isExplicitlySet = true)
                }
                for (common in LocalAdbCommandRunner.COMMON_APPOPS) {
                    if (!merged.containsKey(common)) {
                        merged[common] = AppOpItem(opName = common, mode = "default", isExplicitlySet = false)
                    }
                }

                allAppOps.clear()
                allAppOps.addAll(
                    merged.values.sortedWith(
                        compareByDescending<AppOpItem> { it.isExplicitlySet && it.mode != "default" }
                            .thenByDescending { it.isExplicitlySet }
                            .thenBy { it.opName }
                    )
                )
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val q = etDetailSearch.text.toString().trim().lowercase(Locale.ROOT)
        if (showingAppOps) {
            filteredAppOps.clear()
            for (item in allAppOps) {
                if (q.isEmpty() ||
                    item.opNameLower.contains(q) ||
                    item.modeLower.contains(q)
                ) {
                    filteredAppOps.add(item)
                }
            }
        } else {
            filteredPerms.clear()
            for (item in allPerms) {
                if (q.isEmpty() ||
                    item.nameLower.contains(q) ||
                    item.shortNameLower.contains(q) ||
                    item.protectionLower.contains(q)
                ) {
                    filteredPerms.add(item)
                }
            }
        }
        val isEmpty = if (showingAppOps) filteredAppOps.isEmpty() else filteredPerms.isEmpty()
        tvDetailEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        lvDetailItems.visibility = if (isEmpty) View.GONE else View.VISIBLE
        if (isEmpty) {
            tvDetailEmpty.text = when {
                q.isNotEmpty() -> "No matches for \"$q\"."
                showingAppOps -> "No AppOps available."
                else -> "This app requests no permissions."
            }
        }
        listAdapter.notifyDataSetChanged()
    }

    private fun onToggleEnableClicked() {
        val targetEnable = !isAppEnabled
        if (!targetEnable && targetPackageName == packageName) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Disable Auto TCP/IP 5555?")
                .setMessage("Disabling this app will stop it immediately.")
                .setPositiveButton("Disable Anyway") { _, _ -> runToggleEnable(false) }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
            return
        }
        if (!targetEnable && isSystemApp) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Disable system app?")
                .setMessage("Disable \"$appLabel\" ($targetPackageName) for user 0?")
                .setPositiveButton("Disable") { _, _ -> runToggleEnable(false) }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
            return
        }
        runToggleEnable(targetEnable)
    }

    private fun setAppActionButtonsEnabled(enabled: Boolean) {
        btnDetailToggleEnable.isEnabled = enabled
        btnDetailForceStop.isEnabled = enabled
        btnDetailClear.isEnabled = enabled
        btnDetailUninstall.isEnabled = enabled
    }

    private fun runToggleEnable(enable: Boolean) {
        ensureLocalNetAndRun {
            setAppActionButtonsEnabled(false)
            setStatus("${if (enable) "Enabling" else "Disabling"} $targetPackageName...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.setPackageEnabled(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName,
                    enable = enable
                )
                if (isFinishing || isDestroyed) return@launch
                setAppActionButtonsEnabled(true)
                if (res.success) {
                    setStatus(res.output.ifBlank { "${if (enable) "Enabled" else "Disabled"} $targetPackageName" })
                    loadPackageAndPermissions()
                } else {
                    setStatus("Failed: ${res.output}")
                }
            }
        }
    }

    private fun onForceStopClicked() {
        if (targetPackageName == packageName) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Force stop Auto TCP/IP 5555?")
                .setMessage("Force stopping this app will immediately terminate its process and any active tasks.")
                .setPositiveButton("Force Stop") { _, _ -> runForceStop() }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
            return
        }
        runForceStop()
    }

    private fun runForceStop() {
        ensureLocalNetAndRun {
            setAppActionButtonsEnabled(false)
            setStatus("Force stopping $targetPackageName...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.forceStopPackage(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName
                )
                if (isFinishing || isDestroyed) return@launch
                setAppActionButtonsEnabled(true)
                if (res.success) {
                    setStatus(res.output.ifBlank { "Force stopped $targetPackageName." })
                    showAppToast("Force stopped $appLabel", longDuration = false)
                } else {
                    setStatus("Force stop failed: ${res.output}")
                }
            }
        }
    }

    private fun onClearClicked() {
        val label = appLabel.ifBlank { targetPackageName }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear \"$label\"?")
                .setMessage(
                    "Choose whether to clear only cached files or wipe all app data, accounts, and settings for $targetPackageName."
                )
                .setPositiveButton("Clear Cache Only") { _, _ -> runClearCache() }
                .setNeutralButton("Clear All Data") { _, _ -> confirmClearAllData() }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear all data for \"$label\"?")
                .setMessage(
                    "Cache-only clearing via ADB requires Android 14+. Clearing all data (pm clear) will permanently delete accounts, databases, and settings for $targetPackageName."
                )
                .setPositiveButton("Clear All Data") { _, _ -> runClearData() }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
        }
    }

    private fun confirmClearAllData() {
        val label = appLabel.ifBlank { targetPackageName }
        val selfNote = if (targetPackageName == packageName) {
            "\n\nWarning: Clearing this app's data will delete your saved ADB keys and preferences and stop the app."
        } else {
            ""
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Wipe all data for \"$label\"?")
            .setMessage("This runs 'pm clear --user 0 $targetPackageName' and permanently deletes all app data, accounts, and settings.$selfNote")
            .setPositiveButton("Wipe Data") { _, _ -> runClearData() }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun runClearCache() {
        ensureLocalNetAndRun {
            setAppActionButtonsEnabled(false)
            setStatus("Clearing cache for $targetPackageName...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.clearPackageCache(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName
                )
                if (isFinishing || isDestroyed) return@launch
                setAppActionButtonsEnabled(true)
                if (res.success) {
                    setStatus(res.output.ifBlank { "Cleared cache for $targetPackageName." })
                    showAppToast("Cleared cache for $appLabel", longDuration = false)
                } else {
                    setStatus("Clear cache failed: ${res.output}")
                }
            }
        }
    }

    private fun runClearData() {
        ensureLocalNetAndRun {
            setAppActionButtonsEnabled(false)
            setStatus("Clearing all data for $targetPackageName...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.clearPackageData(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName
                )
                if (isFinishing || isDestroyed) return@launch
                setAppActionButtonsEnabled(true)
                if (res.success) {
                    setStatus(res.output.ifBlank { "Cleared all data for $targetPackageName." })
                    showAppToast("Cleared data for $appLabel", longDuration = false)
                    loadPackageAndPermissions()
                } else {
                    setStatus("Clear data failed: ${res.output}")
                }
            }
        }
    }

    private fun onUninstallClicked() {
        val label = appLabel.ifBlank { targetPackageName }
        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, 0)
        }
        val tvMsg = TextView(this).apply {
            textSize = 14f
            setLineSpacing(2f * dp, 1f)
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    currentTextColor
                )
            )
            text = when {
                targetPackageName == packageName ->
                    "Uninstall Auto TCP/IP 5555 ($targetPackageName) for user 0? The app will close immediately."
                isSystemApp ->
                    "Uninstall system app \"$label\" ($targetPackageName) for user 0?\n\n" +
                        "Removing core Android system packages can cause crashes or boot loops. " +
                        "You can restore a system package later via 'cmd package install-existing $targetPackageName'."
                else ->
                    "Uninstall \"$label\" ($targetPackageName) for user 0?"
            }
        }
        val cbKeepData = MaterialCheckBox(this).apply {
            text = "Keep app data and cache (-k)"
            isChecked = false
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        container.addView(tvMsg)
        container.addView(cbKeepData)

        MaterialAlertDialogBuilder(this)
            .setTitle(if (isSystemApp) "Uninstall system app?" else "Uninstall app?")
            .setView(container)
            .setPositiveButton("Uninstall") { _, _ ->
                runUninstall(keepData = cbKeepData.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun runUninstall(keepData: Boolean) {
        ensureLocalNetAndRun {
            setAppActionButtonsEnabled(false)
            setStatus("Uninstalling $targetPackageName for user 0...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.uninstallPackageForUser0(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName,
                    keepData = keepData
                )
                if (isFinishing || isDestroyed) return@launch
                setAppActionButtonsEnabled(true)
                if (res.success) {
                    showAppToast("Uninstalled $appLabel", longDuration = false)
                    finish()
                } else {
                    setStatus("Uninstall failed: ${res.output}")
                }
            }
        }
    }

    private fun runTogglePermission(permName: String, grant: Boolean) {
        ensureLocalNetAndRun {
            busyKeys.add(permName)
            listAdapter.notifyDataSetChanged()
            setStatus("${if (grant) "Granting" else "Revoking"} $permName...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.setRuntimePermission(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName,
                    permission = permName,
                    grant = grant
                )
                if (isFinishing || isDestroyed) return@launch
                busyKeys.remove(permName)
                if (res.success) {
                    setStatus("${if (grant) "Granted" else "Revoked"} $permName.")
                    loadPackageAndPermissions()
                } else {
                    setStatus("Failed ($permName): ${res.output}")
                    listAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun showAppOpModeDialog(opItem: AppOpItem) {
        val modes = arrayOf("allow", "ignore", "deny", "default", "foreground")
        val currentIdx = modes.indexOf(opItem.mode.lowercase(Locale.ROOT)).coerceAtLeast(0)
        var selectedIdx = currentIdx

        MaterialAlertDialogBuilder(this)
            .setTitle(opItem.opName)
            .setSingleChoiceItems(modes, currentIdx) { _, which ->
                selectedIdx = which
            }
            .setPositiveButton("Apply") { _, _ ->
                runSetAppOp(opItem.opName, modes[selectedIdx])
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun runSetAppOp(opName: String, mode: String) {
        ensureLocalNetAndRun {
            busyKeys.add(opName)
            listAdapter.notifyDataSetChanged()
            setStatus("Setting $opName -> $mode...")
            lifecycleScope.launch {
                val res = LocalAdbCommandRunner.setAppOpMode(
                    context = this@AppDetailActivity,
                    packageName = targetPackageName,
                    opName = opName,
                    mode = mode
                )
                if (isFinishing || isDestroyed) return@launch
                busyKeys.remove(opName)
                if (res.success) {
                    setStatus("Set $opName = $mode.")
                    loadAppOpsFromAdb()
                } else {
                    setStatus("Failed ($opName -> $mode): ${res.output}")
                    listAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun confirmResetAllAppOps() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Reset all AppOps?")
            .setMessage("Reset all AppOps modes for $targetPackageName back to system defaults?")
            .setPositiveButton("Reset") { _, _ ->
                ensureLocalNetAndRun {
                    setStatus("Resetting AppOps for $targetPackageName...")
                    lifecycleScope.launch {
                        val res = LocalAdbCommandRunner.resetAppOps(this@AppDetailActivity, targetPackageName)
                        if (isFinishing || isDestroyed) return@launch
                        if (res.success) {
                            setStatus("Reset all AppOps for $targetPackageName.")
                            loadAppOpsFromAdb()
                        } else {
                            setStatus("Reset failed: ${res.output}")
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun showCustomPermissionDialog() {
        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, 0)
        }
        val (permInputLayout, etPerm) = createOutlinedTextInput(
            this,
            "android.permission.WRITE_SECURE_SETTINGS"
        )
        container.addView(permInputLayout)

        MaterialAlertDialogBuilder(this)
            .setTitle("Custom Permission")
            .setView(container)
            .setPositiveButton("Grant") { _, _ ->
                val p = etPerm.text?.toString()?.trim().orEmpty()
                if (p.isNotEmpty()) runTogglePermission(p, true)
            }
            .setNeutralButton("Revoke") { _, _ ->
                val p = etPerm.text?.toString()?.trim().orEmpty()
                if (p.isNotEmpty()) runTogglePermission(p, false)
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun showCustomAppOpDialog() {
        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, 0)
        }
        val (opInputLayout, etOp) = createOutlinedTextInput(
            this,
            "AppOp name (e.g. RUN_IN_BACKGROUND)"
        )
        container.addView(opInputLayout)

        val modes = listOf("allow", "ignore", "deny", "default", "foreground")
        val rg = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        modes.forEachIndexed { idx, mode ->
            val rb = MaterialRadioButton(this).apply {
                id = View.generateViewId()
                text = mode
                tag = mode
                minHeight = (44 * dp).toInt()
                isChecked = idx == 0
            }
            rg.addView(rb)
        }
        container.addView(rg)

        MaterialAlertDialogBuilder(this)
            .setTitle("Custom AppOp")
            .setView(container)
            .setPositiveButton("Apply") { _, _ ->
                val op = etOp.text?.toString()?.trim().orEmpty()
                val checkedView = rg.findViewById<MaterialRadioButton>(rg.checkedRadioButtonId)
                val mode = checkedView?.tag?.toString() ?: "allow"
                if (op.isNotEmpty()) {
                    runSetAppOp(op, mode)
                }
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private inner class DetailListAdapter : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@AppDetailActivity)
        private val colorOk = ContextCompat.getColor(this@AppDetailActivity, R.color.status_ok_fg)
        private val colorOff = ContextCompat.getColor(this@AppDetailActivity, R.color.status_off_fg)
        private val colorNeutral = ContextCompat.getColor(this@AppDetailActivity, R.color.status_neutral_fg)

        override fun getCount(): Int = if (showingAppOps) filteredAppOps.size else filteredPerms.size
        override fun getItem(position: Int): Any =
            if (showingAppOps) filteredAppOps[position] else filteredPerms[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: inflater.inflate(R.layout.item_permission_row, parent, false)
            val holder = (view.tag as? RowHolder) ?: RowHolder(
                card = view.findViewById(R.id.cardPermRow),
                tvTitle = view.findViewById(R.id.tvPermTitle),
                tvSubtitle = view.findViewById(R.id.tvPermSubtitle),
                tvState = view.findViewById(R.id.tvPermState),
                btnAction = view.findViewById(R.id.btnPermAction)
            ).also { view.tag = it }

            if (showingAppOps) {
                val item = filteredAppOps[position]
                val busy = item.opName in busyKeys
                holder.tvTitle.text = item.opName
                holder.tvSubtitle.text = if (item.isExplicitlySet) "Reported by cmd appops get" else "Standard AppOp"
                holder.tvState.text = "MODE: ${item.mode.uppercase(Locale.ROOT)}"
                holder.tvState.setTextColor(
                    when (item.mode.lowercase(Locale.ROOT)) {
                        "allow", "foreground" -> colorOk
                        "ignore", "deny" -> colorOff
                        else -> colorNeutral
                    }
                )
                holder.btnAction.isEnabled = !busy
                holder.card.isEnabled = !busy
                holder.btnAction.text = if (busy) "..." else "Mode"
                val opClick = View.OnClickListener {
                    if (item.opName !in busyKeys) showAppOpModeDialog(item)
                }
                holder.btnAction.setOnClickListener(opClick)
                holder.card.setOnClickListener(opClick)
            } else {
                val item = filteredPerms[position]
                val busy = item.name in busyKeys
                holder.tvTitle.text = item.shortName
                holder.tvSubtitle.text = item.name
                holder.tvState.text = "${item.protectionLabel} • ${if (item.isGranted) "GRANTED" else "NOT GRANTED"}"
                holder.tvState.setTextColor(if (item.isGranted) colorOk else colorOff)
                holder.btnAction.isEnabled = !busy
                holder.card.isEnabled = !busy
                holder.btnAction.text = when {
                    busy -> "..."
                    item.isGranted -> "Revoke"
                    else -> "Grant"
                }
                val clickAction = View.OnClickListener {
                    if (item.name !in busyKeys) runTogglePermission(item.name, !item.isGranted)
                }
                holder.btnAction.setOnClickListener(clickAction)
                holder.card.setOnClickListener(clickAction)
            }
            return view
        }
    }

    private data class RowHolder(
        val card: MaterialCardView,
        val tvTitle: TextView,
        val tvSubtitle: TextView,
        val tvState: TextView,
        val btnAction: Button
    )

    override fun onDestroy() {
        if (::etDetailSearch.isInitialized) {
            etDetailSearch.removeCallbacks(pendingFilterRunnable)
        }
        loadPkgJob?.cancel()
        loadAppOpsJob?.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PACKAGE_NAME = "extra_package_name"

        fun createIntent(context: Context, packageName: String): Intent {
            return Intent(context, AppDetailActivity::class.java).apply {
                putExtra(EXTRA_PACKAGE_NAME, packageName)
            }
        }
    }
}
