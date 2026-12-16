package anu.autotcpip

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class PendingLocalNetworkAction {
        NONE,
        START_MDNS,
        PAIR_IN_APP,
        PAIR_NOTIFICATION,
        PAIR_ACCESSIBILITY,
        TEST_TCPIP
    }

    private data class InstalledAppEntry(
        val packageName: String,
        val label: String,
        val isSystemApp: Boolean
    )

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: FrameLayout
    private lateinit var rootScrollView: NestedScrollView
    private lateinit var btnRefreshStatus: Button
    private lateinit var tvTcpipBadge: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnToggleRepair: Button
    private lateinit var llPairingSection: LinearLayout
    private lateinit var btnPairAccessibility: Button
    private lateinit var tvMdnsStatus: TextView
    private lateinit var etPairingPort: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var btnPairInApp: Button
    private lateinit var btnOpenDevOptions: Button
    private lateinit var btnPairNotification: Button
    private lateinit var cbStartOnBoot: MaterialSwitch
    private lateinit var cbStartOnUiOpen: MaterialSwitch
    private lateinit var cbNotifyWhenDone: MaterialSwitch
    private lateinit var btnBatteryOptimization: Button
    private lateinit var cbEnablePackageInstaller: MaterialSwitch
    private lateinit var cbInstallerSkipUi: MaterialSwitch
    private lateinit var llSkipUiScope: LinearLayout
    private lateinit var rgSkipUiMode: RadioGroup
    private lateinit var rbSkipUiAllPackages: RadioButton
    private lateinit var rbSkipUiSelectedPackages: RadioButton
    private lateinit var llSkipUiSelectedControls: LinearLayout
    private lateinit var tvSkipUiSelectedSummary: TextView
    private lateinit var btnSelectSkipUiPackages: Button
    private lateinit var cbInstallerSessionFallback: MaterialSwitch
    private lateinit var cbInstallerUsePlayStore: MaterialSwitch
    private lateinit var cbInstallerAllowDowngrade: MaterialSwitch
    private lateinit var cbInstallerAllowTest: MaterialSwitch
    private lateinit var cbInstallerGrantPerms: MaterialSwitch
    private lateinit var cbInstallerBypassLowSdk: MaterialSwitch
    private lateinit var btnInstallPackageFile: Button
    private lateinit var cbAutoAllowDialog: MaterialSwitch
    private lateinit var cbAllowAnyWifi: MaterialSwitch
    private lateinit var etTrustedWifi: EditText
    private lateinit var btnAddCurrentWifi: Button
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
    private var pendingLocalNetworkAction: PendingLocalNetworkAction = PendingLocalNetworkAction.NONE
    private var autoRequestedLocalNetworkForMdns: Boolean = false

    private val requestPairingNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchNotificationPairingFlow()
        } else {
            tvTestResult.text = "Status: Notification permission is required for notification pairing."
        }
    }

    private val requestAutoPairNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            showToast("Notification permission denied; Stop button won't appear in notifications")
        }
        onAccessibilityPairClicked(skipNotificationPrompt = true)
    }

    private val requestStatusNotificationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            tvTestResult.text = "Status: Background notifications enabled."
        } else {
            tvTestResult.text =
                "Status: Notification permission denied; background progress/done alerts won't appear until allowed."
        }
    }

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingLocalNetworkAction
        pendingLocalNetworkAction = PendingLocalNetworkAction.NONE
        refreshStatus()

        if (!granted) {
            tvTestResult.text =
                "Status: Local network permission (ACCESS_LOCAL_NETWORK) is required on Android 17+ for mDNS and local ADB."
            return@registerForActivityResult
        }

        when (action) {
            PendingLocalNetworkAction.START_MDNS -> startMdnsDiscovery()
            PendingLocalNetworkAction.PAIR_IN_APP -> pairFromUi()
            PendingLocalNetworkAction.PAIR_NOTIFICATION -> onNotificationPairClicked()
            PendingLocalNetworkAction.PAIR_ACCESSIBILITY -> onAccessibilityPairClicked()
            PendingLocalNetworkAction.TEST_TCPIP -> triggerTcpipTest()
            PendingLocalNetworkAction.NONE -> Unit
        }
    }

    private val requestLocationPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            fetchAndAddCurrentWifi()
        } else {
            tvTestResult.text = "Status: Location permission denied. Checking local ADB fallback..."
            fetchAndAddCurrentWifi(skipPermissionPrompt = true)
        }
    }

    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val unrestricted = isIgnoringBatteryOptimizations()
        tvTestResult.text = if (unrestricted) {
            "Status: Battery optimization disabled (Unrestricted)."
        } else {
            "Status: Battery optimization is still enabled."
        }
        refreshStatus()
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
        rootScrollView = findViewById(R.id.rootScrollView)
        btnRefreshStatus = findViewById(R.id.btnRefreshStatus)
        tvTcpipBadge = findViewById(R.id.tvTcpipBadge)
        tvStatus = findViewById(R.id.tvStatus)
        btnToggleRepair = findViewById(R.id.btnToggleRepair)
        llPairingSection = findViewById(R.id.llPairingSection)
        btnPairAccessibility = findViewById(R.id.btnPairAccessibility)
        tvMdnsStatus = findViewById(R.id.tvMdnsStatus)
        etPairingPort = findViewById(R.id.etPairingPort)
        etPairingCode = findViewById(R.id.etPairingCode)
        btnPairInApp = findViewById(R.id.btnPairInApp)
        btnOpenDevOptions = findViewById(R.id.btnOpenDevOptions)
        btnPairNotification = findViewById(R.id.btnPairNotification)
        cbStartOnBoot = findViewById(R.id.cbStartOnBoot)
        cbStartOnUiOpen = findViewById(R.id.cbStartOnUiOpen)
        cbNotifyWhenDone = findViewById(R.id.cbNotifyWhenDone)
        btnBatteryOptimization = findViewById(R.id.btnBatteryOptimization)
        cbEnablePackageInstaller = findViewById(R.id.cbEnablePackageInstaller)
        cbInstallerSkipUi = findViewById(R.id.cbInstallerSkipUi)
        llSkipUiScope = findViewById(R.id.llSkipUiScope)
        rgSkipUiMode = findViewById(R.id.rgSkipUiMode)
        rbSkipUiAllPackages = findViewById(R.id.rbSkipUiAllPackages)
        rbSkipUiSelectedPackages = findViewById(R.id.rbSkipUiSelectedPackages)
        llSkipUiSelectedControls = findViewById(R.id.llSkipUiSelectedControls)
        tvSkipUiSelectedSummary = findViewById(R.id.tvSkipUiSelectedSummary)
        btnSelectSkipUiPackages = findViewById(R.id.btnSelectSkipUiPackages)
        cbInstallerSessionFallback = findViewById(R.id.cbInstallerSessionFallback)
        cbInstallerUsePlayStore = findViewById(R.id.cbInstallerUsePlayStore)
        cbInstallerAllowDowngrade = findViewById(R.id.cbInstallerAllowDowngrade)
        cbInstallerAllowTest = findViewById(R.id.cbInstallerAllowTest)
        cbInstallerGrantPerms = findViewById(R.id.cbInstallerGrantPerms)
        cbInstallerBypassLowSdk = findViewById(R.id.cbInstallerBypassLowSdk)
        btnInstallPackageFile = findViewById(R.id.btnInstallPackageFile)
        cbAutoAllowDialog = findViewById(R.id.cbAutoAllowDialog)
        cbAllowAnyWifi = findViewById(R.id.cbAllowAnyWifi)
        etTrustedWifi = findViewById(R.id.etTrustedWifi)
        btnAddCurrentWifi = findViewById(R.id.btnAddCurrentWifi)
        btnSaveTrustedWifi = findViewById(R.id.btnSaveTrustedWifi)
        btnToggleAccessibility = findViewById(R.id.btnToggleAccessibility)
        tvAccessibilityLastAction = findViewById(R.id.tvAccessibilityLastAction)
        btnTestTcpip = findViewById(R.id.btnTestTcpip)
        tvTestResult = findViewById(R.id.tvTestResult)

        applySystemBarInsets()

        cbInstallerBypassLowSdk.visibility =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) View.VISIBLE else View.GONE

        lastKnownPaired = AdbConnectionManager.isPaired(this)
        loadPreferencesAndControls()

        btnRefreshStatus.setOnClickListener {
            tvTestResult.text = "Status: Refreshed."
            refreshStatus()
        }
        btnToggleRepair.setOnClickListener {
            manualRepairMode = !manualRepairMode
            updatePairingSectionUi()
        }
        btnPairAccessibility.setOnClickListener { onAccessibilityPairClicked() }
        btnPairInApp.setOnClickListener { pairFromUi() }
        btnOpenDevOptions.setOnClickListener { openDeveloperOptions() }
        btnPairNotification.setOnClickListener { onNotificationPairClicked() }

        cbStartOnBoot.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setStartOnBootEnabled(this, isChecked)
            tvTestResult.text = "Status: Start on boot ${if (isChecked) "enabled" else "disabled"}."
        }
        cbStartOnUiOpen.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setStartOnUiOpenEnabled(this, isChecked)
            tvTestResult.text = "Status: Start when opening UI ${if (isChecked) "enabled" else "disabled"}."
        }
        cbNotifyWhenDone.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setNotifyWhenDoneEnabled(this, isChecked)
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestStatusNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvTestResult.text =
                    "Status: Background tcpip 5555 notifications ${if (isChecked) "enabled" else "disabled"}."
            }
        }
        btnBatteryOptimization.setOnClickListener { onBatteryOptimizationClicked() }

        cbEnablePackageInstaller.setOnCheckedChangeListener { _, isChecked ->
            val ok = AdbConnectionManager.setPackageInstallerEnabled(this, isChecked)
            val msg = if (ok) {
                if (isChecked) {
                    "System package installer enabled (.apk, .apks, .xapk, .apkm, .zip)."
                } else {
                    "System package installer disabled."
                }
            } else {
                "Failed updating package installer registration."
            }
            tvTestResult.text = "Status: $msg"
            refreshStatus()
        }
        cbInstallerSkipUi.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerSkipUi(this, isChecked)
            updateSkipUiControlsVisibility()
            if (isChecked && !AdbConnectionManager.hasNotificationPermission(this)) {
                requestStatusNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                tvTestResult.text =
                    "Status: Skip installer UI ${if (isChecked) "enabled (will install via notification)" else "disabled"}."
            }
            refreshStatus()
        }
        rgSkipUiMode.setOnCheckedChangeListener { _, checkedId ->
            val allPackages = checkedId == R.id.rbSkipUiAllPackages
            AdbConnectionManager.setInstallerSkipUiAllPackages(this, allPackages)
            updateSkipUiControlsVisibility()
            tvTestResult.text = if (allPackages) {
                "Status: Skip UI set to all packages."
            } else {
                val count = AdbConnectionManager.getInstallerSkipUiPackages(this).size
                "Status: Skip UI set to selected packages only ($count selected)."
            }
            refreshStatus()
        }
        btnSelectSkipUiPackages.setOnClickListener { openSkipUiPackagePickerDialog() }

        cbInstallerSessionFallback.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerSessionFallbackEnabled(this, isChecked)
            tvTestResult.text =
                "Status: Android PackageInstaller fallback ${if (isChecked) "enabled" else "disabled"}."
        }
        cbInstallerUsePlayStore.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerUsePlayStore(this, isChecked)
            tvTestResult.text =
                "Status: Installer package ${if (isChecked) "set to Google Play Store (com.android.vending)" else "left as default"}."
        }
        cbInstallerAllowDowngrade.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerAllowDowngrade(this, isChecked)
        }
        cbInstallerAllowTest.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerAllowTest(this, isChecked)
        }
        cbInstallerGrantPerms.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerGrantPerms(this, isChecked)
        }
        cbInstallerBypassLowSdk.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setInstallerBypassLowSdk(this, isChecked)
        }
        btnInstallPackageFile.setOnClickListener {
            pickPackageFilesLauncher.launch(arrayOf("*/*"))
        }

        cbAutoAllowDialog.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setAutoAllowDialogEnabled(this, isChecked)
            if (isChecked &&
                !AdbConnectionManager.hasWriteSecureSettings(this) &&
                !AdbConnectionManager.isAccessibilityServiceEnabled(this)
            ) {
                showToast("Enable Accessibility service to auto-allow network prompts")
            }
        }
        cbAllowAnyWifi.setOnCheckedChangeListener { _, isChecked ->
            AdbConnectionManager.setAllowAnyWifi(this, isChecked)
            etTrustedWifi.isEnabled = !isChecked
        }
        btnAddCurrentWifi.setOnClickListener { onAddCurrentWifiClicked() }
        btnSaveTrustedWifi.setOnClickListener { saveTrustedWifiControls() }
        btnToggleAccessibility.setOnClickListener { toggleAccessibilityService() }

        btnTestTcpip.setOnClickListener { triggerTcpipTest() }

        if (savedInstanceState == null &&
            AdbConnectionManager.isStartOnUiOpenEnabled(this) &&
            AdbConnectionManager.isPaired(this)
        ) {
            triggerTcpipTest()
        }
    }

    private fun updateSkipUiControlsVisibility() {
        val skipUi = AdbConnectionManager.isInstallerSkipUi(this)
        val allPackages = AdbConnectionManager.isInstallerSkipUiAllPackages(this)
        llSkipUiScope.visibility = if (skipUi) View.VISIBLE else View.GONE
        llSkipUiSelectedControls.visibility = if (skipUi && !allPackages) View.VISIBLE else View.GONE

        val selected = AdbConnectionManager.getInstallerSkipUiPackages(this).sorted()
        tvSkipUiSelectedSummary.text = if (selected.isEmpty()) {
            "Selected packages: None (tap Select Packages to pick apps)"
        } else {
            val preview = selected.take(4).joinToString(", ")
            val more = if (selected.size > 4) " +${selected.size - 4} more" else ""
            "Selected packages (${selected.size}): $preview$more"
        }
        btnSelectSkipUiPackages.text = if (selected.isEmpty()) {
            "Select Packages..."
        } else {
            "Select Packages (${selected.size} selected)"
        }
    }

    private fun openSkipUiPackagePickerDialog() {
        btnSelectSkipUiPackages.isEnabled = false
        tvTestResult.text = "Status: Loading installed packages..."

        uiScope.launch {
            val selectedSet = AdbConnectionManager.getInstallerSkipUiPackages(this@MainActivity)
                .toMutableSet()

            val allApps = withContext(Dispatchers.IO) {
                loadInstalledAppsForPicker(selectedSet)
            }
            btnSelectSkipUiPackages.isEnabled = true

            if (isFinishing || isDestroyed) return@launch

            val dp = resources.displayMetrics.density
            fun dpPx(v: Int): Int = (v * dp).toInt()

            val container = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpPx(18), dpPx(12), dpPx(18), dpPx(4))
            }

            val etSearch = EditText(this@MainActivity).apply {
                hint = "Search apps or type a package name"
                isSingleLine = true
            }
            container.addView(etSearch)

            val cbShowSystem = CheckBox(this@MainActivity).apply {
                text = "Show system apps"
                isChecked = false
            }
            container.addView(cbShowSystem)

            val actionsRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val btnSelectVisible = Button(this@MainActivity).apply {
                text = "Select All"
                textSize = 12f
            }
            val btnClearAll = Button(this@MainActivity).apply {
                text = "Clear"
                textSize = 12f
            }
            val btnAddCustom = Button(this@MainActivity).apply {
                text = "Add Typed"
                textSize = 12f
            }
            val btnLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            actionsRow.addView(btnSelectVisible, btnLp)
            actionsRow.addView(btnClearAll, btnLp)
            actionsRow.addView(btnAddCustom, btnLp)
            container.addView(actionsRow)

            val tvCount = TextView(this@MainActivity).apply {
                textSize = 12f
                setPadding(0, dpPx(4), 0, dpPx(6))
            }
            container.addView(tvCount)

            val listView = ListView(this@MainActivity).apply {
                choiceMode = ListView.CHOICE_MODE_MULTIPLE
            }
            container.addView(
                listView,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpPx(320))
            )

            val workingApps = allApps.toMutableList()
            var displayedEntries: List<InstalledAppEntry> = emptyList()

            fun updateCountLabel() {
                tvCount.text = "Selected: ${selectedSet.size} package(s)"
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

                val displayLabels = displayedEntries.map { "${it.label}\n${it.packageName}" }
                listView.adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_list_item_multiple_choice,
                    displayLabels
                )
                for (i in displayedEntries.indices) {
                    listView.setItemChecked(i, displayedEntries[i].packageName in selectedSet)
                }
                updateCountLabel()
            }

            listView.setOnItemClickListener { _, _, position, _ ->
                val item = displayedEntries.getOrNull(position) ?: return@setOnItemClickListener
                if (listView.isItemChecked(position)) {
                    selectedSet.add(item.packageName)
                } else {
                    selectedSet.remove(item.packageName)
                }
                updateCountLabel()
            }

            etSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    refreshList()
                }
            })

            cbShowSystem.setOnCheckedChangeListener { _, _ -> refreshList() }

            btnSelectVisible.setOnClickListener {
                for (i in displayedEntries.indices) {
                    selectedSet.add(displayedEntries[i].packageName)
                    listView.setItemChecked(i, true)
                }
                updateCountLabel()
            }

            btnClearAll.setOnClickListener {
                selectedSet.clear()
                for (i in displayedEntries.indices) {
                    listView.setItemChecked(i, false)
                }
                updateCountLabel()
            }

            btnAddCustom.setOnClickListener {
                val typed = etSearch.text.toString().trim()
                val validPkg = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""").matches(typed)
                if (!validPkg) {
                    showToast("Enter a valid package name (e.g. com.example.app)", longDuration = false)
                    return@setOnClickListener
                }
                selectedSet.add(typed)
                if (workingApps.none { it.packageName.equals(typed, ignoreCase = true) }) {
                    workingApps.add(
                        InstalledAppEntry(
                            packageName = typed,
                            label = "$typed (custom)",
                            isSystemApp = false
                        )
                    )
                }
                etSearch.text.clear()
                refreshList()
            }

            refreshList()

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Skip UI Packages")
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    AdbConnectionManager.setInstallerSkipUiPackages(this@MainActivity, selectedSet)
                    updateSkipUiControlsVisibility()
                    tvTestResult.text =
                        "Status: Saved ${selectedSet.size} Skip-UI package(s)."
                    refreshStatus()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun loadInstalledAppsForPicker(preselected: Set<String>): List<InstalledAppEntry> {
        val pm = packageManager
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        val byPkg = LinkedHashMap<String, InstalledAppEntry>()
        for (app in installed) {
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            val label = runCatching { pm.getApplicationLabel(app).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: app.packageName
            byPkg[app.packageName] = InstalledAppEntry(
                packageName = app.packageName,
                label = label,
                isSystemApp = isSystem
            )
        }

        for (pkg in preselected) {
            if (!byPkg.containsKey(pkg)) {
                byPkg[pkg] = InstalledAppEntry(
                    packageName = pkg,
                    label = "$pkg (not installed)",
                    isSystemApp = false
                )
            }
        }

        return byPkg.values.toList()
    }

    private fun showToast(message: String, longDuration: Boolean = true) {
        Toast.makeText(
            applicationContext,
            message,
            if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        ).show()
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

    private fun ensureLocalNetworkPermission(action: PendingLocalNetworkAction): Boolean {
        if (AdbConnectionManager.hasLocalNetworkPermission(this)) {
            return true
        }
        pendingLocalNetworkAction = action
        requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
        return false
    }

    private fun onAccessibilityPairClicked(skipNotificationPrompt: Boolean = false) {
        if (AdbConnectionManager.isAutoPairingActive(this)) {
            AdbConnectionManager.stopAutoPairingSession(this)
            WirelessAdbAccessibilityService.cancelActiveAutoPairing()
            AdbConnectionManager.cancelAutoPairingNotification(this)
            AdbConnectionManager.setLastAccessibilityAction(this, "Auto-pairing stopped by user")
            showToast("Auto-pairing stopped", longDuration = false)
            tvTestResult.text = "Status: Auto-pairing stopped."
            updatePairingSectionUi()
            refreshStatus()
            return
        }

        if (!ensureLocalNetworkPermission(PendingLocalNetworkAction.PAIR_ACCESSIBILITY)) {
            return
        }

        val a11yReady = WirelessAdbAccessibilityService.isConnected ||
            AdbConnectionManager.isAccessibilityServiceEnabled(this)

        if (!a11yReady) {
            if (AdbConnectionManager.hasWriteSecureSettings(this)) {
                val enabled = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
                    this,
                    true
                )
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
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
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
        showToast("Auto-pairing started (tap Stop in notification to cancel)", longDuration = false)
        tvTestResult.text =
            "Status: Auto-pairing armed. Opening Developer Options (tap Stop in notification to cancel)."
        updatePairingSectionUi()
        openDeveloperOptions()
    }

    private fun openAccessibilitySettingsForPairing() {
        val serviceLabel = getString(R.string.accessibility_service_label)
        showToast("Enable \"$serviceLabel\" in Accessibility")
        tvTestResult.text =
            "Status: Enable '$serviceLabel' in Accessibility settings " +
                "(on Android 13+, allow 'Restricted settings' in App Info first if disabled), " +
                "then return and tap Auto-Pair via Accessibility."
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun onBatteryOptimizationClicked() {
        if (!isIgnoringBatteryOptimizations()) {
            val requestIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            if (runCatching { batteryOptLauncher.launch(requestIntent) }.isSuccess) {
                return
            }
        }

        val appDetailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        runCatching { batteryOptLauncher.launch(appDetailsIntent) }
            .onFailure {
                runCatching {
                    batteryOptLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
    }

    private fun loadPreferencesAndControls() {
        cbStartOnBoot.isChecked = AdbConnectionManager.isStartOnBootEnabled(this)
        cbStartOnUiOpen.isChecked = AdbConnectionManager.isStartOnUiOpenEnabled(this)
        cbNotifyWhenDone.isChecked = AdbConnectionManager.isNotifyWhenDoneEnabled(this)
        cbEnablePackageInstaller.isChecked = AdbConnectionManager.isPackageInstallerEnabled(this)
        cbInstallerSkipUi.isChecked = AdbConnectionManager.isInstallerSkipUi(this)
        if (AdbConnectionManager.isInstallerSkipUiAllPackages(this)) {
            rbSkipUiAllPackages.isChecked = true
        } else {
            rbSkipUiSelectedPackages.isChecked = true
        }
        updateSkipUiControlsVisibility()
        cbInstallerSessionFallback.isChecked = AdbConnectionManager.isInstallerSessionFallbackEnabled(this)
        cbInstallerUsePlayStore.isChecked = AdbConnectionManager.isInstallerUsePlayStore(this)
        cbInstallerAllowDowngrade.isChecked = AdbConnectionManager.isInstallerAllowDowngrade(this)
        cbInstallerAllowTest.isChecked = AdbConnectionManager.isInstallerAllowTest(this)
        cbInstallerGrantPerms.isChecked = AdbConnectionManager.isInstallerGrantPerms(this)
        cbInstallerBypassLowSdk.isChecked = AdbConnectionManager.isInstallerBypassLowSdk(this)
        cbAutoAllowDialog.isChecked = AdbConnectionManager.isAutoAllowDialogEnabled(this)
        val allowAny = AdbConnectionManager.isAllowAnyWifi(this)
        cbAllowAnyWifi.isChecked = allowAny
        etTrustedWifi.setText(AdbConnectionManager.getTrustedWifiRaw(this))
        etTrustedWifi.isEnabled = !allowAny
    }

    private fun onAddCurrentWifiClicked() {
        val hasLocationPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasLocationPerm) {
            requestLocationPerm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        fetchAndAddCurrentWifi()
    }

    private fun fetchAndAddCurrentWifi(skipPermissionPrompt: Boolean = false) {
        btnAddCurrentWifi.isEnabled = false
        tvTestResult.text = "Status: Reading current Wi-Fi SSID..."

        uiScope.launch {
            val result = AdbConnectionManager.getCurrentWifiSsid(this@MainActivity)
            btnAddCurrentWifi.isEnabled = true

            when (result) {
                is CurrentWifiSsidResult.Found -> {
                    val ssid = result.ssid
                    val currentLines = etTrustedWifi.text.toString()
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toMutableList()

                    val alreadyPresent = currentLines.any {
                        it.trim('"').equals(ssid, ignoreCase = true)
                    }

                    if (alreadyPresent) {
                        tvTestResult.text = "Status: \"$ssid\" is already in the trusted Wi-Fi list."
                    } else {
                        currentLines.add(ssid)
                        val updatedText = currentLines.joinToString("\n")
                        etTrustedWifi.setText(updatedText)
                        AdbConnectionManager.setTrustedWifiRaw(this@MainActivity, updatedText)
                        tvTestResult.text = "Status: Added \"$ssid\" to trusted Wi-Fi list and saved."
                    }
                }
                CurrentWifiSsidResult.NotOnWifi -> {
                    tvTestResult.text = "Status: Not currently connected to Wi-Fi."
                }
                CurrentWifiSsidResult.PermissionRequired -> {
                    if (!skipPermissionPrompt) {
                        requestLocationPerm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                    } else {
                        tvTestResult.text =
                            "Status: Location permission required to read Wi-Fi SSID (or enter it manually)."
                    }
                }
                CurrentWifiSsidResult.LocationDisabled -> {
                    tvTestResult.text =
                        "Status: Turn on device Location temporarily to read Wi-Fi SSID (or enter it manually)."
                }
                is CurrentWifiSsidResult.Unavailable -> {
                    tvTestResult.text = "Status: ${result.reason}"
                }
            }
        }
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
                val msg = if (targetState) {
                    "Accessibility service enabled."
                } else {
                    "Accessibility service disabled."
                }
                showToast(msg, longDuration = false)
                tvTestResult.text = "Status: $msg"
                refreshStatus()
                return
            }
        }

        val serviceLabel = getString(R.string.accessibility_service_label)
        showToast(
            if (currentlyEnabled) {
                "Disable \"$serviceLabel\" in Accessibility"
            } else {
                "Enable \"$serviceLabel\" in Accessibility"
            }
        )
        tvTestResult.text = "Status: Opening Accessibility settings ($serviceLabel)."
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    override fun onStart() {
        super.onStart()
        isUiOpen = true
        syncPairingStateAndDiscovery()
    }

    override fun onResume() {
        super.onResume()
        isUiOpen = true
        syncPairingStateAndDiscovery()
        refreshStatus()
    }

    override fun onStop() {
        isUiOpen = false
        stopMdnsDiscovery()
        super.onStop()
    }

    override fun onDestroy() {
        isUiOpen = false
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
        val autoPairingActive = AdbConnectionManager.isAutoPairingActive(this)
        val shouldShowPairing = !paired || manualRepairMode || autoPairingActive

        btnToggleRepair.visibility = if (paired) View.VISIBLE else View.GONE
        btnToggleRepair.text = if (manualRepairMode) {
            "Hide Re-pair Options"
        } else {
            "Re-pair Wireless Debugging"
        }

        btnPairAccessibility.text = if (autoPairingActive) {
            "Stop Auto-Pairing"
        } else {
            "Auto-Pair via Accessibility"
        }

        llPairingSection.visibility = if (shouldShowPairing) View.VISIBLE else View.GONE

        if (shouldShowPairing) {
            if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
                tvMdnsStatus.text = "mDNS requires Local Network permission on Android 17+."
                if (!autoRequestedLocalNetworkForMdns) {
                    autoRequestedLocalNetworkForMdns = true
                    ensureLocalNetworkPermission(PendingLocalNetworkAction.START_MDNS)
                }
            } else if (adbMdns == null) {
                tvMdnsStatus.text = "mDNS pairing port: Waiting for pairing dialog..."
                startMdnsDiscovery()
            }
        } else {
            stopMdnsDiscovery()
        }
    }

    private fun startMdnsDiscovery() {
        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            tvMdnsStatus.text = "mDNS requires Local Network permission on Android 17+."
            return
        }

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
        if (!ensureLocalNetworkPermission(PendingLocalNetworkAction.PAIR_IN_APP)) {
            return
        }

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

    private fun renderStatusText(tcp5555Label: String, tcp5555Open: Boolean?) {
        updateTcpipBadge(tcp5555Open)

        val paired = AdbConnectionManager.isPaired(this)
        val hasWriteSecure = AdbConnectionManager.hasWriteSecureSettings(this)
        val hasLocalNet = AdbConnectionManager.hasLocalNetworkPermission(this)
        val hasKeys = AdbConnectionManager.hasSavedKeys(this)
        val a11yEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(this)
        val batteryUnrestricted = isIgnoringBatteryOptimizations()
        val adbEnabled = AdbConnectionManager.isAdbEnabled(this)
        val installerEnabled = AdbConnectionManager.isPackageInstallerEnabled(this)
        val skipUi = AdbConnectionManager.isInstallerSkipUi(this)
        val skipUiAll = AdbConnectionManager.isInstallerSkipUiAllPackages(this)
        val skipUiPkgCount = AdbConnectionManager.getInstallerSkipUiPackages(this).size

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

        val installerLabel = when {
            installerEnabled && skipUi && skipUiAll -> "Enabled (Skip UI: All)"
            installerEnabled && skipUi -> "Enabled (Skip UI: $skipUiPkgCount selected)"
            installerEnabled -> "Enabled"
            else -> "Disabled"
        }

        btnBatteryOptimization.text = if (batteryUnrestricted) {
            "Battery Optimization (Unrestricted)"
        } else {
            "Disable Battery Optimization"
        }

        btnToggleAccessibility.text = if (a11yEnabled) {
            "Disable Accessibility Helper"
        } else {
            "Enable Accessibility Helper"
        }

        tvAccessibilityLastAction.text =
            "Last accessibility action: ${AdbConnectionManager.getLastAccessibilityAction(this)}"

        val wifiIp = AdbConnectionManager.getLocalWifiIpv4(this)

        tvStatus.text = buildString {
            if (!wifiIp.isNullOrBlank()) {
                appendLine("Endpoint: $wifiIp:${AdbConnectionManager.DEFAULT_TCPIP_PORT} ($tcp5555Label)")
            } else {
                appendLine("ADB TCP 5555: $tcp5555Label")
            }
            appendLine("Pairing: ${if (paired) "Paired" else "Not paired"}  •  Keys: ${if (hasKeys) "Saved" else "None"}")
            appendLine("Wireless ADB: ${if (wirelessAdbOn) "ON" else "OFF"}  •  USB Debug: ${if (adbEnabled) "ON" else "OFF"}")
            appendLine("WRITE_SECURE_SETTINGS: ${if (hasWriteSecure) "Granted" else "Not granted"}")
            if (Build.VERSION.SDK_INT >= AdbConnectionManager.API_ANDROID_17) {
                appendLine("ACCESS_LOCAL_NETWORK: ${if (hasLocalNet) "Granted" else "Not granted"}")
            }
            appendLine("ADB auth timeout: $timeoutLabel")
            appendLine("Installer: $installerLabel")
            appendLine("Battery: ${if (batteryUnrestricted) "Unrestricted" else "Optimized"}  •  Accessibility: $a11yLabel")
            append("libadb-android ${BuildConfig.LIBADB_VERSION} ($packageName)")
        }
    }

    private fun refreshStatus() {
        renderStatusText("Checking...", null)
        statusJob?.cancel()
        statusJob = uiScope.launch {
            val open = AdbConnectionManager.isTcpipPortOpen(
                context = this@MainActivity,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT
            )
            renderStatusText(if (open) "Open" else "Closed", open)
        }
    }

    private fun onNotificationPairClicked() {
        if (!ensureLocalNetworkPermission(PendingLocalNetworkAction.PAIR_NOTIFICATION)) {
            return
        }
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

    private fun triggerTcpipTest() {
        if (!ensureLocalNetworkPermission(PendingLocalNetworkAction.TEST_TCPIP)) {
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

    companion object {
        @Volatile
        var isUiOpen: Boolean = false
            private set
    }
}
