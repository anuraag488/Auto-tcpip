package anu.autotcpip

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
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
import androidx.core.widget.NestedScrollView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AdbShellActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAdbShell: MaterialToolbar
    private lateinit var btnOpenAdbLogs: Button
    private lateinit var tvShellAdbBadge: TextView
    private lateinit var etShellCommand: EditText
    private lateinit var btnPresetId: Button
    private lateinit var btnPresetDisabled: Button
    private lateinit var btnPresetAdbSettings: Button
    private lateinit var btnPresetBattery: Button
    private lateinit var btnPresetAndroidVer: Button
    private lateinit var btnRunShell: Button
    private lateinit var btnShellHistory: Button
    private lateinit var btnCopyShellOutput: Button
    private lateinit var btnClearShellOutput: Button
    private lateinit var svShellOutput: NestedScrollView
    private lateinit var tvShellOutput: TextView

    private val outputBuilder = StringBuilder()
    private var runningJob: Job? = null
    private var pendingCommandAfterPerm: String? = null

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingCommandAfterPerm
        pendingCommandAfterPerm = null
        refreshAdbBadge()
        if (granted && !pending.isNullOrBlank()) {
            executeCommand(pending)
        } else if (!granted) {
            appendOutput("ERROR: ACCESS_LOCAL_NETWORK permission denied.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AdbLogStore.installCrashHandler(applicationContext)
        setContentView(R.layout.activity_adb_shell)

        rootContainer = findViewById(R.id.shellRootContainer)
        toolbarAdbShell = findViewById(R.id.toolbarAdbShell)
        btnOpenAdbLogs = findViewById(R.id.btnOpenAdbLogs)
        tvShellAdbBadge = findViewById(R.id.tvShellAdbBadge)
        etShellCommand = findViewById(R.id.etShellCommand)
        btnPresetId = findViewById(R.id.btnPresetId)
        btnPresetDisabled = findViewById(R.id.btnPresetDisabled)
        btnPresetAdbSettings = findViewById(R.id.btnPresetAdbSettings)
        btnPresetBattery = findViewById(R.id.btnPresetBattery)
        btnPresetAndroidVer = findViewById(R.id.btnPresetAndroidVer)
        btnRunShell = findViewById(R.id.btnRunShell)
        btnShellHistory = findViewById(R.id.btnShellHistory)
        btnCopyShellOutput = findViewById(R.id.btnCopyShellOutput)
        btnClearShellOutput = findViewById(R.id.btnClearShellOutput)
        svShellOutput = findViewById(R.id.svShellOutput)
        tvShellOutput = findViewById(R.id.tvShellOutput)

        toolbarAdbShell.setNavigationOnClickListener { finish() }
        btnOpenAdbLogs.setOnClickListener { startActivity(Intent(this, AdbLogsActivity::class.java)) }
        applySystemBarInsets()

        btnPresetId.setOnClickListener { runPreset("id") }
        btnPresetDisabled.setOnClickListener { runPreset("pm list packages -d") }
        btnPresetAdbSettings.setOnClickListener { runPreset("settings list global | grep adb") }
        btnPresetBattery.setOnClickListener { runPreset("dumpsys battery") }
        btnPresetAndroidVer.setOnClickListener {
            runPreset("echo Android $(getprop ro.build.version.release) API $(getprop ro.build.version.sdk) $(getprop ro.product.model)")
        }

        etShellCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                onRunOrStopClicked()
                true
            } else {
                false
            }
        }

        btnRunShell.setOnClickListener { onRunOrStopClicked() }
        btnShellHistory.setOnClickListener { showHistoryDialog() }
        btnCopyShellOutput.setOnClickListener { copyOutput() }
        btnClearShellOutput.setOnClickListener {
            outputBuilder.clear()
            tvShellOutput.text = "Output cleared."
        }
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

    private fun runPreset(cmd: String) {
        etShellCommand.setText(cmd)
        etShellCommand.setSelection(cmd.length)
        if (runningJob?.isActive != true) {
            executeCommand(cmd)
        }
    }

    private fun onRunOrStopClicked() {
        if (runningJob?.isActive == true) {
            runningJob?.cancel()
            runningJob = null
            btnRunShell.text = "Run"
            appendOutput("[cancelled by user]")
            return
        }
        val cmd = etShellCommand.text.toString().trim()
        if (cmd.isEmpty()) {
            Toast.makeText(applicationContext, "Enter a command first", Toast.LENGTH_SHORT).show()
            return
        }
        executeCommand(cmd)
    }

    private fun executeCommand(cmd: String) {
        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            pendingCommandAfterPerm = cmd
            requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
            return
        }

        AdbConnectionManager.addShellCommandHistory(this, cmd)
        appendOutput("$ $cmd")
        btnRunShell.text = "Stop"

        runningJob = uiScope.launch {
            try {
                val result = LocalAdbCommandRunner.runShellCommand(
                    context = this@AdbShellActivity,
                    command = cmd,
                    timeoutMs = 30_000L
                )
                val body = result.output.ifBlank { "(no output)" }
                appendOutput(body)
                val crashTag = if (result.shellCrashed) " [SHELL CRASHED]" else ""
                appendOutput("[exit: ${result.exitCode}]$crashTag${result.endpointLabel?.let { " ($it)" }.orEmpty()}\n")
                updateBadgeFromEndpoint(result.endpointLabel)
            } catch (_: CancellationException) {
                // Already handled by Stop click
            } finally {
                btnRunShell.text = "Run"
                runningJob = null
            }
        }
    }

    private fun showHistoryDialog() {
        val history = AdbConnectionManager.getShellCommandHistory(this)
        if (history.isEmpty()) {
            Toast.makeText(applicationContext, "No command history yet", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Recent Commands")
            .setItems(history.toTypedArray()) { _, which ->
                val selected = history[which]
                etShellCommand.setText(selected)
                etShellCommand.setSelection(selected.length)
            }
            .setNeutralButton("Clear History") { _, _ ->
                AdbConnectionManager.clearShellCommandHistory(this)
                Toast.makeText(applicationContext, "Command history cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyOutput() {
        val text = tvShellOutput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(applicationContext, "Nothing to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(ClipboardManager::class.java)
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("ADB Shell Output", text))
            Toast.makeText(applicationContext, "Output copied", Toast.LENGTH_SHORT).show()
        }
    }

    private fun appendOutput(line: String) {
        if (outputBuilder.isNotEmpty()) outputBuilder.append('\n')
        outputBuilder.append(line)
        if (outputBuilder.length > 120_000) {
            outputBuilder.delete(0, outputBuilder.length - 100_000)
        }
        tvShellOutput.text = outputBuilder.toString()
        svShellOutput.post { svShellOutput.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updateBadgeFromEndpoint(endpoint: String?) {
        if (endpoint == "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}") {
            tvShellAdbBadge.text = "PORT 5555 OPEN"
            tvShellAdbBadge.setBackgroundResource(R.drawable.bg_status_pill_ok)
            tvShellAdbBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
        } else {
            refreshAdbBadge()
        }
    }

    private fun refreshAdbBadge() {
        uiScope.launch {
            val open = AdbConnectionManager.isTcpipPortOpen(
                context = this@AdbShellActivity,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT
            )
            if (open) {
                tvShellAdbBadge.text = "PORT 5555 OPEN"
                tvShellAdbBadge.setBackgroundResource(R.drawable.bg_status_pill_ok)
                tvShellAdbBadge.setTextColor(ContextCompat.getColor(this@AdbShellActivity, R.color.status_ok_fg))
            } else {
                tvShellAdbBadge.text = "PORT 5555 CLOSED"
                tvShellAdbBadge.setBackgroundResource(R.drawable.bg_status_pill_off)
                tvShellAdbBadge.setTextColor(ContextCompat.getColor(this@AdbShellActivity, R.color.status_off_fg))
            }
        }
    }

    override fun onStart() {
        super.onStart()
        MainActivity.onUiActivityStarted()
    }

    override fun onResume() {
        super.onResume()
        refreshAdbBadge()
    }

    override fun onStop() {
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        runningJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }
}
