package anu.autotcpip

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
    private var activeWorkLiveData: LiveData<WorkInfo?>? = null
    private var activeWorkObserver: Observer<WorkInfo?>? = null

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
        DynamicColors.applyToActivityIfAvailable(this)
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

        if (savedInstanceState == null &&
            AdbConnectionManager.isStartOnUiOpenEnabled(this) &&
            AdbConnectionManager.isPaired(this)
        ) {
            triggerTcpipTest()
        }
    }

    override fun onStart() {
        super.onStart()
        onUiActivityStarted()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onStop() {
        onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        clearWorkObserver()
        statusJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun clearWorkObserver() {
        val ld = activeWorkLiveData
        val obs = activeWorkObserver
        if (ld != null && obs != null) {
            ld.removeObserver(obs)
        }
        activeWorkLiveData = null
        activeWorkObserver = null
    }

    private fun updateTcpipBadge(openState: Boolean?) {
        when (openState) {
            true -> {
                tvTcpipBadge.text = "PORT 5555 OPEN"
                tvTcpipBadge.setBackgroundResource(R.drawable.bg_status_pill_ok)
                tvTcpipBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
            }
            false -> {
                tvTcpipBadge.text = "PORT 5555 CLOSED"
                tvTcpipBadge.setBackgroundResource(R.drawable.bg_status_pill_off)
                tvTcpipBadge.setTextColor(ContextCompat.getColor(this, R.color.status_off_fg))
            }
            null -> {
                tvTcpipBadge.text = "CHECKING..."
                tvTcpipBadge.setBackgroundResource(R.drawable.bg_status_pill_neutral)
                tvTcpipBadge.setTextColor(ContextCompat.getColor(this, R.color.status_neutral_fg))
            }
        }
    }

    private fun renderStatusAndSummaries(
        tcp5555Label: String,
        tcp5555Open: Boolean?,
        logStats: AdbLogStats? = AdbLogStore.getCachedStatsOrNull()
    ) {
        updateTcpipBadge(tcp5555Open)

        val paired = AdbConnectionManager.isPaired(this)
        val autoPairingActive = AdbConnectionManager.isAutoPairingActive(this)
        val hasWriteSecure = AdbConnectionManager.hasWriteSecureSettings(this)
        val hasLocalNet = AdbConnectionManager.hasLocalNetworkPermission(this)
        val hasKeys = AdbConnectionManager.hasSavedKeys(this)
        val a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)
        val batteryUnrestricted = isIgnoringBatteryOptimizationsCompat()
        val adbEnabled = AdbConnectionManager.isAdbEnabled(this)
        val installerEnabled = AdbConnectionManager.isPackageInstallerEnabled(this)
        val skipUi = AdbConnectionManager.isInstallerSkipUi(this)
        val skipUiAll = AdbConnectionManager.isInstallerSkipUiAllPackages(this)
        val skipUiPkgCount = AdbConnectionManager.getInstallerSkipUiPackages(this).size
        val skipUiNotify = AdbConnectionManager.isInstallerSkipUiShowNotifications(this)
        val fallbackOn = AdbConnectionManager.isInstallerSessionFallbackEnabled(this)
        val startOnBoot = AdbConnectionManager.isStartOnBootEnabled(this)
        val allowAnyWifi = AdbConnectionManager.isAllowAnyWifi(this)
        val trustedWifiCount = AdbConnectionManager.getTrustedWifiEntries(this).size

        val timeoutMs = DebuggingGuardManager.getAdbAuthTimeoutMs(this)
        val timeoutLabel = when (timeoutMs) {
            0L -> "0 (Disabled)"
            -1L -> "Default / Unset"
            else -> "${timeoutMs}ms"
        }

        val wirelessAdbOn = DebuggingGuardManager.isWirelessDebuggingEnabled(this)

        val wifiIp = AdbConnectionManager.getLocalWifiIpv4(this)

        tvStatus.text = buildString {
            if (!wifiIp.isNullOrBlank()) {
                appendLine("Endpoint: $wifiIp:${AdbConnectionManager.DEFAULT_TCPIP_PORT} ($tcp5555Label)")
            } else {
                appendLine("ADB TCP 5555: $tcp5555Label")
            }
            appendLine("Wireless debugging: ${if (wirelessAdbOn) "ON" else "OFF"}  •  USB debugging: ${if (adbEnabled) "ON" else "OFF"}")
            appendLine("WRITE_SECURE_SETTINGS: ${if (hasWriteSecure) "Granted" else "Not granted"}")
            if (Build.VERSION.SDK_INT >= AdbConnectionManager.API_ANDROID_17) {
                appendLine("ACCESS_LOCAL_NETWORK: ${if (hasLocalNet) "Granted" else "Not granted"}")
            }
            appendLine("ADB auth timeout: $timeoutLabel")
            append("libadb-android ${BuildConfig.LIBADB_VERSION} ($packageName)")
        }

        tvNavPairingSummary.text = when {
            autoPairingActive -> "Auto-pairing session is currently active"
            paired -> "Paired  •  Keys ${if (hasKeys) "saved" else "missing"}  •  Tap to re-pair"
            else -> "Not paired yet  •  Tap to set up Wireless Debugging"
        }

        val skipSummary = when {
            !skipUi -> "UI shown"
            skipUiAll -> if (skipUiNotify) "Skip UI: All" else "Skip UI: All (silent)"
            else -> if (skipUiNotify) "Skip UI: $skipUiPkgCount selected" else "Skip UI: $skipUiPkgCount selected (silent)"
        }
        tvNavInstallerSummary.text =
            "System handler ${if (installerEnabled) "ON" else "OFF"}  •  $skipSummary  •  Fallback ${if (fallbackOn) "ON" else "OFF"}"

        val wifiRuleSummary = if (allowAnyWifi) "Any Wi-Fi" else "$trustedWifiCount trusted Wi-Fi"
        val a11ySummary = when {
            WirelessAdbAccessibilityService.isConnected -> "Accessibility running"
            a11yEnabled -> "Accessibility ON"
            else -> "Accessibility OFF"
        }
        val autoOffWifiAdb = AdbConnectionManager.isAutoDisableWirelessAfterTcpipEnabled(this)
        tvNavAutomationSummary.text = buildString {
            append("Boot ${if (startOnBoot) "ON" else "OFF"}")
            append("  •  Battery ${if (batteryUnrestricted) "Unrestricted" else "Optimized"}")
            append("  •  $wifiRuleSummary")
            append("  •  $a11ySummary")
            if (autoOffWifiAdb) append("  •  Auto-off Wi-Fi ADB")
        }

        val verboseLabel = if (AdbConnectionManager.isVerboseLoggingEnabled(this)) "Verbose ON" else "Errors & crashes only"
        tvNavAdbLogsSummary.text = when {
            logStats == null -> "$verboseLabel  •  Loading..."
            logStats.total == 0 -> "$verboseLabel  •  No entries yet"
            else -> "$verboseLabel  •  ${logStats.total} entries (${logStats.errors} err, ${logStats.crashes} crash)"
        }

        val devOn = DebuggingGuardManager.isDeveloperOptionsEnabled(this)
        val guardOn = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(this)
        val guardCount = DebuggingGuardManager.getUsbDebugGuardPackages(this).size
        val autoAccessibility = DebuggingGuardManager.isAutoManageAccessibilityEnabled(this)
        val autoTimeout = DebuggingGuardManager.isAutoDisableAuthTimeoutEnabled(this)
        tvNavDebuggingGuardSummary.text = buildString {
            append("Developer options ${if (devOn) "ON" else "OFF"}")
            if (autoTimeout) append("  •  Timeout off")
            if (guardOn) append("  •  App guard ($guardCount)")
            if (autoAccessibility) append("  •  Auto-Accessibility")
            if (!autoTimeout && !guardOn && !autoAccessibility) {
                append("  •  Toggles, timeout, app guard & Accessibility")
            }
        }
    }

    private fun refreshStatus() {
        renderStatusAndSummaries("Checking...", null)
        statusJob?.cancel()
        statusJob = uiScope.launch {
            val open = AdbConnectionManager.isTcpipPortOpen(
                context = this@MainActivity,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT
            )
            val loadedLogStats = withContext(Dispatchers.IO) {
                AdbLogStore.getStats(applicationContext)
            }
            if (isFinishing || isDestroyed) return@launch
            renderStatusAndSummaries(if (open) "Open" else "Closed", open, loadedLogStats)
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

        clearWorkObserver()
        val liveData = workManager.getWorkInfoByIdLiveData(request.id)
        val observer = Observer<WorkInfo?> { info ->
            if (info == null) return@Observer

            when (info.state) {
                WorkInfo.State.ENQUEUED -> {
                    tvTestResult.text = if (info.runAttemptCount > 0) {
                        "Status: Attempt ${info.runAttemptCount} failed; retry scheduled (check Logcat)."
                    } else {
                        "Status: Enqueued..."
                    }
                }
                WorkInfo.State.RUNNING -> {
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
                    tvTestResult.text = "Status: Blocked."
                }
            }
        }
        activeWorkLiveData = liveData
        activeWorkObserver = observer
        liveData.observe(this, observer)
    }

    companion object {
        private val startedUiCount = AtomicInteger(0)

        @Volatile
        var isUiOpen: Boolean = false
            private set

        internal fun onUiActivityStarted() {
            isUiOpen = startedUiCount.incrementAndGet() > 0
        }

        internal fun onUiActivityStopped() {
            val remaining = startedUiCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
            isUiOpen = remaining > 0
        }
    }
}

