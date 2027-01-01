package anu.autotcpip

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class AutomationWifiSettingsActivity : AppCompatActivity() {

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAutomation: MaterialToolbar
    private lateinit var cbStartOnBoot: MaterialSwitch
    private lateinit var cbStartOnUiOpen: MaterialSwitch
    private lateinit var cbNotifyWhenDone: MaterialSwitch
    private lateinit var cbAutoDisableWirelessAfterTcpip: MaterialSwitch
    private lateinit var btnBatteryOptimization: Button
    private lateinit var cbAutoAllowDialog: MaterialSwitch
    private lateinit var cbAllowAnyWifi: MaterialSwitch
    private lateinit var tilTrustedWifi: TextInputLayout
    private lateinit var etTrustedWifi: EditText
    private lateinit var btnAddCurrentWifi: Button
    private lateinit var btnSaveTrustedWifi: Button
    private lateinit var btnToggleAccessibility: Button
    private lateinit var tvAccessibilityLastAction: TextView
    private lateinit var tvAutomationStatus: TextView
    private var accessibilityStateJob: Job? = null

    private val requestNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        tvAutomationStatus.text = if (granted) {
            "Status: Background notifications enabled."
        } else {
            "Status: Notification permission denied; background alerts won't appear until allowed."
        }
    }

    private val requestLocationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            fetchAndAddCurrentWifi()
        } else {
            tvAutomationStatus.text = "Status: Location permission denied. Checking local ADB fallback..."
            fetchAndAddCurrentWifi(skipPermissionPrompt = true)
        }
    }

    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val unrestricted = isIgnoringBatteryOptimizationsCompat()
        tvAutomationStatus.text = if (unrestricted) {
            "Status: Battery optimization disabled (Unrestricted)."
        } else {
            "Status: Battery optimization is still enabled."
        }
        refreshDynamicLabels()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_automation_wifi_settings)

        rootContainer = findViewById(R.id.automationRootContainer)
        toolbarAutomation = findViewById(R.id.toolbarAutomation)
        cbStartOnBoot = findViewById(R.id.cbStartOnBoot)
        cbStartOnUiOpen = findViewById(R.id.cbStartOnUiOpen)
        cbNotifyWhenDone = findViewById(R.id.cbNotifyWhenDone)
        cbAutoDisableWirelessAfterTcpip = findViewById(R.id.cbAutoDisableWirelessAfterTcpip)
        btnBatteryOptimization = findViewById(R.id.btnBatteryOptimization)
        cbAutoAllowDialog = findViewById(R.id.cbAutoAllowDialog)
        cbAllowAnyWifi = findViewById(R.id.cbAllowAnyWifi)
        tilTrustedWifi = findViewById(R.id.tilTrustedWifi)
        etTrustedWifi = findViewById(R.id.etTrustedWifi)
        btnAddCurrentWifi = findViewById(R.id.btnAddCurrentWifi)
        btnSaveTrustedWifi = findViewById(R.id.btnSaveTrustedWifi)
        btnToggleAccessibility = findViewById(R.id.btnToggleAccessibility)
        tvAccessibilityLastAction = findViewById(R.id.tvAccessibilityLastAction)
        tvAutomationStatus = findViewById(R.id.tvAutomationStatus)

        toolbarAutomation.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()
        loadPreferences()

        cbStartOnBoot.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setStartOnBootEnabled(this, isChecked)
            tvAutomationStatus.text = "Status: Start on boot ${if (isChecked) "enabled" else "disabled"}."
        }
        cbStartOnUiOpen.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setStartOnUiOpenEnabled(this, isChecked)
            tvAutomationStatus.text = "Status: Start when opening UI ${if (isChecked) "enabled" else "disabled"}."
        }
        cbNotifyWhenDone.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setNotifyWhenDoneEnabled(this, isChecked)
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvAutomationStatus.text =
                    "Status: Background tcpip 5555 notifications ${if (isChecked) "enabled" else "disabled"}."
            }
        }
        cbAutoDisableWirelessAfterTcpip.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setAutoDisableWirelessAfterTcpipEnabled(this, isChecked)
            tvAutomationStatus.text = if (isChecked) {
                "Status: Wireless debugging will automatically turn off once TCP port 5555 is verified open."
            } else {
                "Status: Wireless debugging will stay in its current state after port 5555 opens."
            }
        }
        btnBatteryOptimization.setOnClickListener { onBatteryOptimizationClicked() }

        cbAutoAllowDialog.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setAutoAllowDialogEnabled(this, isChecked)
            if (isChecked &&
                !AdbConnectionManager.hasWriteSecureSettings(this) &&
                !AdbConnectionManager.isAccessibilityServiceEnabled(this)
            ) {
                showAppToast("Enable Accessibility service to auto-allow network prompts")
            }
        }
        cbAllowAnyWifi.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setAllowAnyWifi(this, isChecked)
            tilTrustedWifi.isEnabled = !isChecked
            etTrustedWifi.isEnabled = !isChecked
        }
        btnAddCurrentWifi.setOnClickListener { onAddCurrentWifiClicked() }
        btnSaveTrustedWifi.setOnClickListener { saveTrustedWifiControls() }
        btnToggleAccessibility.setOnClickListener { toggleAccessibilityService() }
    }


    private fun loadPreferences() {
        cbStartOnBoot.isChecked = AppPrefs.isStartOnBootEnabled(this)
        cbStartOnUiOpen.isChecked = AppPrefs.isStartOnUiOpenEnabled(this)
        cbNotifyWhenDone.isChecked = AppPrefs.isNotifyWhenDoneEnabled(this)
        cbAutoDisableWirelessAfterTcpip.isChecked = AppPrefs.isAutoDisableWirelessAfterTcpipEnabled(this)
        cbAutoAllowDialog.isChecked = AppPrefs.isAutoAllowDialogEnabled(this)
        val allowAny = AppPrefs.isAllowAnyWifi(this)
        cbAllowAnyWifi.isChecked = allowAny
        etTrustedWifi.setText(AppPrefs.getTrustedWifiRaw(this))
        tilTrustedWifi.isEnabled = !allowAny
        etTrustedWifi.isEnabled = !allowAny
    }

    private fun refreshDynamicLabels() {
        val batteryUnrestricted = isIgnoringBatteryOptimizationsCompat()
        val a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)

        btnBatteryOptimization.text = if (batteryUnrestricted) {
            "Battery Optimization (Unrestricted)"
        } else {
            "Disable Battery Optimization"
        }
        btnToggleAccessibility.text = if (a11yEnabled) {
            "Disable Accessibility Helper"
        } else {
            "Enable Accessibility Helper"
        }
        tvAccessibilityLastAction.text =
            "Last accessibility action: ${AppPrefs.getLastAccessibilityAction(this)}"
    }


    @SuppressLint("BatteryLife")
    private fun onBatteryOptimizationClicked() {
        if (!isIgnoringBatteryOptimizationsCompat()) {
            val requestIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            if (runCatching { batteryOptLauncher.launch(requestIntent) }.isSuccess) {
                return
            }
        }

        val appDetailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        runCatching { batteryOptLauncher.launch(appDetailsIntent) }
            .onFailure {
                runCatching {
                    batteryOptLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
    }

    private fun onAddCurrentWifiClicked() {
        val hasLocationPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasLocationPerm) {
            requestLocationPerm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        fetchAndAddCurrentWifi()
    }

    private fun fetchAndAddCurrentWifi(skipPermissionPrompt: Boolean = false) {
        btnAddCurrentWifi.isEnabled = false
        tvAutomationStatus.text = "Status: Reading current Wi-Fi SSID..."

        lifecycleScope.launch {
            val result = WifiNetworkHelper.getCurrentWifiSsid(this@AutomationWifiSettingsActivity)
            if (isFinishing || isDestroyed) return@launch
            btnAddCurrentWifi.isEnabled = true

            when (result) {
                is CurrentWifiSsidResult.Found -> {
                    val ssid = result.ssid
                    val currentLines = etTrustedWifi.text.toString()
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toMutableList()

                    val alreadyPresent = currentLines.any {
                        it.trim('"').equals(ssid, ignoreCase = true)
                    }

                    if (alreadyPresent) {
                        tvAutomationStatus.text = "Status: \"$ssid\" is already in the trusted Wi-Fi list."
                    } else {
                        currentLines.add(ssid)
                        val updatedText = currentLines.joinToString("\n")
                        etTrustedWifi.setText(updatedText)
                        AppPrefs.setTrustedWifiRaw(this@AutomationWifiSettingsActivity, updatedText)
                        tvAutomationStatus.text = "Status: Added \"$ssid\" to trusted Wi-Fi list and saved."
                    }
                }
                CurrentWifiSsidResult.NotOnWifi -> {
                    tvAutomationStatus.text = "Status: Not currently connected to Wi-Fi."
                }
                CurrentWifiSsidResult.PermissionRequired -> {
                    if (!skipPermissionPrompt) {
                        requestLocationPerm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                    } else {
                        tvAutomationStatus.text =
                            "Status: Location permission required to read Wi-Fi SSID (or enter it manually)."
                    }
                }
                CurrentWifiSsidResult.LocationDisabled -> {
                    tvAutomationStatus.text =
                        "Status: Turn on device Location temporarily to read Wi-Fi SSID (or enter it manually)."
                }
                is CurrentWifiSsidResult.Unavailable -> {
                    tvAutomationStatus.text = "Status: ${result.reason}"
                }
            }
        }
    }

    private fun saveTrustedWifiControls() {
        AppPrefs.setAutoAllowDialogEnabled(this, cbAutoAllowDialog.isChecked)
        AppPrefs.setAllowAnyWifi(this, cbAllowAnyWifi.isChecked)
        AppPrefs.setTrustedWifiRaw(this, etTrustedWifi.text.toString())

        val count = AppPrefs.getTrustedWifiEntries(this).size
        tvAutomationStatus.text = if (cbAllowAnyWifi.isChecked) {
            "Status: Saved Wi-Fi rules (allow any Wi-Fi network)."
        } else {
            "Status: Saved Wi-Fi rules ($count trusted network(s))."
        }
        refreshDynamicLabels()
    }

    private fun toggleAccessibilityService() {
        val currentlyEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)
        if (AdbConnectionManager.hasWriteSecureSettings(this)) {
            val targetState = !currentlyEnabled
            val disabledAutoManage = targetState &&
                DebuggingGuardManager.isAutoManageAccessibilityEnabled(this) &&
                !DebuggingGuardManager.isAccessibilityServiceNeeded(this)
            if (disabledAutoManage) {
                DebuggingGuardManager.setAutoManageAccessibilityEnabled(this, false)
            }
            val ok = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(this, targetState)
            if (ok) {
                val msg = when {
                    disabledAutoManage ->
                        "Accessibility service enabled (auto-manage turned off so it stays active)."
                    targetState -> "Accessibility service enabled."
                    else -> "Accessibility service disabled."
                }
                showAppToast(msg, longDuration = false)
                tvAutomationStatus.text = "Status: $msg"
                refreshDynamicLabels()
                return
            }
        }

        val serviceLabel = getString(R.string.accessibility_service_label)
        showAppToast(
            if (currentlyEnabled) {
                "Disable \"$serviceLabel\" in Accessibility"
            } else {
                "Enable \"$serviceLabel\" in Accessibility"
            }
        )
        tvAutomationStatus.text = "Status: Opening Accessibility settings ($serviceLabel)."
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }


    override fun onStart() {
        super.onStart()
        accessibilityStateJob?.cancel()
        accessibilityStateJob = lifecycleScope.launch {
            DebuggingGuardManager.accessibilityConnected.drop(1).collect {
                if (!isFinishing && !isDestroyed) {
                    refreshDynamicLabels()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDynamicLabels()
    }

    override fun onStop() {
        accessibilityStateJob?.cancel()
        accessibilityStateJob = null
        super.onStop()
    }
}
