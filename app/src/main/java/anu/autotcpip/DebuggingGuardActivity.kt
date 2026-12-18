package anu.autotcpip

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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

class DebuggingGuardActivity : AppCompatActivity() {

    private data class InstalledAppEntry(
        val packageName: String,
        val label: String,
        val isSystemApp: Boolean
    )

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarDebugGuard: MaterialToolbar
    private lateinit var btnRefreshDebugStates: Button
    private lateinit var tvWriteSecureHint: TextView
    private lateinit var tvDevOptionsBadge: TextView
    private lateinit var btnToggleDevOptions: Button
    private lateinit var tvWirelessDebugBadge: TextView
    private lateinit var btnToggleWirelessDebug: Button
    private lateinit var tvUsbDebugBadge: TextView
    private lateinit var btnToggleUsbDebug: Button

    private lateinit var tvAuthTimeoutBadge: TextView
    private lateinit var swAutoDisableAuthTimeout: MaterialSwitch
    private lateinit var btnDisableAuthTimeoutNow: Button

    private lateinit var swDisableUsbDebugForApps: MaterialSwitch
    private lateinit var llUsbGuardAppsControls: LinearLayout
    private lateinit var tvUsbGuardAppsSummary: TextView
    private lateinit var btnSelectUsbGuardApps: Button
    private lateinit var swReenableUsbDebugScreenOff: MaterialSwitch

    private lateinit var tvA11yMonitorBadge: TextView
    private lateinit var swMonitorAccessibility: MaterialSwitch
    private lateinit var swAutoRestoreAccessibility: MaterialSwitch
    private lateinit var btnCheckA11yNow: Button
    private lateinit var btnOpenA11ySettings: Button

    private lateinit var tvGuardStatus: TextView

    private var updatingUi = false
    private var settingsObserver: ContentObserver? = null

    private val requestNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        tvGuardStatus.text = if (granted) {
            "Status: Notification permission granted for Accessibility alerts."
        } else {
            "Status: Notification permission denied; Accessibility alerts may not appear."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debugging_guard)

        rootContainer = findViewById(R.id.debugGuardRootContainer)
        toolbarDebugGuard = findViewById(R.id.toolbarDebugGuard)
        btnRefreshDebugStates = findViewById(R.id.btnRefreshDebugStates)
        tvWriteSecureHint = findViewById(R.id.tvWriteSecureHint)
        tvDevOptionsBadge = findViewById(R.id.tvDevOptionsBadge)
        btnToggleDevOptions = findViewById(R.id.btnToggleDevOptions)
        tvWirelessDebugBadge = findViewById(R.id.tvWirelessDebugBadge)
        btnToggleWirelessDebug = findViewById(R.id.btnToggleWirelessDebug)
        tvUsbDebugBadge = findViewById(R.id.tvUsbDebugBadge)
        btnToggleUsbDebug = findViewById(R.id.btnToggleUsbDebug)

        tvAuthTimeoutBadge = findViewById(R.id.tvAuthTimeoutBadge)
        swAutoDisableAuthTimeout = findViewById(R.id.swAutoDisableAuthTimeout)
        btnDisableAuthTimeoutNow = findViewById(R.id.btnDisableAuthTimeoutNow)

        swDisableUsbDebugForApps = findViewById(R.id.swDisableUsbDebugForApps)
        llUsbGuardAppsControls = findViewById(R.id.llUsbGuardAppsControls)
        tvUsbGuardAppsSummary = findViewById(R.id.tvUsbGuardAppsSummary)
        btnSelectUsbGuardApps = findViewById(R.id.btnSelectUsbGuardApps)
        swReenableUsbDebugScreenOff = findViewById(R.id.swReenableUsbDebugScreenOff)

        tvA11yMonitorBadge = findViewById(R.id.tvA11yMonitorBadge)
        swMonitorAccessibility = findViewById(R.id.swMonitorAccessibility)
        swAutoRestoreAccessibility = findViewById(R.id.swAutoRestoreAccessibility)
        btnCheckA11yNow = findViewById(R.id.btnCheckA11yNow)
        btnOpenA11ySettings = findViewById(R.id.btnOpenA11ySettings)

        tvGuardStatus = findViewById(R.id.tvGuardStatus)

        toolbarDebugGuard.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        DebuggingGuardManager.ensureStarted(applicationContext)

        btnRefreshDebugStates.setOnClickListener {
            refreshAllStates()
            tvGuardStatus.text = "Status: Refreshed."
        }

