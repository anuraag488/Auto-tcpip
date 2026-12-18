package anu.autotcpip

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class InstallerSettingsActivity : AppCompatActivity() {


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
        AppPackagePickerDialog.show(
            activity = this,
            scope = uiScope,
            title = "Skip UI Packages",
            initialSelected = AdbConnectionManager.getInstallerSkipUiPackages(this),
            excludeSelf = false,
            itemUnit = "package(s)",
            invalidPackageHint = "Enter a valid package name (for example, dev.imranr.obtainium).",
            onLoadingChanged = { loading ->
                btnSelectSkipUiPackages.isEnabled = !loading
                if (loading) tvInstallerSettingsStatus.text = "Status: Loading installed applications..."
            },
            onSave = { selected ->
                AdbConnectionManager.setInstallerSkipUiPackages(this, selected)
                updateSkipUiControlsVisibility()
                tvInstallerSettingsStatus.text = "Status: Saved ${selected.size} Skip UI package(s)."
            }
        )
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
