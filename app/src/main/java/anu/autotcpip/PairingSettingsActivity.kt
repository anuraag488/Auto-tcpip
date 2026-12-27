package anu.autotcpip

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

class PairingSettingsActivity : AppCompatActivity() {

    private enum class PendingAction {
        NONE,
        START_MDNS,
        PAIR_IN_APP,
        PAIR_NOTIFICATION,
        PAIR_ACCESSIBILITY
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarPairing: MaterialToolbar
    private lateinit var tvPairingBadge: TextView
    private lateinit var btnPairAccessibility: Button
    private lateinit var tvMdnsStatus: TextView
    private lateinit var etPairingPort: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var btnPairInApp: Button
    private lateinit var btnOpenDevOptions: Button
    private lateinit var btnPairNotification: Button
    private lateinit var tvPairingResult: TextView

    private var adbMdns: AdbMdns? = null
    private var discoveredHost: String? = null
    private var discoveredPort: Int = -1
    private var pendingAction: PendingAction = PendingAction.NONE
    private var autoRequestedLocalNet: Boolean = false

    private val requestPairingNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchNotificationPairingFlow()
        } else {
            tvPairingResult.text = "Status: Notification permission is required for notification pairing."
        }
    }

    private val requestAutoPairNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            showAppToast("Notification permission denied; Stop button won't appear in notifications")
        }
        onAccessibilityPairClicked(skipNotificationPrompt = true)
    }

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingAction
        pendingAction = PendingAction.NONE
        updatePairingStatusUi()

        if (!granted) {
            tvPairingResult.text =
                "Status: Local network permission (ACCESS_LOCAL_NETWORK) is required on Android 17+ for mDNS and pairing."
            return@registerForActivityResult
        }

        when (action) {
            PendingAction.START_MDNS -> startMdnsDiscovery()
            PendingAction.PAIR_IN_APP -> pairFromUi()
            PendingAction.PAIR_NOTIFICATION -> onNotificationPairClicked()
            PendingAction.PAIR_ACCESSIBILITY -> onAccessibilityPairClicked()
            PendingAction.NONE -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pairing_settings)

        rootContainer = findViewById(R.id.pairingRootContainer)
        toolbarPairing = findViewById(R.id.toolbarPairing)
        tvPairingBadge = findViewById(R.id.tvPairingBadge)
        btnPairAccessibility = findViewById(R.id.btnPairAccessibility)
        tvMdnsStatus = findViewById(R.id.tvMdnsStatus)
        etPairingPort = findViewById(R.id.etPairingPort)
        etPairingCode = findViewById(R.id.etPairingCode)
        btnPairInApp = findViewById(R.id.btnPairInApp)
        btnOpenDevOptions = findViewById(R.id.btnOpenDevOptions)
        btnPairNotification = findViewById(R.id.btnPairNotification)
        tvPairingResult = findViewById(R.id.tvPairingResult)

        toolbarPairing.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        etPairingCode.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE && btnPairInApp.isEnabled) {
                pairFromUi()
                true
            } else {
                false
            }
        }
        btnPairAccessibility.setOnClickListener { onAccessibilityPairClicked() }
        btnPairInApp.setOnClickListener { pairFromUi() }
        btnOpenDevOptions.setOnClickListener { openDeveloperOptions() }
        btnPairNotification.setOnClickListener { onNotificationPairClicked() }
    }


    override fun onStart() {
        super.onStart()
        MainActivity.onUiActivityStarted()
        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            tvMdnsStatus.text = "mDNS requires Local Network permission on Android 17+."
            if (!autoRequestedLocalNet) {
                autoRequestedLocalNet = true
                ensureLocalNetworkPermission(PendingAction.START_MDNS)
            }
        } else {
            startMdnsDiscovery()
        }
    }

    override fun onResume() {
        super.onResume()
        updatePairingStatusUi()
    }

    override fun onStop() {
        stopMdnsDiscovery()
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        stopMdnsDiscovery()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun updatePairingStatusUi() {
        val paired = AdbConnectionManager.isPaired(this)
        val autoPairingActive = AdbConnectionManager.isAutoPairingActive(this)

        tvPairingBadge.applyStatusPill(
            label = if (paired) "PAIRED" else "NOT PAIRED",
            state = if (paired) StatusPillState.OK else StatusPillState.OFF
        )

        btnPairAccessibility.text = if (autoPairingActive) {
            "Stop Auto-Pairing"
        } else {
            "Auto-Pair via Accessibility"
        }
    }

    private fun ensureLocalNetworkPermission(action: PendingAction): Boolean {
        if (AdbConnectionManager.hasLocalNetworkPermission(this)) return true
        pendingAction = action
        requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
        return false
    }

    private fun startMdnsDiscovery() {
        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            tvMdnsStatus.text = "mDNS requires Local Network permission on Android 17+."
            return
        }

        stopMdnsDiscovery()
        discoveredHost = null
        discoveredPort = -1
        tvMdnsStatus.text = "mDNS pairing port: Waiting for pairing dialog..."
        runCatching {
            val activityRef = WeakReference(this)
            adbMdns = AdbMdns(applicationContext, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
                val host = hostAddress?.hostAddress
                if (host == null || port <= 0) return@AdbMdns
                val act = activityRef.get() ?: return@AdbMdns

                act.runOnUiThread {
                    val liveAct = activityRef.get() ?: return@runOnUiThread
                    if (liveAct.isFinishing || liveAct.isDestroyed) return@runOnUiThread
                    val currentPortText = liveAct.etPairingPort.text.toString().trim()
                    val shouldAutoFill = currentPortText.isEmpty() ||
                        currentPortText == liveAct.discoveredPort.toString()

                    liveAct.discoveredHost = host
                    liveAct.discoveredPort = port
                    liveAct.tvMdnsStatus.text = "mDNS detected pairing service: $host:$port"
                    if (shouldAutoFill) {
                        liveAct.etPairingPort.setText(port.toString())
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

    private fun onAccessibilityPairClicked(skipNotificationPrompt: Boolean = false) {
        if (AdbConnectionManager.isAutoPairingActive(this)) {
            AdbConnectionManager.stopAutoPairingSession(this)
            WirelessAdbAccessibilityService.cancelActiveAutoPairing()
            AdbConnectionManager.cancelAutoPairingNotification(this)
            AdbConnectionManager.setLastAccessibilityAction(this, "Auto-pairing stopped by user")
            showAppToast("Auto-pairing stopped", longDuration = false)
            tvPairingResult.text = "Status: Auto-pairing stopped."
            updatePairingStatusUi()
            return
        }

        if (!ensureLocalNetworkPermission(PendingAction.PAIR_ACCESSIBILITY)) return

        val a11yReady = WirelessAdbAccessibilityService.isConnected ||
            AdbConnectionManager.isAccessibilityServiceEnabled(this)

        if (!a11yReady) {
            if (AdbConnectionManager.hasWriteSecureSettings(this)) {
                val enabled = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(this, true)
                if (!enabled) {
                    openAccessibilitySettingsForPairing()
                    return
                }
            } else {
                openAccessibilitySettingsForPairing()
                return
            }
        }

        if (!skipNotificationPrompt &&
            !AdbConnectionManager.hasNotificationPermission(this)
        ) {
            requestAutoPairNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        AdbConnectionManager.startAutoPairingSession(this, durationMs = 90_000L)
        AdbConnectionManager.showAutoPairingNotification(
            this,
            "Opening Developer Options to locate Wireless debugging..."
        )
        showAppToast("Auto-pairing started (tap Stop in notification to cancel)", longDuration = false)
        tvPairingResult.text =
            "Status: Auto-pairing armed. Opening Developer Options (tap Stop in notification to cancel)."
        updatePairingStatusUi()
        openDeveloperOptions()
    }

    private fun openAccessibilitySettingsForPairing() {
        val serviceLabel = getString(R.string.accessibility_service_label)
        showAppToast("Enable \"$serviceLabel\" in Accessibility")
        tvPairingResult.text =
            "Status: Enable '$serviceLabel' in Accessibility settings " +
                "(on Android 13+, allow 'Restricted settings' in App Info first if disabled), " +
                "then return and tap Auto-Pair via Accessibility."
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun pairFromUi() {
        if (!ensureLocalNetworkPermission(PendingAction.PAIR_IN_APP)) return

        val port = etPairingPort.text.toString().trim().toIntOrNull()
        val code = etPairingCode.text.toString().trim()

        if (port == null || port !in 1..65535) {
            tvPairingResult.text = "Status: Enter a valid pairing port (1-65535)."
            return
        }
        if (code.isEmpty()) {
            tvPairingResult.text = "Status: Enter the 6-digit pairing code."
            return
        }

        val detectedHost = discoveredHost
        val host = if (port == discoveredPort && !detectedHost.isNullOrEmpty()) detectedHost else "127.0.0.1"

        btnPairInApp.isEnabled = false
        tvPairingResult.text = "Status: Pairing with $host:$port..."

        uiScope.launch {
            val resultMessage = withContext(Dispatchers.IO) {
                LocalAdbCommandRunner.withExclusiveAdbAccess(applicationContext) {
                    val manager = AdbConnectionManager.getInstance(applicationContext)
                    try {
                        val paired = manager.pair(host, port, code)
                        if (!paired) {
                            AdbLogStore.logError(applicationContext, "Pairing", "pair $host:$port", "Pairing failed (wrong code or pairing dialog closed).")
                            return@withExclusiveAdbAccess "Status: Pairing failed (wrong code or pairing dialog closed)."
                        }
                        AdbConnectionManager.setPaired(applicationContext, true)
                        val setup = AdbConnectionManager.applyPostPairingSetup(applicationContext)
                        "Status: ${setup.detail}"
                    } catch (e: Exception) {
                        AdbLogStore.logError(applicationContext, "Pairing", "pair $host:$port", e.message ?: e.javaClass.simpleName)
                        "Status: Pairing error - ${e.message ?: "Unknown error"}"
                    } finally {
                        runCatching { manager.disconnect() }
                    }
                }
            }

            if (isFinishing || isDestroyed) return@launch
            tvPairingResult.text = resultMessage
            etPairingCode.text.clear()
            btnPairInApp.isEnabled = true

            if (AdbConnectionManager.isPaired(this@PairingSettingsActivity)) {
                etPairingPort.text.clear()
            }
            updatePairingStatusUi()
        }
    }

    private fun onNotificationPairClicked() {
        if (!ensureLocalNetworkPermission(PendingAction.PAIR_NOTIFICATION)) return
        if (!AdbConnectionManager.hasNotificationPermission(this)) {
            requestPairingNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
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

}