        btnToggleDevOptions.setOnClickListener {
            val target = !DebuggingGuardManager.isDeveloperOptionsEnabled(this)
            runToggleAction(btnToggleDevOptions) {
                DebuggingGuardManager.setDeveloperOptionsEnabled(this, target)
            }
        }

        btnToggleWirelessDebug.setOnClickListener {
            val target = !DebuggingGuardManager.isWirelessDebuggingEnabled(this)
            runToggleAction(btnToggleWirelessDebug) {
                DebuggingGuardManager.setWirelessDebuggingEnabled(this, target)
            }
        }

        btnToggleUsbDebug.setOnClickListener {
            val target = !DebuggingGuardManager.isUsbDebuggingEnabled(this)
            runToggleAction(btnToggleUsbDebug) {
                DebuggingGuardManager.setUsbDebuggingEnabled(this, target, triggeredByGuard = false)
            }
        }

        swAutoDisableAuthTimeout.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setAutoDisableAuthTimeoutEnabled(this, isChecked)
            tvGuardStatus.text = if (isChecked) {
                "Status: Auto-disable ADB authorization timeout enabled."
            } else {
                "Status: Auto-disable ADB authorization timeout disabled."
            }
            refreshAllStates()
        }

        btnDisableAuthTimeoutNow.setOnClickListener {
            runToggleAction(btnDisableAuthTimeoutNow) {
                DebuggingGuardManager.disableAdbAuthTimeoutNow(this, reason = "manual-button")
            }
        }

        swDisableUsbDebugForApps.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setDisableUsbDebugForSelectedAppsEnabled(this, isChecked)
            updateGuardControlsVisibility()
            if (isChecked && !AdbConnectionManager.isAccessibilityServiceEnabled(this)) {
                tvGuardStatus.text =
                    "Status: Guard enabled — enable Auto TCP/IP Accessibility Service below so foreground apps can be detected."
            } else {
                val count = DebuggingGuardManager.getUsbDebugGuardPackages(this).size
                tvGuardStatus.text = if (isChecked) {
                    "Status: USB debugging app guard enabled ($count app(s) selected)."
                } else {
                    "Status: USB debugging app guard disabled."
                }
            }
        }

        btnSelectUsbGuardApps.setOnClickListener { openUsbGuardAppPickerDialog() }

        swReenableUsbDebugScreenOff.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setReenableUsbDebugOnScreenOffEnabled(this, isChecked)
            tvGuardStatus.text = if (isChecked) {
                "Status: USB debugging will automatically re-enable when the screen turns off."
            } else {
                "Status: Screen-off USB debugging re-enable disabled."
            }
        }

        swMonitorAccessibility.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setMonitorAccessibilityEnabled(this, isChecked)
            updateMonitorControlsVisibility()
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvGuardStatus.text = if (isChecked) {
                    "Status: Accessibility Service monitor enabled (real-time + 15-min watchdog)."
                } else {
                    "Status: Accessibility Service monitor disabled."
                }
            }
            refreshAllStates()
        }

        swAutoRestoreAccessibility.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setAutoRestoreAccessibilityEnabled(this, isChecked)
            tvGuardStatus.text = if (isChecked) {
                "Status: Auto-restore via WRITE_SECURE_SETTINGS enabled."
            } else {
                "Status: Auto-restore disabled (monitor will alert via notification only)."
            }
        }

        btnCheckA11yNow.setOnClickListener {
            btnCheckA11yNow.isEnabled = false
            tvGuardStatus.text = "Status: Checking Accessibility Service..."
            uiScope.launch {
                val enabled = AdbConnectionManager.isAccessibilityServiceEnabled(this@DebuggingGuardActivity)
                val bound = WirelessAdbAccessibilityService.isConnected
                val msg = if (enabled && bound) {
                    DebuggingGuardManager.cancelAccessibilityAlertNotification(this@DebuggingGuardActivity)
                    "Accessibility Service is healthy and running."
                } else if (AdbConnectionManager.hasWriteSecureSettings(this@DebuggingGuardActivity)) {
                    val ok = DebuggingGuardManager.restoreAccessibilityService(
                        context = this@DebuggingGuardActivity,
                        bounceIfAlreadyListed = enabled && !bound,
                        reason = "manual-check"
                    )
                    if (ok) "Triggered Accessibility Service restore via WRITE_SECURE_SETTINGS."
                    else "Auto-restore failed; open Accessibility Settings manually."
                } else {
                    "Accessibility Service is not running and WRITE_SECURE_SETTINGS is not granted."
                }
                btnCheckA11yNow.isEnabled = true
                tvGuardStatus.text = "Status: $msg"
                refreshAllStates()
            }
        }

        btnOpenA11ySettings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure {
                showAppToast("Unable to open Accessibility Settings.", longDuration = false)
            }
        }

        registerLiveUiObserver()
        refreshAllStates()
    }

    private fun runToggleAction(
        button: Button,
        action: suspend () -> ToggleActionResult
    ) {
        button.isEnabled = false
        uiScope.launch {
            val res = action()
            button.isEnabled = true
            tvGuardStatus.text = "Status: ${res.message}"
            refreshAllStates()
        }
    }

    private fun registerLiveUiObserver() {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (!isFinishing && !isDestroyed) {
                    refreshAllStates()
                }
            }
        }
        settingsObserver = observer
        val uris = listOf(
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            Settings.Global.getUriFor(Settings.Global.ADB_ENABLED),
            Settings.Global.getUriFor("adb_wifi_enabled"),
            Settings.Global.getUriFor("adb_allowed_connection_time"),
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED)
        )
        for (u in uris) {
            runCatching { contentResolver.registerContentObserver(u, false, observer) }
        }
    }

    private fun stylePill(tv: TextView, text: String, ok: Boolean?) {
        tv.text = text
        when (ok) {
            true -> {
                tv.setBackgroundResource(R.drawable.bg_status_pill_ok)
                tv.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
            }
            false -> {
                tv.setBackgroundResource(R.drawable.bg_status_pill_off)
                tv.setTextColor(ContextCompat.getColor(this, R.color.status_off_fg))
            }
            null -> {
                tv.setBackgroundResource(R.drawable.bg_status_pill_neutral)
                tv.setTextColor(ContextCompat.getColor(this, R.color.status_neutral_fg))
            }
        }
    }

    private fun refreshAllStates() {
        val hasWss = AdbConnectionManager.hasWriteSecureSettings(this)
        tvWriteSecureHint.text = if (hasWss) {
            "WRITE_SECURE_SETTINGS: Granted (instant offline toggles active)"
        } else {
            "WRITE_SECURE_SETTINGS: Not granted (pair once to unlock offline toggles & auto-restore)"
        }

        val devOn = DebuggingGuardManager.isDeveloperOptionsEnabled(this)
        stylePill(tvDevOptionsBadge, if (devOn) "ENABLED" else "DISABLED", devOn)
        btnToggleDevOptions.text = if (devOn) "Disable" else "Enable"

        val wirelessOn = DebuggingGuardManager.isWirelessDebuggingEnabled(this)
        stylePill(tvWirelessDebugBadge, if (wirelessOn) "ENABLED" else "DISABLED", wirelessOn)
        btnToggleWirelessDebug.text = if (wirelessOn) "Disable" else "Enable"

        val usbOn = DebuggingGuardManager.isUsbDebuggingEnabled(this)
        stylePill(tvUsbDebugBadge, if (usbOn) "ENABLED" else "DISABLED", usbOn)
        btnToggleUsbDebug.text = if (usbOn) "Disable" else "Enable"

        val timeoutDisabled = DebuggingGuardManager.isAdbAuthTimeoutDisabled(this)
        stylePill(
            tvAuthTimeoutBadge,
            DebuggingGuardManager.formatAdbAuthTimeout(this).uppercase(Locale.ROOT),
            timeoutDisabled
        )

        val a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)
        val a11yBound = WirelessAdbAccessibilityService.isConnected
        when {
            a11yEnabled && a11yBound -> stylePill(tvA11yMonitorBadge, "RUNNING", true)
            a11yEnabled -> stylePill(tvA11yMonitorBadge, "NOT BOUND", null)
            else -> stylePill(tvA11yMonitorBadge, "DISABLED", false)
        }

        updatingUi = true
        swAutoDisableAuthTimeout.isChecked = DebuggingGuardManager.isAutoDisableAuthTimeoutEnabled(this)
        swDisableUsbDebugForApps.isChecked = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(this)
        swReenableUsbDebugScreenOff.isChecked = DebuggingGuardManager.isReenableUsbDebugOnScreenOffEnabled(this)
        swMonitorAccessibility.isChecked = DebuggingGuardManager.isMonitorAccessibilityEnabled(this)
        swAutoRestoreAccessibility.isChecked = DebuggingGuardManager.isAutoRestoreAccessibilityEnabled(this)
        updatingUi = false

        updateGuardControlsVisibility()
        updateMonitorControlsVisibility()
    }

    private fun updateGuardControlsVisibility() {
        val enabled = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(this)
        llUsbGuardAppsControls.visibility = if (enabled) View.VISIBLE else View.GONE
        val selected = DebuggingGuardManager.getUsbDebugGuardPackages(this).sorted()
        tvUsbGuardAppsSummary.text = if (selected.isEmpty()) {
            "Selected apps: None (tap Select Apps to pick banking/protected apps)"
        } else {
            val preview = selected.take(4).joinToString(", ")
            val more = if (selected.size > 4) " +${selected.size - 4} more" else ""
            "Selected apps (${selected.size}): $preview$more"
        }
    }

    private fun updateMonitorControlsVisibility() {
        val enabled = DebuggingGuardManager.isMonitorAccessibilityEnabled(this)
        swAutoRestoreAccessibility.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun openUsbGuardAppPickerDialog() {
        btnSelectUsbGuardApps.isEnabled = false
        tvGuardStatus.text = "Status: Loading installed applications..."

        uiScope.launch {
            val selectedSet = DebuggingGuardManager.getUsbDebugGuardPackages(this@DebuggingGuardActivity).toMutableSet()
            val allApps = withContext(Dispatchers.IO) {
                loadInstalledApps(selectedSet)
            }
            btnSelectUsbGuardApps.isEnabled = true
            if (isFinishing || isDestroyed) return@launch

            val dp = resources.displayMetrics.density
            fun dpPx(v: Int): Int = (v * dp).toInt()

            val container = LinearLayout(this@DebuggingGuardActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpPx(18), dpPx(12), dpPx(18), dpPx(4))
            }

            val etSearch = EditText(this@DebuggingGuardActivity).apply {
                hint = "Search apps or type a package name"
                isSingleLine = true
            }
            container.addView(etSearch)

            val cbShowSystem = CheckBox(this@DebuggingGuardActivity).apply {
                text = "Show system apps"
                isChecked = false
            }
            container.addView(cbShowSystem)

            val actionsRow = LinearLayout(this@DebuggingGuardActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpPx(4), 0, dpPx(4))
            }
            fun makeRowButton(label: String): MaterialButton {
                return MaterialButton(
                    this@DebuggingGuardActivity,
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

            val tvCount = TextView(this@DebuggingGuardActivity).apply {
                textSize = 12f
                setPadding(0, dpPx(4), 0, dpPx(6))
            }
            container.addView(tvCount)

            val listView = ListView(this@DebuggingGuardActivity).apply {
                choiceMode = ListView.CHOICE_MODE_MULTIPLE
            }
            container.addView(
                listView,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpPx(320))
            )

            val workingApps = allApps.toMutableList()
            var displayedEntries: List<InstalledAppEntry> = emptyList()

            fun updateCountLabel() {
                tvCount.text = "Selected: ${selectedSet.size} app(s)"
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

                val displayStrings = displayedEntries.map { entry ->
                    val sysTag = if (entry.isSystemApp) " [system]" else ""
                    if (entry.label.equals(entry.packageName, ignoreCase = true)) {
                        "${entry.packageName}$sysTag"
                    } else {
                        "${entry.label}$sysTag\n${entry.packageName}"
                    }
                }

                listView.adapter = ArrayAdapter(
                    this@DebuggingGuardActivity,
                    android.R.layout.simple_list_item_multiple_choice,
                    displayStrings
                )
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
                    showAppToast("Type a valid package name (e.g. com.example.bank)", longDuration = false)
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

            MaterialAlertDialogBuilder(this@DebuggingGuardActivity)
                .setTitle("USB Debugging Guard Apps")
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    DebuggingGuardManager.setUsbDebugGuardPackages(this@DebuggingGuardActivity, selectedSet)
                    updateGuardControlsVisibility()
                    tvGuardStatus.text = "Status: Saved ${selectedSet.size} USB debugging guard app(s)."
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun loadInstalledApps(existingSelected: Set<String>): List<InstalledAppEntry> {
        val pm = packageManager
        val flags = (PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong()
        val apps = runCatching { pm.getInstalledApplicationsCompat(flags) }.getOrDefault(emptyList())
        val map = LinkedHashMap<String, InstalledAppEntry>(apps.size + existingSelected.size)
        for (app in apps) {
            if (app.packageName == packageName) continue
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

    override fun onStart() {
        super.onStart()
        MainActivity.onUiActivityStarted()
    }

    override fun onResume() {
        super.onResume()
        refreshAllStates()
    }

    override fun onStop() {
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        settingsObserver?.let {
            runCatching { contentResolver.unregisterContentObserver(it) }
        }
        settingsObserver = null
        uiScope.cancel()
        super.onDestroy()
    }
}
