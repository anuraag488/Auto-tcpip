package anu.autotcpip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootScrollView: ScrollView
    private lateinit var tvStatus: TextView
    private lateinit var btnToggleRepair: Button
    private lateinit var llPairingSection: LinearLayout
    private lateinit var tvMdnsStatus: TextView
    private lateinit var etPairingPort: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var btnPairInApp: Button
    private lateinit var btnOpenDevOptions: Button
    private lateinit var btnPairNotification: Button
    private lateinit var cbAutoAllowDialog: CheckBox
    private lateinit var cbAllowAnyWifi: CheckBox
    private lateinit var etTrustedWifi: EditText
    private lateinit var btnSaveTrustedWifi: Button
    private lateinit var btnToggleAccessibility: Button
    private lateinit var tvAccessibilityLastAction: TextView
    private lateinit var btnTestTcpip: Button
    private lateinit var tvTestResult: TextView

    private var adbMdns: AdbMdns? = null
    private var statusJob: Job? = null
    private var discoveredHost: String? = null
    private var discoveredPort: Int = -1
    private var manualRepairMode: Boolean = false
    private var lastKnownPaired: Boolean = false

    private val requestNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchNotificationPairingFlow()
        } else {
            tvTestResult.text = "Status: Notification permission is required for notification pairing."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootScrollView = findViewById(R.id.rootScrollView)
        tvStatus = findViewById(R.id.tvStatus)
        btnToggleRepair = findViewById(R.id.btnToggleRepair)
        llPairingSection = findViewById(R.id.llPairingSection)
        tvMdnsStatus = findViewById(R.id.tvMdnsStatus)
        etPairingPort = findViewById(R.id.etPairingPort)
        etPairingCode = findViewById(R.id.etPairingCode)
        btnPairInApp = findViewById(R.id.btnPairInApp)
        btnOpenDevOptions = findViewById(R.id.btnOpenDevOptions)
        btnPairNotification = findViewById(R.id.btnPairNotification)
        cbAutoAllowDialog = findViewById(R.id.cbAutoAllowDialog)
        cbAllowAnyWifi = findViewById(R.id.cbAllowAnyWifi)
        etTrustedWifi = findViewById(R.id.etTrustedWifi)
        btnSaveTrustedWifi = findViewById(R.id.btnSaveTrustedWifi)
        btnToggleAccessibility = findViewById(R.id.btnToggleAccessibility)
        tvAccessibilityLastAction = findViewById(R.id.tvAccessibilityLastAction)
        btnTestTcpip = findViewById(R.id.btnTestTcpip)
        tvTestResult = findViewById(R.id.tvTestResult)

        applySystemBarInsets()

        lastKnownPaired = AdbConnectionManager.isPaired(this)
        loadTrustedWifiControls()

        btnToggleRepair.setOnClickListener {
            manualRepairMode = !manualRepairMode
            updatePairingSectionUi()
        }
        btnPairInApp.setOnClickListener { pairFromUi() }
        btnOpenDevOptions.setOnClickListener { openDeveloperOptions() }
        btnPairNotification.setOnClickListener { onNotificationPairClicked() }

        cbAutoAllowDialog.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setAutoAllowDialogEnabled(this, isChecked)
        }
        cbAllowAnyWifi.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setAllowAnyWifi(this, isChecked)
            etTrustedWifi.isEnabled = !isChecked
        }
        btnSaveTrustedWifi.setOnClickListener { saveTrustedWifiControls() }
        btnToggleAccessibility.setOnClickListener { toggleAccessibilityService() }

        btnTestTcpip.setOnClickListener { triggerTcpipTest() }
    }

    private fun loadTrustedWifiControls() {
        cbAutoAllowDialog.isChecked = AdbConnectionManager.isAutoAllowDialogEnabled(this)
        val allowAny = AdbConnectionManager.isAllowAnyWifi(this)
        cbAllowAnyWifi.isChecked = allowAny
        etTrustedWifi.setText(AdbConnectionManager.getTrustedWifiRaw(this))
        etTrustedWifi.isEnabled = !allowAny
    }

    private fun saveTrustedWifiControls() {
        AdbConnectionManager.setAutoAllowDialogEnabled(this, cbAutoAllowDialog.isChecked)
        AdbConnectionManager.setAllowAnyWifi(this, cbAllowAnyWifi.isChecked)
        AdbConnectionManager.setTrustedWifiRaw(this, etTrustedWifi.text.toString())

        val count = AdbConnectionManager.getTrustedWifiEntries(this).size
        tvTestResult.text = if (cbAllowAnyWifi.isChecked) {
            "Status: Saved Wi-Fi rules (allow any Wi-Fi network)."
        } else {
            "Status: Saved Wi-Fi rules ($count trusted network(s))."
        }
        refreshStatus()
    }

    private fun toggleAccessibilityService() {
        val currentlyEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)
        if (AdbConnectionManager.hasWriteSecureSettings(this)) {
            val targetState = !currentlyEnabled
            val ok = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
                this,
                targetState
            )
            if (ok) {
                tvTestResult.text = if (targetState) {
                    "Status: Accessibility service enabled via WRITE_SECURE_SETTINGS."
                } else {
                    "Status: Accessibility service disabled."
                }
                refreshStatus()
                return
            }
        }

        // Fallback: open system Accessibility settings if WRITE_SECURE_SETTINGS isn't granted
        tvTestResult.text = "Status: Opening Accessibility settings (enable Auto TCP/IP Wireless Debugging Helper)."
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun applySystemBarInsets() {
        val baseLeft = rootScrollView.paddingLeft
        val baseTop = rootScrollView.paddingTop
        val baseRight = rootScrollView.paddingRight
        val baseBottom = rootScrollView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootScrollView) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                baseLeft + insets.left,
                baseTop + insets.top,
                baseRight + insets.right,
                baseBottom + insets.bottom
            )
            WindowInsetsCompat.CONSUMED
        }
    }

    override fun onStart() {
        super.onStart()
        syncPairingStateAndDiscovery()
    }

    override fun onResume() {
        super.onResume()
        syncPairingStateAndDiscovery()
        refreshStatus()
    }

    override fun onStop() {
        stopMdnsDiscovery()
        super.onStop()
    }

    override fun onDestroy() {
        statusJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun syncPairingStateAndDiscovery() {
        val currentlyPaired = AdbConnectionManager.isPaired(this)
        if (currentlyPaired && !lastKnownPaired) {
            manualRepairMode = false
        }
        lastKnownPaired = currentlyPaired
        updatePairingSectionUi()
    }

    private fun updatePairingSectionUi() {
        val paired = AdbConnectionManager.isPaired(this)
        val shouldShowPairing = !paired || manualRepairMode

        btnToggleRepair.visibility = if (paired) View.VISIBLE else View.GONE
        btnToggleRepair.text = if (manualRepairMode) {
            "Hide Re-pair Options"
        } else {
            "Re-pair Wireless Debugging"
        }

        llPairingSection.visibility = if (shouldShowPairing) View.VISIBLE else View.GONE

        if (shouldShowPairing) {
            if (adbMdns == null) {
                tvMdnsStatus.text = "mDNS pairing port: Waiting for pairing dialog..."
                startMdnsDiscovery()
            }
        } else {
            stopMdnsDiscovery()
        }
    }

    private fun startMdnsDiscovery() {
        stopMdnsDiscovery()
        discoveredHost = null
        discoveredPort = -1
        runCatching {
            adbMdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
                val host = hostAddress?.hostAddress
                if (host == null || port <= 0) return@AdbMdns

                runOnUiThread {
                    val currentPortText = etPairingPort.text.toString().trim()
                    val shouldAutoFill = currentPortText.isEmpty() ||
                        currentPortText == discoveredPort.toString()

                    discoveredHost = host
                    discoveredPort = port
                    tvMdnsStatus.text = "mDNS detected pairing service: $host:$port"
                    if (shouldAutoFill) {
                        etPairingPort.setText(port.toString())
                    }
                }
            }.also { it.start() }
        }.onFailure { err ->
            tvMdnsStatus.text = "mDNS unavailable (${err.message}); enter port manually."
        }
    }

    private fun stopMdnsDiscovery() {
        runCatching { adbMdns?.stop() }
        adbMdns = null
    }

    private fun pairFromUi() {
        val port = etPairingPort.text.toString().trim().toIntOrNull()
        val code = etPairingCode.text.toString().trim()

        if (port == null || port !in 1..65535) {
            tvTestResult.text = "Status: Enter a valid pairing port (1-65535)."
            return
        }
        if (code.isEmpty()) {
            tvTestResult.text = "Status: Enter the 6-digit pairing code."
            return
        }

        val host = if (port == discoveredPort && !discoveredHost.isNullOrEmpty()) {
            discoveredHost!!
        } else {
            "127.0.0.1"
        }

        btnPairInApp.isEnabled = false
        tvTestResult.text = "Status: Pairing with $host:$port..."

        uiScope.launch {
            val resultMessage = withContext(Dispatchers.IO) {
                val manager = AdbConnectionManager.getInstance(applicationContext)
                try {
                    val paired = manager.pair(host, port, code)
                    if (!paired) {
                        return@withContext "Status: Pairing failed (wrong code or pairing dialog closed)."
                    }

                    AdbConnectionManager.setPaired(applicationContext, true)
                    val setup = AdbConnectionManager.applyPostPairingSetup(applicationContext)
                    "Status: ${setup.detail}"
                } catch (e: Exception) {
                    "Status: Pairing error - ${e.message ?: "Unknown error"}"
                } finally {
                    runCatching { manager.disconnect() }
                }
            }

            tvTestResult.text = resultMessage
            etPairingCode.text.clear()
            btnPairInApp.isEnabled = true

            if (AdbConnectionManager.isPaired(this@MainActivity)) {
                manualRepairMode = false
                lastKnownPaired = true
                stopMdnsDiscovery()
                etPairingPort.text.clear()
            }

            updatePairingSectionUi()
            refreshStatus()
        }
    }

    private fun renderStatusText(tcp5555Label: String) {
        val paired = AdbConnectionManager.isPaired(this)
        val hasWriteSecure = AdbConnectionManager.hasWriteSecureSettings(this)
        val hasKeys = AdbConnectionManager.hasSavedKeys(this)
        val a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)

        val timeoutMs = runCatching {
            Settings.Global.getLong(contentResolver, "adb_allowed_connection_time", -1L)
        }.getOrDefault(-1L)

        val timeoutLabel = when (timeoutMs) {
            0L -> "0 (Disabled)"
            -1L -> "Default / Unset"
            else -> "${timeoutMs}ms"
        }

        val wirelessAdbOn = runCatching {
            Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)

        val a11yLabel = when {
            WirelessAdbAccessibilityService.isConnected -> "Enabled (Running)"
            a11yEnabled -> "Enabled"
            else -> "Disabled"
        }

        btnToggleAccessibility.text = if (a11yEnabled) {
            "Disable Accessibility"
        } else {
            "Enable Accessibility"
        }

        tvAccessibilityLastAction.text =
            "Last auto-allow action: ${AdbConnectionManager.getLastAccessibilityAction(this)}"

        tvStatus.text = buildString {
            appendLine("Package: $packageName")
            appendLine("Pairing status: ${if (paired) "Paired" else "Not paired"}")
            appendLine("WRITE_SECURE_SETTINGS: ${if (hasWriteSecure) "Granted" else "Not granted"}")
            appendLine("adb_allowed_connection_time: $timeoutLabel")
            appendLine("Saved ADB key pair: ${if (hasKeys) "Present" else "Not created yet"}")
            appendLine("Wireless debugging: ${if (wirelessAdbOn) "ON" else "OFF"}")
            appendLine("Accessibility helper: $a11yLabel")
            append("ADB TCP 5555: $tcp5555Label")
        }
    }

    private fun refreshStatus() {
        renderStatusText("Checking...")
        statusJob?.cancel()
        statusJob = uiScope.launch {
            val open = AdbConnectionManager.isTcpipPortOpen(AdbConnectionManager.DEFAULT_TCPIP_PORT)
            renderStatusText(if (open) "Open" else "Closed")
        }
    }

    private fun onNotificationPairClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchNotificationPairingFlow()
    }

    private fun launchNotificationPairingFlow() {
        AdbPairingService.start(this)
        openDeveloperOptions()
    }

    private fun openDeveloperOptions() {
        val devSettingsIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(devSettingsIntent) }
            .onFailure { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun triggerTcpipTest() {
        btnTestTcpip.isEnabled = false
        tvTestResult.text = "Status: Queuing EnableTcpipWorker..."

        val request = OneTimeWorkRequestBuilder<EnableTcpipWorker>().build()
        val workManager = WorkManager.getInstance(this)

        workManager.enqueueUniqueWork(
            "manual_test_tcpip_5555",
            ExistingWorkPolicy.REPLACE,
            request
        )

        workManager.getWorkInfoByIdLiveData(request.id).observe(this) { info ->
            if (info == null) return@observe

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
                    refreshStatus()
                }
                WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                    tvTestResult.text = "Status: ${info.state.name}."
                    btnTestTcpip.isEnabled = true
                    refreshStatus()
                }
                WorkInfo.State.BLOCKED -> {
                    tvTestResult.text = "Status: Blocked."
                }
            }
        }
    }
}
