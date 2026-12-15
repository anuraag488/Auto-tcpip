package com.example.autotcpip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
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
        btnTestTcpip = findViewById(R.id.btnTestTcpip)
        tvTestResult = findViewById(R.id.tvTestResult)

        applySystemBarInsets()

        lastKnownPaired = AdbConnectionManager.isPaired(this)

        btnToggleRepair.setOnClickListener {
            manualRepairMode = !manualRepairMode
            updatePairingSectionUi()
        }
        btnPairInApp.setOnClickListener { pairFromUi() }
        btnOpenDevOptions.setOnClickListener { openDeveloperOptions() }
        btnPairNotification.setOnClickListener { onNotificationPairClicked() }
        btnTestTcpip.setOnClickListener { triggerTcpipTest() }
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
            // Pairing completed (e.g., via Notification) - exit repair mode immediately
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

        tvStatus.text = buildString {
            appendLine("Pairing status: ${if (paired) "Paired" else "Not paired"}")
            appendLine("WRITE_SECURE_SETTINGS: ${if (hasWriteSecure) "Granted" else "Not granted"}")
            appendLine("adb_allowed_connection_time: $timeoutLabel")
            appendLine("Saved ADB key pair: ${if (hasKeys) "Present" else "Not created yet"}")
            appendLine("Wireless debugging: ${if (wirelessAdbOn) "ON" else "OFF"}")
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
