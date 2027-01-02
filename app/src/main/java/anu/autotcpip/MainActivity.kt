package anu.autotcpip

import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var btnRefreshStatus: Button
    private lateinit var tvTcpipBadge: TextView
    private lateinit var btnTestTcpip: Button
    private lateinit var btnInstallPackageFile: Button
    private lateinit var tvTestResult: TextView
    private lateinit var tvStatus: TextView
    private lateinit var cardNavPairing: MaterialCardView
    private lateinit var tvNavPairingSummary: TextView
    private lateinit var cardNavInstaller: MaterialCardView
    private lateinit var tvNavInstallerSummary: TextView
    private lateinit var cardNavAutomationWifi: MaterialCardView
    private lateinit var tvNavAutomationSummary: TextView
    private lateinit var cardNavAdbShell: MaterialCardView
    private lateinit var cardNavAppManager: MaterialCardView
    private lateinit var cardNavAdbLogs: MaterialCardView
    private lateinit var tvNavAdbLogsSummary: TextView
    private lateinit var cardNavDebuggingGuard: MaterialCardView
    private lateinit var tvNavDebuggingGuardSummary: TextView

    private var statusJob: Job? = null
    private var accessibilityStateJob: Job? = null
    private var logUpdatesJob: Job? = null
    private var hasRenderedOnce: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncedRefreshRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            refreshStatus(showCheckingPill = false)
        }
    }
    private var settingsObserver: ContentObserver? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var activeWorkLiveData: LiveData<WorkInfo?>? = null
    private var activeWorkObserver: Observer<WorkInfo?>? = null
    private var observedWorkId: UUID? = null

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshStatus()
        if (granted) {
            triggerTcpipTest()
        } else {
            tvTestResult.text =
                "Status: Local network permission (ACCESS_LOCAL_NETWORK) is required on Android 17+ for local ADB."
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
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        btnRefreshStatus = findViewById(R.id.btnRefreshStatus)
        tvTcpipBadge = findViewById(R.id.tvTcpipBadge)
        btnTestTcpip = findViewById(R.id.btnTestTcpip)
        btnInstallPackageFile = findViewById(R.id.btnInstallPackageFile)
        tvTestResult = findViewById(R.id.tvTestResult)
        tvStatus = findViewById(R.id.tvStatus)
        cardNavPairing = findViewById(R.id.cardNavPairing)
        tvNavPairingSummary = findViewById(R.id.tvNavPairingSummary)
        cardNavInstaller = findViewById(R.id.cardNavInstaller)
        tvNavInstallerSummary = findViewById(R.id.tvNavInstallerSummary)
        cardNavAutomationWifi = findViewById(R.id.cardNavAutomationWifi)
        tvNavAutomationSummary = findViewById(R.id.tvNavAutomationSummary)
        cardNavAdbShell = findViewById(R.id.cardNavAdbShell)
        cardNavAppManager = findViewById(R.id.cardNavAppManager)
        cardNavAdbLogs = findViewById(R.id.cardNavAdbLogs)
        tvNavAdbLogsSummary = findViewById(R.id.tvNavAdbLogsSummary)
        cardNavDebuggingGuard = findViewById(R.id.cardNavDebuggingGuard)
        tvNavDebuggingGuardSummary = findViewById(R.id.tvNavDebuggingGuardSummary)

        rootContainer.applyEdgeToEdgeInsets()

        btnRefreshStatus.setOnClickListener {
            tvTestResult.text = "Status: Refreshed."
            refreshStatus()
        }
        btnTestTcpip.setOnClickListener { triggerTcpipTest() }
        btnInstallPackageFile.setOnClickListener {
            pickPackageFilesLauncher.launch(arrayOf("*/*"))
        }

        cardNavPairing.setOnClickListener {
            startActivity(Intent(this, PairingSettingsActivity::class.java))
        }
        cardNavInstaller.setOnClickListener {
            startActivity(Intent(this, InstallerSettingsActivity::class.java))
        }
        cardNavAutomationWifi.setOnClickListener {
            startActivity(Intent(this, AutomationWifiSettingsActivity::class.java))
        }
        cardNavAdbShell.setOnClickListener {
            startActivity(Intent(this, AdbShellActivity::class.java))
        }
        cardNavAppManager.setOnClickListener {
            startActivity(Intent(this, AppManagerActivity::class.java))
        }
        cardNavAdbLogs.setOnClickListener {
            startActivity(Intent(this, AdbLogsActivity::class.java))
        }
        cardNavDebuggingGuard.setOnClickListener {
            startActivity(Intent(this, DebuggingGuardActivity::class.java))
        }

        val restoredId = savedInstanceState?.getString(STATE_OBSERVED_WORK_ID)?.let {
            runCatching { UUID.fromString(it) }.getOrNull()
        }
        if (restoredId != null) {
            observeManualWork(restoredId)
        } else if (savedInstanceState == null &&
            AppPrefs.isStartOnUiOpenEnabled(this) &&
            AppPrefs.isPaired(this)
        ) {
            triggerTcpipTest()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        observedWorkId?.let { outState.putString(STATE_OBSERVED_WORK_ID, it.toString()) }
    }

    override fun onStart() {
        super.onStart()
        registerDashboardObservers()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus(showCheckingPill = !hasRenderedOnce)
    }

    override fun onStop() {
        unregisterDashboardObservers()
        super.onStop()
    }

    override fun onDestroy() {
        unregisterDashboardObservers()
        clearWorkObserver()
        statusJob?.cancel()
        super.onDestroy()
    }

    private fun scheduleLiveRefresh(delayMs: Long = 150L) {
        mainHandler.removeCallbacks(debouncedRefreshRunnable)
        mainHandler.postDelayed(debouncedRefreshRunnable, delayMs)
    }

    private fun registerDashboardObservers() {
        accessibilityStateJob?.cancel()
        accessibilityStateJob = lifecycleScope.launch {
            DebuggingGuardManager.accessibilityConnected.drop(1).collect {
                scheduleLiveRefresh(100L)
            }
        }

        logUpdatesJob?.cancel()
        logUpdatesJob = lifecycleScope.launch {
            AdbLogStore.logVersion.drop(1).collect {
                delay(200L)
                scheduleLiveRefresh(100L)
            }
        }

        if (settingsObserver == null) {
            val observer = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    scheduleLiveRefresh(150L)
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

        if (wifiCallback == null) {
            val cm = applicationContext.getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = scheduleLiveRefresh(200L)
                    override fun onLost(network: Network) = scheduleLiveRefresh(200L)
                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                        scheduleLiveRefresh(200L)
                }
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                runCatching {
                    cm.registerNetworkCallback(req, cb)
                    wifiCallback = cb
                }
            }
        }
    }

    private fun unregisterDashboardObservers() {
        accessibilityStateJob?.cancel()
        accessibilityStateJob = null
        logUpdatesJob?.cancel()
        logUpdatesJob = null
        settingsObserver?.let { obs ->
            runCatching { contentResolver.unregisterContentObserver(obs) }
        }
        settingsObserver = null
        wifiCallback?.let { cb ->
            runCatching {
                applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        wifiCallback = null
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun clearWorkObserver() {
        val ld = activeWorkLiveData
        val obs = activeWorkObserver
        if (ld != null && obs != null) {
            ld.removeObserver(obs)
        }
        activeWorkLiveData = null
        activeWorkObserver = null
        observedWorkId = null
    }

    private fun updateTcpipBadge(openState: Boolean?) {
        when (openState) {
            true -> tvTcpipBadge.applyStatusPill("PORT 5555 OPEN", StatusPillState.OK)
            false -> tvTcpipBadge.applyStatusPill("PORT 5555 CLOSED", StatusPillState.OFF)
            null -> tvTcpipBadge.applyStatusPill("CHECKING...", StatusPillState.NEUTRAL)
        }
    }

    private data class DashboardSnapshot(
        val tcp5555Open: Boolean,
        val paired: Boolean,
        val autoPairingActive: Boolean,
        val hasWriteSecure: Boolean,
        val hasLocalNet: Boolean,
        val hasKeys: Boolean,
        val a11yEnabled: Boolean,
        val batteryUnrestricted: Boolean,
        val adbEnabled: Boolean,
        val installerEnabled: Boolean,
        val skipUi: Boolean,
        val skipUiAll: Boolean,
        val skipUiPkgCount: Int,
        val skipUiNotify: Boolean,
        val fallbackOn: Boolean,
        val startOnBoot: Boolean,
        val allowAnyWifi: Boolean,
        val trustedWifiCount: Int,
        val timeoutLabel: String,
        val wirelessAdbOn: Boolean,
        val wifiIp: String?,
        val autoOffWifiAdb: Boolean,
        val verboseLogging: Boolean,
        val logStats: AdbLogStats,
        val devOn: Boolean,
        val guardOn: Boolean,
        val guardCount: Int,
        val autoAccessibility: Boolean,
        val autoTimeout: Boolean
    )

    private fun renderSnapshot(s: DashboardSnapshot) {
        val tcp5555Label = if (s.tcp5555Open) "Open" else "Closed"
        updateTcpipBadge(s.tcp5555Open)

        tvStatus.text = buildString {
            if (!s.wifiIp.isNullOrBlank()) {
                appendLine("Endpoint: ${s.wifiIp}:${AdbConnectionManager.DEFAULT_TCPIP_PORT} ($tcp5555Label)")
            } else {
                appendLine("ADB TCP 5555: $tcp5555Label")
            }
            appendLine("Wireless debugging: ${if (s.wirelessAdbOn) "ON" else "OFF"}  •  USB debugging: ${if (s.adbEnabled) "ON" else "OFF"}")
            appendLine("WRITE_SECURE_SETTINGS: ${if (s.hasWriteSecure) "Granted" else "Not granted"}")
            if (Build.VERSION.SDK_INT >= AdbConnectionManager.API_ANDROID_17) {
                appendLine("ACCESS_LOCAL_NETWORK: ${if (s.hasLocalNet) "Granted" else "Not granted"}")
            }
            appendLine("ADB auth timeout: ${s.timeoutLabel}")
            append("libadb-android ${BuildConfig.LIBADB_VERSION} ($packageName)")
        }

        tvNavPairingSummary.text = when {
            s.autoPairingActive -> "Auto-pairing session is currently active"
            s.paired -> "Paired  •  Keys ${if (s.hasKeys) "saved" else "missing"}  •  Tap to re-pair"
            else -> "Not paired yet  •  Tap to set up Wireless Debugging"
        }

        val skipSummary = when {
            !s.skipUi -> "UI shown"
            s.skipUiAll -> if (s.skipUiNotify) "Skip UI: All" else "Skip UI: All (silent)"
            else -> if (s.skipUiNotify) "Skip UI: ${s.skipUiPkgCount} selected" else "Skip UI: ${s.skipUiPkgCount} selected (silent)"
        }
        tvNavInstallerSummary.text =
            "System handler ${if (s.installerEnabled) "ON" else "OFF"}  •  $skipSummary  •  Fallback ${if (s.fallbackOn) "ON" else "OFF"}"

        val wifiRuleSummary = if (s.allowAnyWifi) "Any Wi-Fi" else "${s.trustedWifiCount} trusted Wi-Fi"
        val a11ySummary = when {
            WirelessAdbAccessibilityService.isConnected -> "Accessibility running"
            s.a11yEnabled -> "Accessibility ON"
            else -> "Accessibility OFF"
        }
        tvNavAutomationSummary.text = buildString {
            append("Boot ${if (s.startOnBoot) "ON" else "OFF"}")
            append("  •  Battery ${if (s.batteryUnrestricted) "Unrestricted" else "Optimized"}")
            append("  •  $wifiRuleSummary")
            append("  •  $a11ySummary")
            if (s.autoOffWifiAdb) append("  •  Auto-off Wi-Fi ADB")
        }

        val verboseLabel = if (s.verboseLogging) "Verbose ON" else "Errors & crashes only"
        tvNavAdbLogsSummary.text = when {
            s.logStats.total == 0 -> "$verboseLabel  •  No entries yet"
            else -> "$verboseLabel  •  ${s.logStats.total} entries (${s.logStats.errors} err, ${s.logStats.crashes} crash)"
        }

        tvNavDebuggingGuardSummary.text = buildString {
            append("Developer options ${if (s.devOn) "ON" else "OFF"}")
            if (s.autoTimeout) append("  •  Timeout off")
            if (s.guardOn) append("  •  App guard (${s.guardCount})")
            if (s.autoAccessibility) append("  •  Auto-Accessibility")
            if (!s.autoTimeout && !s.guardOn && !s.autoAccessibility) {
                append("  •  Toggles, timeout, app guard & Accessibility")
            }
        }
    }

    private fun refreshStatus(showCheckingPill: Boolean = true) {
        if (showCheckingPill) {
            updateTcpipBadge(null)
        }
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            val appCtx = applicationContext
            val snapshot = withContext(Dispatchers.IO) {
                val open = WifiNetworkHelper.isTcpipPortOpen(
                    context = appCtx,
                    port = AdbConnectionManager.DEFAULT_TCPIP_PORT
                )
                DashboardSnapshot(
                    tcp5555Open = open,
                    paired = AppPrefs.isPaired(appCtx),
                    autoPairingActive = AppPrefs.isAutoPairingActive(appCtx),
                    hasWriteSecure = AdbConnectionManager.hasWriteSecureSettings(appCtx),
                    hasLocalNet = AdbConnectionManager.hasLocalNetworkPermission(appCtx),
                    hasKeys = AdbConnectionManager.hasSavedKeys(appCtx),
                    a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(appCtx),
                    batteryUnrestricted = appCtx.isIgnoringBatteryOptimizationsCompat(),
                    adbEnabled = AdbConnectionManager.isAdbEnabled(appCtx),
                    installerEnabled = AppPrefs.isPackageInstallerEnabled(appCtx),
                    skipUi = AppPrefs.isInstallerSkipUi(appCtx),
                    skipUiAll = AppPrefs.isInstallerSkipUiAllPackages(appCtx),
                    skipUiPkgCount = AppPrefs.getInstallerSkipUiPackages(appCtx).size,
                    skipUiNotify = AppPrefs.isInstallerSkipUiShowNotifications(appCtx),
                    fallbackOn = AppPrefs.isInstallerSessionFallbackEnabled(appCtx),
                    startOnBoot = AppPrefs.isStartOnBootEnabled(appCtx),
                    allowAnyWifi = AppPrefs.isAllowAnyWifi(appCtx),
                    trustedWifiCount = AppPrefs.getTrustedWifiEntries(appCtx).size,
                    timeoutLabel = DebuggingGuardManager.formatAdbAuthTimeout(appCtx),
                    wirelessAdbOn = DebuggingGuardManager.isWirelessDebuggingEnabled(appCtx),
                    wifiIp = WifiNetworkHelper.getLocalWifiIpv4(appCtx),
                    autoOffWifiAdb = AppPrefs.isAutoDisableWirelessAfterTcpipEnabled(appCtx),
                    verboseLogging = AppPrefs.isVerboseLoggingEnabled(appCtx),
                    logStats = AdbLogStore.getStats(appCtx),
                    devOn = DebuggingGuardManager.isDeveloperOptionsEnabled(appCtx),
                    guardOn = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(appCtx),
                    guardCount = DebuggingGuardManager.getUsbDebugGuardPackages(appCtx).size,
                    autoAccessibility = DebuggingGuardManager.isAutoManageAccessibilityEnabled(appCtx),
                    autoTimeout = DebuggingGuardManager.isAutoDisableAuthTimeoutEnabled(appCtx)
                )
            }
            if (isFinishing || isDestroyed) return@launch
            hasRenderedOnce = true
            renderSnapshot(snapshot)
        }
    }

    private fun triggerTcpipTest() {
        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
            return
        }

        btnTestTcpip.isEnabled = false
        tvTestResult.text = "Status: Queuing EnableTcpipWorker..."

        val request = OneTimeWorkRequestBuilder<EnableTcpipWorker>()
            .addTag(EnableTcpipWorker.WORK_TAG)
            .setInputData(workDataOf(EnableTcpipWorker.KEY_IS_BACKGROUND_AUTO to false))
            .build()
        val workManager = WorkManager.getInstance(this)

        workManager.enqueueUniqueWork(
            EnableTcpipWorker.UNIQUE_MANUAL_WORK,
            ExistingWorkPolicy.REPLACE,
            request
        )

        observeManualWork(request.id)
    }

    private fun observeManualWork(workId: UUID) {
        clearWorkObserver()
        observedWorkId = workId
        val liveData = WorkManager.getInstance(this).getWorkInfoByIdLiveData(workId)
        val observer = Observer<WorkInfo?> { info ->
            if (info == null) {
                btnTestTcpip.isEnabled = true
                clearWorkObserver()
                return@Observer
            }

            when (info.state) {
                WorkInfo.State.ENQUEUED -> {
                    btnTestTcpip.isEnabled = false
                    tvTestResult.text = if (info.runAttemptCount > 0) {
                        "Status: Attempt ${info.runAttemptCount} failed; retry scheduled (check Logcat)."
                    } else {
                        "Status: Enqueued..."
                    }
                }
                WorkInfo.State.RUNNING -> {
                    btnTestTcpip.isEnabled = false
                    tvTestResult.text = "Status: Running (checking port 5555 / enabling tcpip:5555)..."
                }
                WorkInfo.State.SUCCEEDED -> {
                    val detail = info.outputData.getString(EnableTcpipWorker.KEY_RESULT_MESSAGE)
                        ?: "Succeeded. Port 5555 should now accept ADB connections."
                    tvTestResult.text = "Status: $detail"
                    btnTestTcpip.isEnabled = true
                    clearWorkObserver()
                    refreshStatus()
                }
                WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                    tvTestResult.text = "Status: ${info.state.name}."
                    btnTestTcpip.isEnabled = true
                    clearWorkObserver()
                    refreshStatus()
                }
                WorkInfo.State.BLOCKED -> {
                    btnTestTcpip.isEnabled = false
                    tvTestResult.text = "Status: Blocked."
                }
            }
        }
        activeWorkLiveData = liveData
        activeWorkObserver = observer
        liveData.observe(this, observer)
    }

    companion object {
        private const val STATE_OBSERVED_WORK_ID = "state_observed_work_id"
    }
}
