package anu.autotcpip

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PackageInstallerActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: FrameLayout
    private lateinit var tvPackageTitle: TextView
    private lateinit var tvFormatBadge: TextView
    private lateinit var tvInstallerSummary: TextView
    private lateinit var llProgressContainer: LinearLayout
    private lateinit var tvProgressStep: TextView
    private lateinit var pbInstallProgress: LinearProgressIndicator
    private lateinit var cbPkgUsePlayStore: MaterialSwitch
    private lateinit var cbPkgAllowDowngrade: MaterialSwitch
    private lateinit var cbPkgAllowTest: MaterialSwitch
    private lateinit var cbPkgGrantPerms: MaterialSwitch
    private lateinit var cbPkgBypassLowSdk: MaterialSwitch
    private lateinit var cbPkgInstallAllSplits: MaterialSwitch
    private lateinit var btnStartInstall: Button
    private lateinit var btnInstallNoAdb: Button
    private lateinit var btnOpenInstalledApp: Button
    private lateinit var btnCloseInstaller: Button
    private lateinit var btnCopyInstallLog: Button
    private lateinit var tvInstallLog: TextView

    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    private var uiInitialized: Boolean = false
    private var callingPkgName: String? = null
    private var callingAppLabel: String? = null
    private var preparedBundle: PreparedPackageBundle? = null
    private var preInstallSnapshot: InstalledPackageSnapshot? = null
    private var activeRunExistingSnapshot: InstalledPackageSnapshot? = null
    private var pendingSkipUiUris: List<Uri>? = null
    private var pendingSessionAfterPerm: Boolean = false
    private var installedPackageName: String? = null
    private var isInstalling: Boolean = false
    private var activeInstallJob: Job? = null

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pendingSkip = pendingSkipUiUris
        pendingSkipUiUris = null
        if (granted) {
            if (pendingSkip != null) {
                launchHeadlessInstallAndFinish(pendingSkip)
            } else {
                startAdbOrFallbackInstall()
            }
        } else if (uiInitialized) {
            if (pendingSkip != null && AdbConnectionManager.isInstallerSessionFallbackEnabled(this)) {
                appendLog("Local network permission denied; handing off to Android PackageInstaller fallback...")
                launchHeadlessInstallAndFinish(pendingSkip)
            } else if (AdbConnectionManager.isInstallerSessionFallbackEnabled(this) && preparedBundle != null) {
                appendLog("Local network permission denied; falling back to Android PackageInstaller (no ADB)...")
                startSessionInstall()
            } else {
                appendLog("Local network permission (ACCESS_LOCAL_NETWORK) denied; cannot connect to local ADB.")
            }
        }
    }

    private val requestUnknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val resumeSession = pendingSessionAfterPerm
        pendingSessionAfterPerm = false
        if (resumeSession) {
            if (packageManager.canRequestPackageInstalls()) {
                appendLog("'Install unknown apps' permission granted; continuing with Android PackageInstaller...")
                startSessionInstall()
            } else {
                appendLog("'Install unknown apps' permission is still disabled; cannot run Android PackageInstaller.")
                Toast.makeText(applicationContext, "Install unknown apps permission required", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        callingPkgName = resolveCallingPackageName()
        callingAppLabel = AdbPackageInstaller.resolveInstalledAppLabel(this, callingPkgName)

        val uris = extractUrisFromIntent(intent)
        val skipUiEnabled = AdbConnectionManager.isInstallerSkipUi(this)
        val skipAllPackages = AdbConnectionManager.isInstallerSkipUiAllPackages(this)

        // Fast path 1: Skip UI for ALL packages
        if (uris.isNotEmpty() && skipUiEnabled && skipAllPackages) {
            if (AdbConnectionManager.hasLocalNetworkPermission(this) ||
                AdbConnectionManager.isInstallerSessionFallbackEnabled(this)
            ) {
                launchHeadlessInstallAndFinish(uris)
                return
            }
            initInstallerUi()
            requestLocalNetworkForHeadless(uris)
            return
        }

        // Fast path 2: Skip UI for SELECTED packages (matches EITHER calling app OR target APK package)
        if (uris.isNotEmpty() &&
            skipUiEnabled &&
            !skipAllPackages &&
            AdbConnectionManager.getInstallerSkipUiPackages(this).isNotEmpty()
        ) {
            if (AdbConnectionManager.shouldSkipUiForPackage(this, callingPkgName)) {
                if (AdbConnectionManager.hasLocalNetworkPermission(this) ||
                    AdbConnectionManager.isInstallerSessionFallbackEnabled(this)
                ) {
                    launchHeadlessInstallAndFinish(uris)
                    return
                }
                initInstallerUi()
                requestLocalNetworkForHeadless(uris)
                return
            }

            uiScope.launch {
                val peekedPkg = runCatching {
                    AdbPackageInstaller.peekPackageName(applicationContext, uris)
                }.getOrNull()

                if (isFinishing || isDestroyed) return@launch

                if (AdbConnectionManager.shouldSkipUiForPackage(this@PackageInstallerActivity, peekedPkg)) {
                    if (AdbConnectionManager.hasLocalNetworkPermission(this@PackageInstallerActivity) ||
                        AdbConnectionManager.isInstallerSessionFallbackEnabled(this@PackageInstallerActivity)
                    ) {
                        launchHeadlessInstallAndFinish(uris)
                    } else {
                        initInstallerUi()
                        requestLocalNetworkForHeadless(uris)
                    }
                    return@launch
                }

                initInstallerUi()
                appendLog(
                    "Skip UI not matched (calling=${callingPkgName ?: "unknown"}, " +
                        "target=${peekedPkg ?: "unknown"})."
                )
                AdbPackageInstaller.cleanupStaleTempDirs(this@PackageInstallerActivity)
                inspectUris(uris)
            }
            return
        }

        initInstallerUi()
        AdbPackageInstaller.cleanupStaleTempDirs(this)

        if (uris.isEmpty()) {
            tvPackageTitle.text = "No package received"
            tvInstallerSummary.text = "Intent did not include a readable package URI."
            appendLog("Error: Intent did not include a readable package URI.")
            return
        }

        inspectUris(uris)
    }

    private fun resolveCallingPackageName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            launchedFromPackage?.takeIf { it.isNotBlank() }?.let { return it }
        }
        callingPackage?.takeIf { it.isNotBlank() }?.let { return it }
        val ref = referrer
        if (ref != null && ref.scheme.equals("android-app", ignoreCase = true)) {
            ref.host?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun formatCallingPackageDisplay(): String? {
        val pkg = callingPkgName ?: return null
        val label = callingAppLabel?.takeIf { it.isNotBlank() && !it.equals(pkg, ignoreCase = true) }
        return if (label != null) "$label ($pkg)" else pkg
    }

    private fun initInstallerUi() {
        if (uiInitialized) return
        setContentView(R.layout.activity_package_installer)

        rootContainer = findViewById(R.id.installerRootContainer)
        tvPackageTitle = findViewById(R.id.tvPackageTitle)
        tvFormatBadge = findViewById(R.id.tvFormatBadge)
        tvInstallerSummary = findViewById(R.id.tvInstallerSummary)
        llProgressContainer = findViewById(R.id.llProgressContainer)
        tvProgressStep = findViewById(R.id.tvProgressStep)
        pbInstallProgress = findViewById(R.id.pbInstallProgress)
        cbPkgUsePlayStore = findViewById(R.id.cbPkgUsePlayStore)
        cbPkgAllowDowngrade = findViewById(R.id.cbPkgAllowDowngrade)
        cbPkgAllowTest = findViewById(R.id.cbPkgAllowTest)
        cbPkgGrantPerms = findViewById(R.id.cbPkgGrantPerms)
        cbPkgBypassLowSdk = findViewById(R.id.cbPkgBypassLowSdk)
        cbPkgInstallAllSplits = findViewById(R.id.cbPkgInstallAllSplits)
        btnStartInstall = findViewById(R.id.btnStartInstall)
        btnInstallNoAdb = findViewById(R.id.btnInstallNoAdb)
        btnOpenInstalledApp = findViewById(R.id.btnOpenInstalledApp)
        btnCloseInstaller = findViewById(R.id.btnCloseInstaller)
        btnCopyInstallLog = findViewById(R.id.btnCopyInstallLog)
        tvInstallLog = findViewById(R.id.tvInstallLog)

        rootContainer.applyEdgeToEdgeInsets()
        loadInstallOptionDefaults()

        cbPkgBypassLowSdk.visibility =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) View.VISIBLE else View.GONE

        cbPkgInstallAllSplits.setOnCheckedChangeListener { _, _ ->
            preparedBundle?.let { renderBundleSummary(it) }
        }

        btnStartInstall.setOnClickListener { startAdbOrFallbackInstall() }
        btnInstallNoAdb.setOnClickListener { startSessionInstall() }
        btnOpenInstalledApp.setOnClickListener { openInstalledApp() }
        btnCloseInstaller.setOnClickListener { finish() }
        btnCopyInstallLog.setOnClickListener { copyLogsToClipboard() }

        uiInitialized = true

        formatCallingPackageDisplay()?.let {
            appendLog("Calling package: $it")
        }
    }

    private fun showIndeterminateProgress(stepText: String) {
        llProgressContainer.visibility = View.VISIBLE
        tvProgressStep.text = stepText
        if (!pbInstallProgress.isIndeterminate) {
            pbInstallProgress.visibility = View.GONE
            pbInstallProgress.isIndeterminate = true
        }
        pbInstallProgress.visibility = View.VISIBLE
    }

    private fun showDeterminateProgress(percent: Int, stepText: String) {
        llProgressContainer.visibility = View.VISIBLE
        tvProgressStep.text = stepText
        pbInstallProgress.visibility = View.VISIBLE
        pbInstallProgress.setProgressCompat(percent.coerceIn(0, 100), true)
    }

    private fun hideProgress() {
        llProgressContainer.visibility = View.GONE
    }

    private fun requestLocalNetworkForHeadless(uris: List<Uri>) {
        pendingSkipUiUris = uris
        tvPackageTitle.text = "Permission required"
        tvInstallerSummary.text = "Local Network permission is required on Android 17+ for background ADB install."
        requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
    }

    private fun launchHeadlessInstallAndFinish(uris: List<Uri>) {
        val showNotifications = AdbConnectionManager.isInstallerSkipUiShowNotifications(this)
        val serviceIntent = PackageInstallService.createInstallIntent(
            context = this,
            uris = ArrayList(uris),
            callingPackageName = callingPkgName,
            showNotifications = showNotifications
        )
        if (showNotifications) {
            startForegroundService(serviceIntent)
            if (!AdbConnectionManager.hasNotificationPermission(this)) {
                Toast.makeText(
                    applicationContext,
                    "Installing in background (enable notifications to see progress)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            val startedSilent = runCatching { startService(serviceIntent) != null }.getOrDefault(false)
            if (!startedSilent) {
                serviceIntent.putExtra(PackageInstallService.EXTRA_USE_FOREGROUND, true)
                startForegroundService(serviceIntent)
            }
        }
        finish()
    }

    private fun copyLogsToClipboard() {
        val summaryText = tvInstallerSummary.text?.toString()?.trim().orEmpty()
        val logsText = if (logLines.isNotEmpty()) {
            logLines.joinToString("\n")
        } else {
            tvInstallLog.text?.toString()?.trim().orEmpty()
        }

        val fullText = buildString {
            if (summaryText.isNotEmpty()) {
                appendLine("=== Package Summary ===")
                appendLine(summaryText)
                appendLine()
            }
            appendLine("=== Installation Logs ===")
            append(logsText)
        }.trim()

        if (fullText.isEmpty()) {
            Toast.makeText(applicationContext, "No logs to copy yet", Toast.LENGTH_SHORT).show()
            return
        }

        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Installation Logs", fullText))
            Toast.makeText(applicationContext, "Installation logs copied", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(applicationContext, "Clipboard service unavailable", Toast.LENGTH_SHORT).show()
        }
    }


    private fun loadInstallOptionDefaults() {
        cbPkgUsePlayStore.isChecked = AdbConnectionManager.isInstallerUsePlayStore(this)
        cbPkgAllowDowngrade.isChecked = AdbConnectionManager.isInstallerAllowDowngrade(this)
        cbPkgAllowTest.isChecked = AdbConnectionManager.isInstallerAllowTest(this)
        cbPkgGrantPerms.isChecked = AdbConnectionManager.isInstallerGrantPerms(this)
        cbPkgBypassLowSdk.isChecked = AdbConnectionManager.isInstallerBypassLowSdk(this)
    }

    private fun extractUrisFromIntent(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = ArrayList<Uri>()

        intent.data?.let { result.add(it) }

        if (intent.action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?.let { result.add(it) }
        } else if (intent.action == Intent.ACTION_SEND_MULTIPLE || intent.hasExtra(EXTRA_PACKAGE_URIS)) {
            val extraKey = if (intent.hasExtra(EXTRA_PACKAGE_URIS)) EXTRA_PACKAGE_URIS else Intent.EXTRA_STREAM
            IntentCompat.getParcelableArrayListExtra(intent, extraKey, Uri::class.java)
                ?.let { result.addAll(it) }
        }

        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { result.add(it) }
            }
        }

        return result.distinct()
    }

    private fun inspectUris(uris: List<Uri>) {
        btnStartInstall.isEnabled = false
        btnInstallNoAdb.isEnabled = false
        showIndeterminateProgress("Inspecting ${uris.size} file(s)...")
        appendLog("Inspecting ${uris.size} file(s)...")

        uiScope.launch {
            try {
                val bundle = AdbPackageInstaller.prepareFromUris(
                    context = this@PackageInstallerActivity,
                    uris = uris,
                    onLog = { line -> postUiIfAlive { appendLog(line) } }
                )
                if (isFinishing || isDestroyed) {
                    bundle.cleanup()
                    return@launch
                }
                preparedBundle?.cleanup()
                preparedBundle = bundle
                preInstallSnapshot = AdbPackageInstaller.getInstalledPackageSnapshot(
                    this@PackageInstallerActivity,
                    bundle.packageName
                )
                hideProgress()
                cbPkgInstallAllSplits.visibility =
                    if (bundle.skippedSplitsCount > 0) View.VISIBLE else View.GONE
                renderBundleSummary(bundle)
                val isUpdate = preInstallSnapshot != null
                btnStartInstall.text = if (isUpdate) "Update via Local ADB" else "Install via Local ADB"
                btnInstallNoAdb.text = if (isUpdate) {
                    "Update without ADB (Android PackageInstaller)"
                } else {
                    "Install without ADB (Android PackageInstaller)"
                }
                btnStartInstall.isEnabled = true
                btnInstallNoAdb.isEnabled = true
                appendLog(if (isUpdate) "Ready to update existing app." else "Ready to install.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                hideProgress()
                tvPackageTitle.text = "Unable to inspect package"
                tvInstallerSummary.text = e.message ?: "Unknown error"
                appendLog("Error: ${e.message ?: "Unknown error"}")
            }
        }
    }

    private fun renderBundleSummary(bundle: PreparedPackageBundle) {
        val useAll = cbPkgInstallAllSplits.isChecked
        val activeApks = if (useAll) bundle.allApks else bundle.filteredApks
        val totalSize = activeApks.sumOf { it.sizeBytes } + bundle.obbFiles.sumOf { it.sizeBytes }
        val existing = preInstallSnapshot

        tvPackageTitle.text = bundle.appLabel
            ?: bundle.packageName
            ?: bundle.displayTitle

        tvFormatBadge.text = bundle.formatLabel.uppercase()
        tvFormatBadge.visibility = View.VISIBLE

        tvInstallerSummary.text = buildString {
            appendLine("File: ${bundle.displayTitle}")
            formatCallingPackageDisplay()?.let { appendLine("Calling package: $it") }
            bundle.variantSummary?.let { appendLine("Variant: $it") }
            bundle.packageName?.let { appendLine("Package: $it") }
            if (existing != null) {
                val transition = AdbPackageInstaller.formatVersionTransition(
                    previous = existing,
                    newVersionName = bundle.versionName,
                    newVersionCode = bundle.versionCode
                )
                if (!transition.isNullOrBlank()) {
                    appendLine("Update: $transition")
                } else {
                    appendLine("Update: Existing app detected")
                }
            } else if (bundle.versionName != null || bundle.versionCode != null) {
                val verText = buildString {
                    bundle.versionName?.let { append(it) }
                    bundle.versionCode?.let {
                        if (isNotEmpty()) append(" ")
                        append("($it)")
                    }
                }
                appendLine("Version: $verText")
            }
            appendLine("APKs to install: ${activeApks.size} (${AdbPackageInstaller.formatBytes(totalSize)})")
            if (bundle.skippedSplitsCount > 0 && !useAll) {
                appendLine("Auto-filtered: skipped ${bundle.skippedSplitsCount} incompatible ABI/DPI/language split(s)")
            }
            if (bundle.obbFiles.isNotEmpty()) {
                append("OBB expansion files: ${bundle.obbFiles.size}")
            }
        }.trimEnd()
    }

    private fun currentInstallOptions(): InstallOptions {
        return InstallOptions(
            setPlayStoreInstaller = cbPkgUsePlayStore.isChecked,
            allowDowngrade = cbPkgAllowDowngrade.isChecked,
            allowTestOnly = cbPkgAllowTest.isChecked,
            grantRuntimePermissions = cbPkgGrantPerms.isChecked,
            bypassLowTargetSdk = cbPkgBypassLowSdk.isChecked,
            installAllSplits = cbPkgInstallAllSplits.isChecked
        )
    }

    private fun setButtonsBusy(busy: Boolean, activeLabel: String? = null) {
        isInstalling = busy
        btnStartInstall.isEnabled = !busy
        btnInstallNoAdb.isEnabled = !busy
        if (busy) {
            btnOpenInstalledApp.visibility = View.GONE
            showDeterminateProgress(2, activeLabel ?: "Installing...")
            if (activeLabel != null) btnStartInstall.text = activeLabel
        }
    }

    private fun startAdbOrFallbackInstall() {
        val bundle = preparedBundle ?: return
        if (isInstalling) return

        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
            return
        }

        val currentSnapshot = AdbPackageInstaller.getInstalledPackageSnapshot(this, bundle.packageName)
        activeRunExistingSnapshot = currentSnapshot
        preInstallSnapshot = currentSnapshot

        setButtonsBusy(true, "Connecting to local ADB...")
        val options = currentInstallOptions()

        activeInstallJob = uiScope.launch {
            val adbResult = AdbPackageInstaller.installBundle(
                context = this@PackageInstallerActivity,
                bundle = bundle,
                options = options,
                onProgress = { pct, step ->
                    postUiIfAlive {
                        showDeterminateProgress(pct, step)
                        val verb = if (currentSnapshot != null) "Updating" else "Installing"
                        btnStartInstall.text = "$verb ($pct%)..."
                    }
                },
                onLog = { line ->
                    postUiIfAlive { appendLog(line) }
                }
            )

            if (isFinishing || isDestroyed) return@launch

            if (!adbResult.success &&
                adbResult.adbUnavailable &&
                AdbConnectionManager.isInstallerSessionFallbackEnabled(this@PackageInstallerActivity)
            ) {
                appendLog("Local ADB unavailable; falling back to Android PackageInstaller (no root/Shizuku)...")
                setButtonsBusy(false)
                startSessionInstall(reuseSnapshot = currentSnapshot)
                return@launch
            }

            handleFinalInstallResult(adbResult)
        }
    }

    private fun startSessionInstall(reuseSnapshot: InstalledPackageSnapshot? = null) {
        val bundle = preparedBundle ?: return
        if (isInstalling) return

        if (!packageManager.canRequestPackageInstalls()) {
            pendingSessionAfterPerm = true
            appendLog("Opening 'Install unknown apps' settings so Android PackageInstaller can install without ADB...")
            Toast.makeText(
                applicationContext,
                "Allow 'Install unknown apps' for Auto TCP/IP 5555",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            runCatching { requestUnknownSourcesLauncher.launch(intent) }
                .onFailure {
                    pendingSessionAfterPerm = false
                    appendLog("Failed to open unknown-app-sources settings: ${it.message}")
                }
            return
        }

        val currentSnapshot = reuseSnapshot
            ?: AdbPackageInstaller.getInstalledPackageSnapshot(this, bundle.packageName)
        activeRunExistingSnapshot = currentSnapshot
        preInstallSnapshot = currentSnapshot

        setButtonsBusy(true, "Preparing Android PackageInstaller...")
        val options = currentInstallOptions()

        activeInstallJob = uiScope.launch {
            val sessionResult = SessionPackageInstaller.installBundle(
                context = this@PackageInstallerActivity,
                bundle = bundle,
                options = options,
                onProgress = { pct, step ->
                    postUiIfAlive {
                        showDeterminateProgress(pct, step)
                        val verb = if (currentSnapshot != null) "Updating" else "Installing"
                        btnStartInstall.text = "$verb ($pct%)..."
                    }
                },
                onLog = { line ->
                    postUiIfAlive { appendLog(line) }
                },
                onUserConfirmation = { confirmIntent ->
                    postUiIfAlive {
                        appendLog("Opening Android system install confirmation dialog...")
                        runCatching { startActivity(confirmIntent) }
                            .onFailure { err ->
                                appendLog("Could not launch confirmation dialog: ${err.message}")
                            }
                    }
                },
                existingSnapshot = currentSnapshot
            )
            if (isFinishing || isDestroyed) return@launch
            handleFinalInstallResult(sessionResult)
        }
    }

    private fun handleFinalInstallResult(result: InstallResult) {
        isInstalling = false
        val wasUpdate = activeRunExistingSnapshot != null

        if (result.success && result.selfUpdateDetached) {
            showIndeterminateProgress("Finalizing self-update...")
            btnStartInstall.text = "Updating app..."
            btnStartInstall.isEnabled = false
            btnInstallNoAdb.isEnabled = false
            btnOpenInstalledApp.visibility = View.GONE
            appendLog(result.message)
            Toast.makeText(
                applicationContext,
                "Updating app... Notification will appear when done.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (result.success) {
            val pkg = result.packageName ?: preparedBundle?.packageName
            val installedAfter = AdbPackageInstaller.getInstalledPackageSnapshot(this, pkg)
            val transition = AdbPackageInstaller.formatVersionTransition(
                previous = activeRunExistingSnapshot,
                newVersionName = installedAfter?.versionName ?: preparedBundle?.versionName,
                newVersionCode = installedAfter?.versionCode ?: preparedBundle?.versionCode
            )
            val stepMsg = if (wasUpdate) {
                if (!transition.isNullOrBlank()) "Updated ($transition)" else "Updated successfully"
            } else {
                if (!transition.isNullOrBlank()) "Installed ($transition)" else "Installed successfully"
            }
            showDeterminateProgress(100, stepMsg)
            preInstallSnapshot = installedAfter
        } else {
            hideProgress()
        }

        btnStartInstall.text = if (result.success) "Reinstall via Local ADB" else "Retry via Local ADB"
        btnInstallNoAdb.text = if (result.success || preInstallSnapshot != null) {
            "Update without ADB (Android PackageInstaller)"
        } else {
            "Install without ADB (Android PackageInstaller)"
        }
        btnStartInstall.isEnabled = true
        btnInstallNoAdb.isEnabled = true

        if (result.success) {
            installedPackageName = result.packageName
            AdbPackageInstaller.resolveInstalledAppLabel(this, installedPackageName)?.let {
                tvPackageTitle.text = it
            }
            Toast.makeText(
                applicationContext,
                if (wasUpdate) "Package updated successfully" else "Package installed successfully",
                Toast.LENGTH_SHORT
            ).show()
            val canLaunch = installedPackageName?.let {
                packageManager.getLaunchIntentForPackage(it) != null
            } ?: false
            btnOpenInstalledApp.visibility = if (canLaunch) View.VISIBLE else View.GONE
        } else {
            appendLog("FAILED: ${result.message}")
            Toast.makeText(
                applicationContext,
                if (wasUpdate) "Update failed" else "Install failed",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openInstalledApp() {
        val pkg = installedPackageName ?: return
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            startActivity(launchIntent)
        } else {
            Toast.makeText(applicationContext, "No launchable activity for $pkg", Toast.LENGTH_SHORT).show()
        }
    }

    private fun postUiIfAlive(block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && uiInitialized) {
                block()
            }
        }
    }

    private fun appendLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > MAX_LOG_LINES) {
            logLines.removeFirst()
        }
        if (uiInitialized) {
            tvInstallLog.text = logLines.joinToString("\n")
        }
    }

    override fun onStart() {
        super.onStart()
        MainActivity.onUiActivityStarted()
    }

    override fun onStop() {
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        val bundleToClean = preparedBundle
        preparedBundle = null
        val job = activeInstallJob
        activeInstallJob = null
        uiScope.cancel()
        if (bundleToClean != null) {
            if (job != null && job.isActive) {
                job.invokeOnCompletion { bundleToClean.cleanup() }
            } else {
                bundleToClean.cleanup()
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val MAX_LOG_LINES = 500
        const val EXTRA_PACKAGE_URIS = "extra_package_uris"

        fun createIntent(context: Context, uris: ArrayList<Uri>): Intent {
            return Intent(context, PackageInstallerActivity::class.java).apply {
                putParcelableArrayListExtra(EXTRA_PACKAGE_URIS, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (uris.isNotEmpty()) {
                    val clip = ClipData.newRawUri("packages", uris.first())
                    for (i in 1 until uris.size) {
                        clip.addItem(ClipData.Item(uris[i]))
                    }
                    clipData = clip
                }
            }
        }
    }
}
