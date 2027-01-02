package anu.autotcpip

import android.Manifest
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class DebuggingGuardActivity : AppCompatActivity() {

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarDebugGuard: MaterialToolbar
    private lateinit var btnRefreshDebugStates: Button
    private lateinit var tvWriteSecureHint: TextView
    private lateinit var tvDevOptionsBadge: TextView
    private lateinit var btnToggleDevOptions: Button
    private lateinit var tvUsbDebugBadge: TextView
    private lateinit var btnToggleUsbDebug: Button
    private lateinit var tvWirelessDebugBadge: TextView
    private lateinit var btnToggleWirelessDebug: Button
    private lateinit var btnOpenDeveloperOptions: Button

    private lateinit var tvAuthTimeoutBadge: TextView
    private lateinit var swAutoDisableAuthTimeout: MaterialSwitch
    private lateinit var btnDisableAuthTimeoutNow: Button

    private lateinit var swDisableUsbDebugForApps: MaterialSwitch
    private lateinit var llUsbGuardAppsControls: LinearLayout
    private lateinit var tvUsbGuardAppsSummary: TextView
    private lateinit var btnSelectUsbGuardApps: Button
    private lateinit var swReenableUsbDebugOnBackground: MaterialSwitch
    private lateinit var swReenableUsbDebugScreenOff: MaterialSwitch

    private lateinit var tvAccessibilityStatusBadge: TextView
    private lateinit var swAutoManageAccessibility: MaterialSwitch
    private lateinit var tvAccessibilityManageHint: TextView
    private lateinit var btnSyncAccessibilityNow: Button
    private lateinit var btnOpenAccessibilitySettings: Button

    private lateinit var tvGuardStatus: TextView

    private var updatingUi = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingRefreshRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            refreshAllStates()
        }
    }
    private var settingsObserver: ContentObserver? = null
    private var accessibilityStateJob: Job? = null
    private var refreshJob: Job? = null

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
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debugging_guard)

        rootContainer = findViewById(R.id.debugGuardRootContainer)
        toolbarDebugGuard = findViewById(R.id.toolbarDebugGuard)
        btnRefreshDebugStates = findViewById(R.id.btnRefreshDebugStates)
        tvWriteSecureHint = findViewById(R.id.tvWriteSecureHint)
        tvDevOptionsBadge = findViewById(R.id.tvDevOptionsBadge)
        btnToggleDevOptions = findViewById(R.id.btnToggleDevOptions)
        tvUsbDebugBadge = findViewById(R.id.tvUsbDebugBadge)
        btnToggleUsbDebug = findViewById(R.id.btnToggleUsbDebug)
        tvWirelessDebugBadge = findViewById(R.id.tvWirelessDebugBadge)
        btnToggleWirelessDebug = findViewById(R.id.btnToggleWirelessDebug)
        btnOpenDeveloperOptions = findViewById(R.id.btnOpenDeveloperOptions)

        tvAuthTimeoutBadge = findViewById(R.id.tvAuthTimeoutBadge)
        swAutoDisableAuthTimeout = findViewById(R.id.swAutoDisableAuthTimeout)
        btnDisableAuthTimeoutNow = findViewById(R.id.btnDisableAuthTimeoutNow)

        swDisableUsbDebugForApps = findViewById(R.id.swDisableUsbDebugForApps)
        llUsbGuardAppsControls = findViewById(R.id.llUsbGuardAppsControls)
        tvUsbGuardAppsSummary = findViewById(R.id.tvUsbGuardAppsSummary)
        btnSelectUsbGuardApps = findViewById(R.id.btnSelectUsbGuardApps)
        swReenableUsbDebugOnBackground = findViewById(R.id.swReenableUsbDebugOnBackground)
        swReenableUsbDebugScreenOff = findViewById(R.id.swReenableUsbDebugScreenOff)

        tvAccessibilityStatusBadge = findViewById(R.id.tvAccessibilityStatusBadge)
        swAutoManageAccessibility = findViewById(R.id.swAutoManageAccessibility)
        tvAccessibilityManageHint = findViewById(R.id.tvAccessibilityManageHint)
        btnSyncAccessibilityNow = findViewById(R.id.btnSyncAccessibilityNow)
        btnOpenAccessibilitySettings = findViewById(R.id.btnOpenAccessibilitySettings)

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

        btnToggleUsbDebug.setOnClickListener {
            val target = !DebuggingGuardManager.isUsbDebuggingEnabled(this)
            runToggleAction(btnToggleUsbDebug) {
                DebuggingGuardManager.setUsbDebuggingEnabled(this, target, triggeredByGuard = false)
            }
        }

        btnToggleWirelessDebug.setOnClickListener {
            val target = !DebuggingGuardManager.isWirelessDebuggingEnabled(this)
            runToggleAction(btnToggleWirelessDebug) {
                DebuggingGuardManager.setWirelessDebuggingEnabled(this, target)
            }
        }

        btnOpenDeveloperOptions.setOnClickListener { openDeveloperOptions() }

        swAutoDisableAuthTimeout.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setAutoDisableAuthTimeoutEnabled(this, isChecked)
            tvGuardStatus.text = if (isChecked) {
                "Status: ADB authorization timeout will be disabled automatically whenever enabled."
            } else {
                "Status: Automatic ADB authorization timeout reset disabled."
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
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val count = DebuggingGuardManager.getUsbDebugGuardPackages(this).size
            tvGuardStatus.text = if (isChecked) {
                if (count == 0) {
                    "Status: App guard enabled. Tap Select Apps to pick protected apps."
                } else if (AdbConnectionManager.hasWriteSecureSettings(this)) {
                    "Status: App guard enabled ($count app(s)). Auto-enable Accessibility Service turned on."
                } else {
                    "Status: App guard enabled ($count app(s)). Enable the Accessibility Service in Settings or grant WRITE_SECURE_SETTINGS."
                }
            } else {
                "Status: App guard disabled. Accessibility Service will stop when not needed."
            }
            refreshAllStates()
        }

        btnSelectUsbGuardApps.setOnClickListener {
            AppPackagePickerDialog.show(
                activity = this,
                scope = lifecycleScope,
                title = "USB Debugging Guard Apps",
                initialSelected = DebuggingGuardManager.getUsbDebugGuardPackages(this),
                excludeSelf = true,
                itemUnit = "app(s)",
                invalidPackageHint = "Enter a valid package name (for example, com.example.bank).",
                onLoadingChanged = { loading ->
                    btnSelectUsbGuardApps.isEnabled = !loading
                    if (loading) tvGuardStatus.text = "Status: Loading installed apps..."
                },
                onSave = { selected ->
                    DebuggingGuardManager.setUsbDebugGuardPackages(this, selected)
                    updateGuardControlsVisibility()
                    refreshAllStates()
                    tvGuardStatus.text = "Status: Saved ${selected.size} protected app(s)."
                }
            )
        }

        swReenableUsbDebugOnBackground.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setReenableUsbDebugOnAppBackgroundEnabled(this, isChecked)
            tvGuardStatus.text = if (isChecked) {
                "Status: USB debugging will re-enable when guarded apps move to the background."
            } else {
                "Status: Background USB debugging re-enable disabled."
            }
        }

        swReenableUsbDebugScreenOff.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setReenableUsbDebugOnScreenOffEnabled(this, isChecked)
            tvGuardStatus.text = if (isChecked) {
                "Status: USB debugging will automatically re-enable when the screen turns off (even if disabled manually or Developer options is off)."
            } else {
                "Status: Screen-off USB debugging re-enable disabled."
            }
            refreshAllStates()
        }

        swAutoManageAccessibility.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            DebuggingGuardManager.setAutoManageAccessibilityEnabled(this, isChecked)
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvGuardStatus.text = if (isChecked) {
                    "Status: Accessibility Service will turn on automatically when needed and turn off when idle."
                } else {
                    "Status: Automatic Accessibility Service management disabled."
                }
            }
            refreshAllStates()
        }

        btnSyncAccessibilityNow.setOnClickListener {
            btnSyncAccessibilityNow.isEnabled = false
            tvGuardStatus.text = "Status: Syncing Accessibility Service..."
            lifecycleScope.launch {
                val status = DebuggingGuardManager.syncAccessibilityServiceState(
                    context = this@DebuggingGuardActivity,
                    reason = "manual-sync",
                    bypassCooldown = true
                )
                if (isFinishing || isDestroyed) return@launch
                btnSyncAccessibilityNow.isEnabled = true
                tvGuardStatus.text = when (status) {
                    AccessibilitySyncStatus.RUNNING ->
                        "Status: Accessibility Service is active and running."
                    AccessibilitySyncStatus.ENABLED_AUTOMATICALLY ->
                        "Status: Enabled Accessibility Service automatically."
                    AccessibilitySyncStatus.DISABLED_NOT_NEEDED ->
                        "Status: Turned off Accessibility Service (no guarded feature is currently active)."
                    AccessibilitySyncStatus.IDLE_OFF ->
                        "Status: Accessibility Service is off (not needed right now)."
                    AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL ->
                        "Status: Accessibility Service is needed. Grant WRITE_SECURE_SETTINGS or open Accessibility Settings."
                    AccessibilitySyncStatus.NOT_BOUND ->
                        "Status: Accessibility Service is enabled in Android settings but not yet active."
                }
                refreshAllStates()
            }
        }

        btnOpenAccessibilitySettings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure {
                showAppToast("Unable to open Accessibility Settings.", longDuration = false)
            }
        }

        refreshAllStates()
    }

    private fun openDeveloperOptions() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            true
        }.getOrDefault(false)
        if (opened) return

        val fallbackOpened = runCatching {
            startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
            true
        }.getOrDefault(false) || runCatching {
            startActivity(Intent(Settings.ACTION_SETTINGS))
            true
        }.getOrDefault(false)

        if (fallbackOpened) {
            showAppToast(
                "Developer options are currently disabled. Enable them first or open About phone.",
                longDuration = true
            )
        } else {
            showAppToast("Unable to open Developer options.", longDuration = false)
        }
    }

    private fun runToggleAction(
        button: Button,
        action: suspend () -> ToggleActionResult
    ) {
        button.isEnabled = false
        lifecycleScope.launch {
            val res = action()
            if (isFinishing || isDestroyed) return@launch
            button.isEnabled = true
            tvGuardStatus.text = "Status: ${res.message}"
            refreshAllStates()
        }
    }

    private fun registerLiveUiObserver() {
        if (settingsObserver != null) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                mainHandler.removeCallbacks(pendingRefreshRunnable)
                mainHandler.postDelayed(pendingRefreshRunnable, 100L)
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
        accessibilityStateJob?.cancel()
        accessibilityStateJob = lifecycleScope.launch {
            DebuggingGuardManager.accessibilityConnected.drop(1).collect {
                mainHandler.removeCallbacks(pendingRefreshRunnable)
                mainHandler.postDelayed(pendingRefreshRunnable, 100L)
            }
        }
    }

    private fun stylePill(tv: TextView, text: String, ok: Boolean?) {
        val state = when (ok) {
            true -> StatusPillState.OK
            false -> StatusPillState.OFF
            null -> StatusPillState.NEUTRAL
        }
        tv.applyStatusPill(text, state)
    }

    private data class GuardUiSnapshot(
        val hasWss: Boolean,
        val devOn: Boolean,
        val usbOn: Boolean,
        val wirelessOn: Boolean,
        val timeoutDisabled: Boolean,
        val timeoutText: String,
        val needed: Boolean,
        val a11yEnabled: Boolean,
        val a11yBound: Boolean,
        val autoTimeout: Boolean,
        val guardOn: Boolean,
        val reenableBg: Boolean,
        val reenableScreenOff: Boolean,
        val autoA11y: Boolean
    )

    private fun refreshAllStates() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val appCtx = applicationContext
            val snap = withContext(Dispatchers.IO) {
                GuardUiSnapshot(
                    hasWss = AdbConnectionManager.hasWriteSecureSettings(appCtx),
                    devOn = DebuggingGuardManager.isDeveloperOptionsEnabled(appCtx),
                    usbOn = DebuggingGuardManager.isUsbDebuggingEnabled(appCtx),
                    wirelessOn = DebuggingGuardManager.isWirelessDebuggingEnabled(appCtx),
                    timeoutDisabled = DebuggingGuardManager.isAdbAuthTimeoutDisabled(appCtx),
                    timeoutText = DebuggingGuardManager.formatAdbAuthTimeout(appCtx).uppercase(Locale.ROOT),
                    needed = DebuggingGuardManager.isAccessibilityServiceNeeded(appCtx),
                    a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(appCtx),
                    a11yBound = WirelessAdbAccessibilityService.isConnected,
                    autoTimeout = DebuggingGuardManager.isAutoDisableAuthTimeoutEnabled(appCtx),
                    guardOn = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(appCtx),
                    reenableBg = DebuggingGuardManager.isReenableUsbDebugOnAppBackgroundEnabled(appCtx),
                    reenableScreenOff = DebuggingGuardManager.isReenableUsbDebugOnScreenOffEnabled(appCtx),
                    autoA11y = DebuggingGuardManager.isAutoManageAccessibilityEnabled(appCtx)
                )
            }
            if (isFinishing || isDestroyed) return@launch

            tvWriteSecureHint.text = if (snap.hasWss) {
                "WRITE_SECURE_SETTINGS granted — instant offline toggles active."
            } else {
                "WRITE_SECURE_SETTINGS not granted — pair once to enable offline toggles and automatic Accessibility control."
            }

            stylePill(tvDevOptionsBadge, if (snap.devOn) "ENABLED" else "DISABLED", snap.devOn)
            btnToggleDevOptions.text = if (snap.devOn) "Disable" else "Enable"

            stylePill(tvUsbDebugBadge, if (snap.usbOn) "ENABLED" else "DISABLED", snap.usbOn)
            btnToggleUsbDebug.text = if (snap.usbOn) "Disable" else "Enable"

            stylePill(tvWirelessDebugBadge, if (snap.wirelessOn) "ENABLED" else "DISABLED", snap.wirelessOn)
            btnToggleWirelessDebug.text = if (snap.wirelessOn) "Disable" else "Enable"

            stylePill(tvAuthTimeoutBadge, snap.timeoutText, snap.timeoutDisabled)

            when {
                snap.a11yEnabled && snap.a11yBound -> stylePill(tvAccessibilityStatusBadge, "RUNNING", true)
                snap.a11yEnabled -> stylePill(tvAccessibilityStatusBadge, "NOT RUNNING", null)
                !snap.needed -> stylePill(tvAccessibilityStatusBadge, "IDLE (OFF)", null)
                else -> stylePill(tvAccessibilityStatusBadge, "DISABLED", false)
            }

            tvAccessibilityManageHint.text = if (snap.needed) {
                "Currently needed by an active feature. Keeps the Accessibility Service running and restores it if stopped."
            } else {
                "No guarded feature is active right now. Turns the Accessibility Service on automatically when needed and turns it off when idle."
            }

            updatingUi = true
            swAutoDisableAuthTimeout.isChecked = snap.autoTimeout
            swDisableUsbDebugForApps.isChecked = snap.guardOn
            swReenableUsbDebugOnBackground.isChecked = snap.reenableBg
            swReenableUsbDebugScreenOff.isChecked = snap.reenableScreenOff
            swAutoManageAccessibility.isChecked = snap.autoA11y
            updatingUi = false

            updateGuardControlsVisibility()
        }
    }

    private fun updateGuardControlsVisibility() {
        val enabled = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(this)
        llUsbGuardAppsControls.visibility = if (enabled) View.VISIBLE else View.GONE
        val selected = DebuggingGuardManager.getUsbDebugGuardPackages(this).sorted()
        tvUsbGuardAppsSummary.text = if (selected.isEmpty()) {
            "No apps selected — tap Select Apps to choose protected apps."
        } else {
            val preview = selected.take(4).joinToString(", ")
            val more = if (selected.size > 4) " +${selected.size - 4} more" else ""
            "${selected.size} app(s) selected: $preview$more"
        }
    }

    private fun unregisterLiveUiObserver() {
        accessibilityStateJob?.cancel()
        accessibilityStateJob = null
        settingsObserver?.let {
            runCatching { contentResolver.unregisterContentObserver(it) }
        }
        settingsObserver = null
        mainHandler.removeCallbacksAndMessages(null)
    }

    override fun onStart() {
        super.onStart()
        registerLiveUiObserver()
    }

    override fun onResume() {
        super.onResume()
        refreshAllStates()
    }

    override fun onStop() {
        unregisterLiveUiObserver()
        super.onStop()
    }

    override fun onDestroy() {
        refreshJob?.cancel()
        unregisterLiveUiObserver()
        super.onDestroy()
    }
}
