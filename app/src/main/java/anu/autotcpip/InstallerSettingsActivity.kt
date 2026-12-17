package anu.autotcpip

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.TextViewCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class InstallerSettingsActivity : AppCompatActivity() {

    private data class InstalledAppEntry(
        val packageName: String,
        val label: String,
        val isSystemApp: Boolean
    )

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarInstallerSettings: MaterialToolbar
    private lateinit var cbEnablePackageInstaller: MaterialSwitch
    private lateinit var cbInstallerSkipUi: MaterialSwitch
    private lateinit var llSkipUiScope: LinearLayout
    private lateinit var cbInstallerSkipUiShowNotifications: MaterialSwitch
    private lateinit var rgSkipUiMode: RadioGroup
    private lateinit var rbSkipUiAllPackages: RadioButton
    private lateinit var rbSkipUiSelectedPackages: RadioButton
    private lateinit var llSkipUiSelectedControls: LinearLayout
    private lateinit var tvSkipUiSelectedSummary: TextView
    private lateinit var btnSelectSkipUiPackages: Button
    private lateinit var cbInstallerSessionFallback: MaterialSwitch
    private lateinit var cbInstallerIpcBridge: MaterialSwitch
    private lateinit var tvInstallerIpcHint: TextView
    private lateinit var cbInstallerUsePlayStore: MaterialSwitch
    private lateinit var cbInstallerAllowDowngrade: MaterialSwitch
    private lateinit var cbInstallerAllowTest: MaterialSwitch
    private lateinit var cbInstallerGrantPerms: MaterialSwitch
    private lateinit var cbInstallerBypassLowSdk: MaterialSwitch
    private lateinit var btnInstallPackageFile: Button
    private lateinit var tvInstallerSettingsStatus: TextView

    private val requestNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        tvInstallerSettingsStatus.text = if (granted) {
            "Status: Notifications enabled for Skip UI installs."
        } else {
            "Status: Notification permission denied; Skip UI alerts won't appear until allowed."
        }
    }

    private val pickPackageFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        startActivity(PackageInstallerActivity.createIntent(this, ArrayList(uris)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_installer_settings)

        rootContainer = findViewById(R.id.installerSettingsRootContainer)
        toolbarInstallerSettings = findViewById(R.id.toolbarInstallerSettings)
        cbEnablePackageInstaller = findViewById(R.id.cbEnablePackageInstaller)
        cbInstallerSkipUi = findViewById(R.id.cbInstallerSkipUi)
        llSkipUiScope = findViewById(R.id.llSkipUiScope)
        cbInstallerSkipUiShowNotifications = findViewById(R.id.cbInstallerSkipUiShowNotifications)
        rgSkipUiMode = findViewById(R.id.rgSkipUiMode)
        rbSkipUiAllPackages = findViewById(R.id.rbSkipUiAllPackages)
        rbSkipUiSelectedPackages = findViewById(R.id.rbSkipUiSelectedPackages)
        llSkipUiSelectedControls = findViewById(R.id.llSkipUiSelectedControls)
        tvSkipUiSelectedSummary = findViewById(R.id.tvSkipUiSelectedSummary)
        btnSelectSkipUiPackages = findViewById(R.id.btnSelectSkipUiPackages)
        cbInstallerSessionFallback = findViewById(R.id.cbInstallerSessionFallback)
        cbInstallerIpcBridge = findViewById(R.id.cbInstallerIpcBridge)
        tvInstallerIpcHint = findViewById(R.id.tvInstallerIpcHint)
        cbInstallerUsePlayStore = findViewById(R.id.cbInstallerUsePlayStore)
        cbInstallerAllowDowngrade = findViewById(R.id.cbInstallerAllowDowngrade)
        cbInstallerAllowTest = findViewById(R.id.cbInstallerAllowTest)
        cbInstallerGrantPerms = findViewById(R.id.cbInstallerGrantPerms)
        cbInstallerBypassLowSdk = findViewById(R.id.cbInstallerBypassLowSdk)
        btnInstallPackageFile = findViewById(R.id.btnInstallPackageFile)
        tvInstallerSettingsStatus = findViewById(R.id.tvInstallerSettingsStatus)

        toolbarInstallerSettings.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        cbInstallerBypassLowSdk.visibility =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) View.VISIBLE else View.GONE

        loadPreferences()

        cbEnablePackageInstaller.setOnCheckedChangeListener { _, isChecked ->
            val ok = AdbConnectionManager.setPackageInstallerEnabled(this, isChecked)
            tvInstallerSettingsStatus.text = if (ok) {
                "Status: System package installer ${if (isChecked) "enabled" else "disabled"}."
            } else {
                "Status: Failed updating package installer registration."
            }
        }
        cbInstallerSkipUi.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerSkipUi(this, isChecked)
            updateSkipUiControlsVisibility()
            if (isChecked &&
                AdbConnectionManager.isInstallerSkipUiShowNotifications(this) &&
                !AdbConnectionManager.hasNotificationPermission(this)
            ) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvInstallerSettingsStatus.text =
                    "Status: Skip installer UI ${if (isChecked) "enabled" else "disabled"}."
            }
        }
        cbInstallerSkipUiShowNotifications.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerSkipUiShowNotifications(this, isChecked)
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvInstallerSettingsStatus.text = if (isChecked) {
                    "Status: Skip UI notifications enabled (progress & result)."
                } else {
                    "Status: Skip UI notifications disabled (silent background install)."
                }
            }
        }
        rgSkipUiMode.setOnCheckedChangeListener { _, checkedId ->
            val allPackages = checkedId == R.id.rbSkipUiAllPackages
            AdbConnectionManager.setInstallerSkipUiAllPackages(this, allPackages)
            updateSkipUiControlsVisibility()
            tvInstallerSettingsStatus.text = if (allPackages) {
                "Status: Skip UI set to all packages."
            } else {
                val count = AdbConnectionManager.getInstallerSkipUiPackages(this).size
                "Status: Skip UI set to selected packages only ($count selected)."
            }
        }
        btnSelectSkipUiPackages.setOnClickListener { openSkipUiPackagePickerDialog() }

        cbInstallerSessionFallback.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerSessionFallbackEnabled(this, isChecked)
            tvInstallerSettingsStatus.text =
                "Status: Android PackageInstaller fallback ${if (isChecked) "enabled" else "disabled"}."
        }
        cbInstallerIpcBridge.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerIpcBridgeEnabled(this, isChecked)
            updateIpcBridgeHint()
            tvInstallerSettingsStatus.text = if (isChecked) {
                "Status: Background IPC bridge enabled (anu.autotcpip.action.BIND_SILENT_INSTALLER)."
            } else {
                "Status: Background IPC bridge disabled."
            }
        }
        cbInstallerUsePlayStore.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerUsePlayStore(this, isChecked)
            tvInstallerSettingsStatus.text =
                "Status: Installer package ${if (isChecked) "set to Google Play Store (-i com.android.vending)" else "left as default"}."
        }
        cbInstallerAllowDowngrade.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerAllowDowngrade(this, isChecked)
        }
        cbInstallerAllowTest.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerAllowTest(this, isChecked)
        }
        cbInstallerGrantPerms.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerGrantPerms(this, isChecked)
        }
        cbInstallerBypassLowSdk.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerBypassLowSdk(this, isChecked)
        }
        btnInstallPackageFile.setOnClickListener {
            pickPackageFilesLauncher.launch(arrayOf("*/*"))
        }
    }


    private fun loadPreferences() {
        cbEnablePackageInstaller.isChecked = AdbConnectionManager.isPackageInstallerEnabled(this)
        cbInstallerSkipUi.isChecked = AdbConnectionManager.isInstallerSkipUi(this)
        cbInstallerSkipUiShowNotifications.isChecked = AdbConnectionManager.isInstallerSkipUiShowNotifications(this)
        if (AdbConnectionManager.isInstallerSkipUiAllPackages(this)) {
            rbSkipUiAllPackages.isChecked = true
        } else {
            rbSkipUiSelectedPackages.isChecked = true
        }
        updateSkipUiControlsVisibility()
        cbInstallerSessionFallback.isChecked = AdbConnectionManager.isInstallerSessionFallbackEnabled(this)
        cbInstallerIpcBridge.isChecked = AdbConnectionManager.isInstallerIpcBridgeEnabled(this)
        updateIpcBridgeHint()
        cbInstallerUsePlayStore.isChecked = AdbConnectionManager.isInstallerUsePlayStore(this)
        cbInstallerAllowDowngrade.isChecked = AdbConnectionManager.isInstallerAllowDowngrade(this)
        cbInstallerAllowTest.isChecked = AdbConnectionManager.isInstallerAllowTest(this)
        cbInstallerGrantPerms.isChecked = AdbConnectionManager.isInstallerGrantPerms(this)
        cbInstallerBypassLowSdk.isChecked = AdbConnectionManager.isInstallerBypassLowSdk(this)
    }

    private fun updateIpcBridgeHint() {
        val enabled = AdbConnectionManager.isInstallerIpcBridgeEnabled(this)
        tvInstallerIpcHint.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) return
        val restricted = AdbConnectionManager.isInstallerSkipUi(this) &&
            !AdbConnectionManager.isInstallerSkipUiAllPackages(this)
        tvInstallerIpcHint.text = if (restricted) {
            "Action: ${SilentInstallBridgeService.ACTION_BIND_SILENT_INSTALLER}\nAllowed callers: Skip UI selected packages only."
        } else {
            "Action: ${SilentInstallBridgeService.ACTION_BIND_SILENT_INSTALLER}\nAllowed callers: Any bound app (restrict via Skip UI → Selected packages)."
        }
    }

    private fun updateSkipUiControlsVisibility() {
        val skipUi = AdbConnectionManager.isInstallerSkipUi(this)
        val allPackages = AdbConnectionManager.isInstallerSkipUiAllPackages(this)
        llSkipUiScope.visibility = if (skipUi) View.VISIBLE else View.GONE
        llSkipUiSelectedControls.visibility = if (skipUi && !allPackages) View.VISIBLE else View.GONE

        val selected = AdbConnectionManager.getInstallerSkipUiPackages(this).sorted()
        updateIpcBridgeHint()
        tvSkipUiSelectedSummary.text = if (selected.isEmpty()) {
            "Selected packages: None (tap Select Packages to pick apps)"
        } else {
            val preview = selected.take(4).joinToString(", ")
            val more = if (selected.size > 4) " +${selected.size - 4} more" else ""
            "Selected packages (${selected.size}): $preview$more"
        }
        btnSelectSkipUiPackages.text = if (selected.isEmpty()) {
            "Select Packages..."
        } else {
            "Select Packages (${selected.size} selected)"
        }
    }

    private fun openSkipUiPackagePickerDialog() {
        btnSelectSkipUiPackages.isEnabled = false
        tvInstallerSettingsStatus.text = "Status: Loading installed packages..."

        uiScope.launch {
            val selectedSet = AdbConnectionManager.getInstallerSkipUiPackages(this@InstallerSettingsActivity)
                .toMutableSet()

            val allApps = withContext(Dispatchers.IO) {
                loadInstalledAppsForPicker(selectedSet)
            }
            btnSelectSkipUiPackages.isEnabled = true

            if (isFinishing || isDestroyed) return@launch

            val dp = resources.displayMetrics.density
            fun dpPx(v: Int): Int = (v * dp).toInt()

            val container = LinearLayout(this@InstallerSettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpPx(18), dpPx(12), dpPx(18), dpPx(4))
            }

            val etSearch = EditText(this@InstallerSettingsActivity).apply {
                hint = "Search apps or type a package name"
                isSingleLine = true
            }
            container.addView(etSearch)

            val cbShowSystem = CheckBox(this@InstallerSettingsActivity).apply {
                text = "Show system apps"
                isChecked = false
            }
            container.addView(cbShowSystem)

            val actionsRow = LinearLayout(this@InstallerSettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpPx(4), 0, dpPx(4))
            }
            fun makeRowButton(label: String): MaterialButton {
                return MaterialButton(
                    this@InstallerSettingsActivity,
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
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )

            val tvCount = TextView(this@InstallerSettingsActivity).apply {
                textSize = 12f
                setPadding(0, dpPx(4), 0, dpPx(6))
            }
            container.addView(tvCount)

            val listView = ListView(this@InstallerSettingsActivity).apply {
                choiceMode = ListView.CHOICE_MODE_MULTIPLE
            }
            container.addView(
                listView,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpPx(320))
            )

            val workingApps = allApps.toMutableList()
            var displayedEntries: List<InstalledAppEntry> = emptyList()

            fun updateCountLabel() {
                tvCount.text = "Selected: ${selectedSet.size} package(s)"
            }

            fun refreshList() {
                val query = etSearch.text.toString().trim().lowercase(Locale.getDefault())
                val includeSystem = cbShowSystem.isChecked

                displayedEntries = workingApps
                    .filter { entry ->
                        val visibleByType = includeSystem || !entry.isSystemApp || entry.packageName in selectedSet
                        val visibleByQuery = query.isEmpty() ||
                            entry.label.lowercase(Locale.getDefault()).contains(query) ||
                            entry.packageName.lowercase(Locale.ROOT).contains(query)
                        visibleByType && visibleByQuery
                    }
                    .sortedWith(
                        compareByDescending<InstalledAppEntry> { it.packageName in selectedSet }
                            .thenBy { it.label.lowercase(Locale.getDefault()) }
                            .thenBy { it.packageName }
                    )

                val displayLabels = displayedEntries.map { "${it.label}\n${it.packageName}" }
                listView.adapter = ArrayAdapter(
                    this@InstallerSettingsActivity,
                    android.R.layout.simple_list_item_multiple_choice,
                    displayLabels
                )
                for (i in displayedEntries.indices) {
                    listView.setItemChecked(i, displayedEntries[i].packageName in selectedSet)
                }
                updateCountLabel()
            }

            listView.setOnItemClickListener { _, _, position, _ ->
                val item = displayedEntries.getOrNull(position) ?: return@setOnItemClickListener
                if (listView.isItemChecked(position)) {
                    selectedSet.add(item.packageName)
                } else {
                    selectedSet.remove(item.packageName)
                }
                updateCountLabel()
            }

            etSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    refreshList()
                }
            })

            cbShowSystem.setOnCheckedChangeListener { _, _ -> refreshList() }

            btnSelectVisible.setOnClickListener {
                for (i in displayedEntries.indices) {
                    selectedSet.add(displayedEntries[i].packageName)
                    listView.setItemChecked(i, true)
                }
                updateCountLabel()
            }

            btnClearAll.setOnClickListener {
                selectedSet.clear()
                for (i in displayedEntries.indices) {
                    listView.setItemChecked(i, false)
                }
                updateCountLabel()
            }

            btnAddCustom.setOnClickListener {
                val typed = etSearch.text.toString().trim()
                val validPkg = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""").matches(typed)
                if (!validPkg) {
                    Toast.makeText(
                        applicationContext,
                        "Enter a valid package name (e.g. com.example.app)",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                selectedSet.add(typed)
                if (workingApps.none { it.packageName.equals(typed, ignoreCase = true) }) {
                    workingApps.add(
                        InstalledAppEntry(
                            packageName = typed,
                            label = "$typed (custom)",
                            isSystemApp = false
                        )
                    )
                }
                etSearch.text.clear()
                refreshList()
            }

            refreshList()

            MaterialAlertDialogBuilder(this@InstallerSettingsActivity)
                .setTitle("Skip UI Packages")
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    AdbConnectionManager.setInstallerSkipUiPackages(this@InstallerSettingsActivity, selectedSet)
                    updateSkipUiControlsVisibility()
                    tvInstallerSettingsStatus.text = "Status: Saved ${selectedSet.size} Skip-UI package(s)."
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun loadInstalledAppsForPicker(preselected: Set<String>): List<InstalledAppEntry> {
        val pm = packageManager
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        val byPkg = LinkedHashMap<String, InstalledAppEntry>()
        for (app in installed) {
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            val label = runCatching { pm.getApplicationLabel(app).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: app.packageName
            byPkg[app.packageName] = InstalledAppEntry(
                packageName = app.packageName,
                label = label,
                isSystemApp = isSystem
            )
        }

        for (pkg in preselected) {
            if (!byPkg.containsKey(pkg)) {
                byPkg[pkg] = InstalledAppEntry(
                    packageName = pkg,
                    label = "$pkg (not installed)",
                    isSystemApp = false
                )
            }
        }

        return byPkg.values.toList()
    }

    override fun onStart() {
        super.onStart()
        MainActivity.onUiActivityStarted()
    }

    override fun onStop() {
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
