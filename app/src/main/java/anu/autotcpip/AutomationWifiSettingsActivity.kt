package anu.autotcpip

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AutomationWifiSettingsActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAutomation: MaterialToolbar
    private lateinit var cbStartOnBoot: MaterialSwitch
    private lateinit var cbStartOnUiOpen: MaterialSwitch
    private lateinit var cbNotifyWhenDone: MaterialSwitch
    private lateinit var btnBatteryOptimization: Button
    private lateinit var cbAutoAllowDialog: MaterialSwitch
    private lateinit var cbAllowAnyWifi: MaterialSwitch
    private lateinit var etTrustedWifi: EditText
    private lateinit var btnAddCurrentWifi: Button
    private lateinit var btnSaveTrustedWifi: Button
    private lateinit var btnToggleAccessibility: Button
    private lateinit var tvAccessibilityLastAction: TextView
    private lateinit var tvAutomationStatus: TextView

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
        val unrestricted = isIgnoringBatteryOptimizations()
        tvAutomationStatus.text = if (unrestricted) {
            "Status: Battery optimization disabled (Unrestricted)."
        } else {
            "Status: Battery optimization is still enabled."
        }
        refreshDynamicLabels()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_automation_wifi_settings)

        rootContainer = findViewById(R.id.automationRootContainer)
        toolbarAutomation = findViewById(R.id.toolbarAutomation)
        cbStartOnBoot = findViewById(R.id.cbStartOnBoot)
        cbStartOnUiOpen = findViewById(R.id.cbStartOnUiOpen)
        cbNotifyWhenDone = findViewById(R.id.cbNotifyWhenDone)
        btnBatteryOptimization = findViewById(R.id.btnBatteryOptimization)
        cbAutoAllowDialog = findViewById(R.id.cbAutoAllowDialog)
        cbAllowAnyWifi = findViewById(R.id.cbAllowAnyWifi)
        etTrustedWifi = findViewById(R.id.etTrustedWifi)
        btnAddCurrentWifi = findViewById(R.id.btnAddCurrentWifi)
        btnSaveTrustedWifi = findViewById(R.id.btnSaveTrustedWifi)
        btnToggleAccessibility = findViewById(R.id.btnToggleAccessibility)
        tvAccessibilityLastAction = findViewById(R.id.tvAccessibilityLastAction)
        tvAutomationStatus = findViewById(R.id.tvAutomationStatus)

        toolbarAutomation.setNavigationOnClickListener { finish() }
        applySystemBarInsets()
        loadPreferences()

        cbStartOnBoot.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setStartOnBootEnabled(this, isChecked)
            tvAutomationStatus.text = "Status: Start on boot ${if (isChecked) "enabled" else "disabled"}."
        }
        cbStartOnUiOpen.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setStartOnUiOpenEnabled(this, isChecked)
            tvAutomationStatus.text = "Status: Start when opening UI ${if (isChecked) "enabled" else "disabled"}."
        }
        cbNotifyWhenDone.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setNotifyWhenDoneEnabled(this, isChecked)
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvAutomationStatus.text =
                    "Status: Background tcpip 5555 notifications ${if (isChecked) "enabled" else "disabled"}."
            }
        }
        btnBatteryOptimization.setOnClickListener { onBatteryOptimizationClicked() }

        cbAutoAllowDialog.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setAutoAllowDialogEnabled(this, isChecked)
            if (isChecked &&
                !AdbConnectionManager.hasWriteSecureSettings(this) &&
                !AdbConnectionManager.isAccessibilityServiceEnabled(this)
            ) {
                showToast("Enable Accessibility service to auto-allow network prompts")
            }
        }
        cbAllowAnyWifi.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setAllowAnyWifi(this, isChecked)
            etTrustedWifi.isEnabled = !isChecked
        }
        btnAddCurrentWifi.setOnClickListener { onAddCurrentWifiClicked() }
        btnSaveTrustedWifi.setOnClickListener { saveTrustedWifiControls() }
        btnToggleAccessibility.setOnClickListener { toggleAccessibilityService() }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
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
        ViewCompat.requestApplyInsets(rootContainer)
    }

    private fun loadPreferences() {
        cbStartOnBoot.isChecked = AdbConnectionManager.isStartOnBootEnabled(this)
        cbStartOnUiOpen.isChecked = AdbConnectionManager.isStartOnUiOpenEnabled(this)
        cbNotifyWhenDone.isChecked = AdbConnectionManager.isNotifyWhenDoneEnabled(this)
        cbAutoAllowDialog.isChecked = AdbConnectionManager.isAutoAllowDialogEnabled(this)
        val allowAny = AdbConnectionManager.isAllowAnyWifi(this)
        cbAllowAnyWifi.isChecked = allowAny
        etTrustedWifi.setText(AdbConnectionManager.getTrustedWifiRaw(this))
        etTrustedWifi.isEnabled = !allowAny
    }

    private fun refreshDynamicLabels() {
        val batteryUnrestricted = isIgnoringBatteryOptimizations()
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
            "Last accessibility action: ${AdbConnectionManager.getLastAccessibilityAction(this)}"
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun onBatteryOptimizationClicked() {
        if (!isIgnoringBatteryOptimizations()) {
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

        uiScope.launch {
            val result = AdbConnectionManager.getCurrentWifiSsid(this@AutomationWifiSettingsActivity)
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
                        AdbConnectionManager.setTrustedWifiRaw(this@AutomationWifiSettingsActivity, updatedText)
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
        AdbConnectionManager.setAutoAllowDialogEnabled(this, cbAutoAllowDialog.isChecked)
        AdbConnectionManager.setAllowAnyWifi(this, cbAllowAnyWifi.isChecked)
        AdbConnectionManager.setTrustedWifiRaw(this, etTrustedWifi.text.toString())

        val count = AdbConnectionManager.getTrustedWifiEntries(this).size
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
            val ok = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(this, targetState)
            if (ok) {
                val msg = if (targetState) {
                    "Accessibility service enabled."
                } else {
                    "Accessibility service disabled."
                }
                showToast(msg, longDuration = false)
                tvAutomationStatus.text = "Status: $msg"
                refreshDynamicLabels()
                return
            }
        }

        val serviceLabel = getString(R.string.accessibility_service_label)
        showToast(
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

    private fun showToast(message: String, longDuration: Boolean = true) {
        Toast.makeText(
            applicationContext,
            message,
            if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        ).show()
    }

    override fun onStart() {
        super.onStart()
        MainActivity.onUiActivityStarted()
    }

    override fun onResume() {
        super.onResume()
        refreshDynamicLabels()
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
