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
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch

class InstallerSettingsActivity : AppCompatActivity() {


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
    private var updatingUi: Boolean = false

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
            if (updatingUi) return@setOnCheckedChangeListener
            val ok = AppPrefs.setPackageInstallerEnabled(this, isChecked)
            tvInstallerSettingsStatus.text = if (ok) {
                "Status: System package installer ${if (isChecked) "enabled" else "disabled"}."
            } else {
                "Status: Failed updating package installer registration."
            }
        }
        cbInstallerSkipUi.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerSkipUi(this, isChecked)
            updateSkipUiControlsVisibility()
            if (isChecked &&
                AppPrefs.isInstallerSkipUiShowNotifications(this) &&
                !AdbConnectionManager.hasNotificationPermission(this)
            ) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvInstallerSettingsStatus.text =
                    "Status: Skip installer UI ${if (isChecked) "enabled" else "disabled"}."
            }
        }
        cbInstallerSkipUiShowNotifications.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerSkipUiShowNotifications(this, isChecked)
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
            if (updatingUi) return@setOnCheckedChangeListener
            val allPackages = checkedId == R.id.rbSkipUiAllPackages
            AppPrefs.setInstallerSkipUiAllPackages(this, allPackages)
            updateSkipUiControlsVisibility()
            tvInstallerSettingsStatus.text = if (allPackages) {
                "Status: Skip UI set to all packages."
            } else {
                val count = AppPrefs.getInstallerSkipUiPackages(this).size
                "Status: Skip UI set to selected packages only ($count selected)."
            }
        }
        btnSelectSkipUiPackages.setOnClickListener { openSkipUiPackagePickerDialog() }

        cbInstallerSessionFallback.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerSessionFallbackEnabled(this, isChecked)
            tvInstallerSettingsStatus.text =
                "Status: Android PackageInstaller fallback ${if (isChecked) "enabled" else "disabled"}."
        }
        cbInstallerIpcBridge.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerIpcBridgeEnabled(this, isChecked)
            updateIpcBridgeHint()
            tvInstallerSettingsStatus.text = if (isChecked) {
                "Status: Background IPC bridge enabled (anu.autotcpip.action.BIND_SILENT_INSTALLER)."
            } else {
                "Status: Background IPC bridge disabled."
            }
        }
        cbInstallerUsePlayStore.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerUsePlayStore(this, isChecked)
            tvInstallerSettingsStatus.text =
                "Status: Installer package ${if (isChecked) "set to Google Play Store (-i com.android.vending)" else "left as default"}."
        }
        cbInstallerAllowDowngrade.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerAllowDowngrade(this, isChecked)
        }
        cbInstallerAllowTest.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerAllowTest(this, isChecked)
        }
        cbInstallerGrantPerms.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerGrantPerms(this, isChecked)
        }
        cbInstallerBypassLowSdk.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setInstallerBypassLowSdk(this, isChecked)
        }
        btnInstallPackageFile.setOnClickListener {
            pickPackageFilesLauncher.launch(arrayOf("*/*"))
        }
    }


    private fun loadPreferences() {
        updatingUi = true
        cbEnablePackageInstaller.isChecked = AppPrefs.isPackageInstallerEnabled(this)
        cbInstallerSkipUi.isChecked = AppPrefs.isInstallerSkipUi(this)
        cbInstallerSkipUiShowNotifications.isChecked = AppPrefs.isInstallerSkipUiShowNotifications(this)
        if (AppPrefs.isInstallerSkipUiAllPackages(this)) {
            rbSkipUiAllPackages.isChecked = true
        } else {
            rbSkipUiSelectedPackages.isChecked = true
        }
        updateSkipUiControlsVisibility()
        cbInstallerSessionFallback.isChecked = AppPrefs.isInstallerSessionFallbackEnabled(this)
        cbInstallerIpcBridge.isChecked = AppPrefs.isInstallerIpcBridgeEnabled(this)
        updateIpcBridgeHint()
        cbInstallerUsePlayStore.isChecked = AppPrefs.isInstallerUsePlayStore(this)
        cbInstallerAllowDowngrade.isChecked = AppPrefs.isInstallerAllowDowngrade(this)
        cbInstallerAllowTest.isChecked = AppPrefs.isInstallerAllowTest(this)
        cbInstallerGrantPerms.isChecked = AppPrefs.isInstallerGrantPerms(this)
        cbInstallerBypassLowSdk.isChecked = AppPrefs.isInstallerBypassLowSdk(this)
        updatingUi = false
    }

    override fun onResume() {
        super.onResume()
        loadPreferences()
    }

    private fun updateIpcBridgeHint() {
        val enabled = AppPrefs.isInstallerIpcBridgeEnabled(this)
        tvInstallerIpcHint.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) return
        val restricted = AppPrefs.isInstallerSkipUi(this) &&
            !AppPrefs.isInstallerSkipUiAllPackages(this)
        tvInstallerIpcHint.text = if (restricted) {
            "Action: ${SilentInstallBridgeService.ACTION_BIND_SILENT_INSTALLER}\nAllowed callers: Skip UI selected packages only."
        } else {
            "Action: ${SilentInstallBridgeService.ACTION_BIND_SILENT_INSTALLER}\nAllowed callers: Any bound app (restrict via Skip UI → Selected packages)."
        }
    }

    private fun updateSkipUiControlsVisibility() {
        val skipUi = AppPrefs.isInstallerSkipUi(this)
        val allPackages = AppPrefs.isInstallerSkipUiAllPackages(this)
        llSkipUiScope.visibility = if (skipUi) View.VISIBLE else View.GONE
        llSkipUiSelectedControls.visibility = if (skipUi && !allPackages) View.VISIBLE else View.GONE

        val selected = AppPrefs.getInstallerSkipUiPackages(this).sorted()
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
            scope = lifecycleScope,
            title = "Skip UI Packages",
            initialSelected = AppPrefs.getInstallerSkipUiPackages(this),
            excludeSelf = false,
            itemUnit = "package(s)",
            invalidPackageHint = "Enter a valid package name (for example, dev.imranr.obtainium).",
            onLoadingChanged = { loading ->
                btnSelectSkipUiPackages.isEnabled = !loading
                if (loading) tvInstallerSettingsStatus.text = "Status: Loading installed applications..."
            },
            onSave = { selected ->
                AppPrefs.setInstallerSkipUiPackages(this, selected)
                updateSkipUiControlsVisibility()
                tvInstallerSettingsStatus.text = "Status: Saved ${selected.size} Skip UI package(s)."
            }
        )
    }


}
