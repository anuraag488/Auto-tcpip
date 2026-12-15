package com.example.autotcpip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvTestResult: TextView
    private lateinit var btnPair: Button
    private lateinit var btnTestTcpip: Button

    private val requestNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchPairingFlow()
        } else {
            tvTestResult.text = "Test status: Notification permission is required for inline pairing."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvTestResult = findViewById(R.id.tvTestResult)
        btnPair = findViewById(R.id.btnPair)
        btnTestTcpip = findViewById(R.id.btnTestTcpip)

        btnPair.setOnClickListener { onPairButtonClicked() }
        btnTestTcpip.setOnClickListener { triggerTcpipTest() }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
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

    private fun onPairButtonClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchPairingFlow()
    }

    private fun launchPairingFlow() {
        AdbPairingService.start(this)

        val devSettingsIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(devSettingsIntent) }
            .onFailure { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun triggerTcpipTest() {
        btnTestTcpip.isEnabled = false
        tvTestResult.text = "Test status: Queuing EnableTcpipWorker..."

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
                        "Test status: Attempt ${info.runAttemptCount} failed; retry scheduled (check Logcat)."
                    } else {
                        "Test status: Enqueued..."
                    }
                }
                WorkInfo.State.RUNNING -> {
                    tvTestResult.text = "Test status: Running (enabling wireless ADB and opening tcpip:5555)..."
                }
                WorkInfo.State.SUCCEEDED -> {
                    tvTestResult.text = "Test status: Succeeded. Port 5555 should now accept ADB connections."
                    btnTestTcpip.isEnabled = true
                    refreshStatus()
                }
                WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                    tvTestResult.text = "Test status: ${info.state.name}."
                    btnTestTcpip.isEnabled = true
                    refreshStatus()
                }
                WorkInfo.State.BLOCKED -> {
                    tvTestResult.text = "Test status: Blocked."
                }
            }
        }
    }
}
