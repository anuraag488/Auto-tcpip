package com.example.autotcpip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var tvStatus: TextView
    private lateinit var tvMdnsStatus: TextView
    private lateinit var etPairingPort: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var btnPairInApp: Button
    private lateinit var btnOpenDevOptions: Button
    private lateinit var btnPairNotification: Button
    private lateinit var btnTestTcpip: Button
    private lateinit var tvTestResult: TextView

    private var adbMdns: AdbMdns? = null
    private var discoveredHost: String? = null
    private var discoveredPort: Int = -1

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
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvMdnsStatus = findViewById(R.id.tvMdnsStatus)
        etPairingPort = findViewById(R.id.etPairingPort)
        etPairingCode = findViewById(R.id.etPairingCode)
        btnPairInApp = findViewById(R.id.btnPairInApp)
        btnOpenDevOptions = findViewById(R.id.btnOpenDevOptions)
        btnPairNotification = findViewById(R.id.btnPairNotification)
        btnTestTcpip = findViewById(R.id.btnTestTcpip)
        tvTestResult = findViewById(R.id.tvTestResult)

        btnPairInApp.setOnClickListener { pairFromUi() }
        btnOpenDevOptions.setOnClickListener { openDeveloperOptions() }
        btnPairNotification.setOnClickListener { onNotificationPairClicked() }
        btnTestTcpip.setOnClickListener { triggerTcpipTest() }
    }

    override fun onStart() {
        super.onStart()
        // Runs while visible in split-screen even when Settings has focus
        startMdnsDiscovery()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onStop() {
        stopMdnsDiscovery()
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun startMdnsDiscovery() {
        stopMdnsDiscovery()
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

                    val connected = manager.autoConnect(applicationContext, 10_000L)
                    if (connected) {
                        val grantCmd =
                            "shell:pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
                        manager.openStream(grantCmd).use { stream ->
                            stream.openInputStream().bufferedReader().readText()
                        }
                        "Status: Paired and WRITE_SECURE_SETTINGS granted."
                    } else {
                        "Status: Paired, but auto-connect failed. Keep Wireless Debugging ON and tap Test tcpip 5555."
                    }
                } catch (e: Exception) {
                    "Status: Pairing error - ${e.message ?: "Unknown error"}"
                } finally {
                    runCatching { manager.disconnect() }
                }
            }

            tvTestResult.text = resultMessage
            etPairingCode.text.clear()
            btnPairInApp.isEnabled = true
            refreshStatus()
        }
    }

    private fun refreshStatus() {
        val hasWriteSecure = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

        val hasKeys = File(filesDir, "adb_private.key").exists() &&
            File(filesDir, "adb_cert.der").exists()

        val wirelessAdbOn = runCatching {
            Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)

        tvStatus.text = buildString {
            appendLine("WRITE_SECURE_SETTINGS: ${if (hasWriteSecure) "Granted" else "Not granted"}")
            appendLine("Saved ADB key pair: ${if (hasKeys) "Present" else "Not created yet"}")
            append("Wireless debugging: ${if (wirelessAdbOn) "ON" else "OFF"}")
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
                    tvTestResult.text = "Status: Running (enabling wireless ADB and opening tcpip:5555)..."
                }
                WorkInfo.State.SUCCEEDED -> {
                    tvTestResult.text = "Status: Succeeded. Port 5555 should now accept ADB connections."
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
