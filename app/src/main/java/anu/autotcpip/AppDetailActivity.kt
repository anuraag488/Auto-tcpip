package anu.autotcpip

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import anu.autotcpip.ui.AppDetailDialogs
import anu.autotcpip.ui.AppDetailEvent
import anu.autotcpip.ui.AppDetailListAdapter
import anu.autotcpip.ui.AppDetailUiState
import anu.autotcpip.ui.AppDetailViewModel
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch
import java.util.Locale

class AppDetailActivity : AppCompatActivity() {

    private lateinit var viewModel: AppDetailViewModel

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAppDetail: MaterialToolbar
    private lateinit var tvDetailAppName: TextView
    private lateinit var tvDetailEnabledBadge: TextView
    private lateinit var tvDetailAppMeta: TextView
    private lateinit var btnDetailToggleEnable: Button
    private lateinit var btnDetailSystemInfo: Button
    private lateinit var btnDetailForceStop: Button
    private lateinit var btnDetailClear: Button
    private lateinit var btnDetailUninstall: Button
    private lateinit var tabDetailMode: TabLayout
    private lateinit var etDetailSearch: EditText
    private lateinit var btnDetailCustomAction: Button
    private lateinit var btnDetailResetAppOps: Button
    private lateinit var btnDetailRefresh: Button
    private lateinit var pbDetailLoading: LinearProgressIndicator
    private lateinit var tvDetailEmpty: TextView
    private lateinit var lvDetailItems: ListView
    private lateinit var tvDetailStatus: TextView

    private lateinit var listAdapter: AppDetailListAdapter
    private var pendingActionAfterPerm: (() -> Unit)? = null
    private var syncingTabSelection: Boolean = false

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingActionAfterPerm
        pendingActionAfterPerm = null
        if (granted && action != null) {
            action()
        } else if (!granted) {
            viewModel.setStatus("Error: ACCESS_LOCAL_NETWORK permission denied.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_detail)

        val targetPkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty().trim()
        if (targetPkg.isEmpty()) {
            showAppToast("Missing package name", longDuration = false)
            finish()
            return
        }

        viewModel = ViewModelProvider(
            this,
            ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        )[AppDetailViewModel::class.java]

        bindViews()
        setupListeners(targetPkg)
        observeViewModel()
        viewModel.initialize(targetPkg)
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.appDetailRootContainer)
        toolbarAppDetail = findViewById(R.id.toolbarAppDetail)
        tvDetailAppName = findViewById(R.id.tvDetailAppName)
        tvDetailEnabledBadge = findViewById(R.id.tvDetailEnabledBadge)
        tvDetailAppMeta = findViewById(R.id.tvDetailAppMeta)
        btnDetailToggleEnable = findViewById(R.id.btnDetailToggleEnable)
        btnDetailSystemInfo = findViewById(R.id.btnDetailSystemInfo)
        btnDetailForceStop = findViewById(R.id.btnDetailForceStop)
        btnDetailClear = findViewById(R.id.btnDetailClear)
        btnDetailUninstall = findViewById(R.id.btnDetailUninstall)
        tabDetailMode = findViewById(R.id.tabDetailMode)
        etDetailSearch = findViewById(R.id.etDetailSearch)
        btnDetailCustomAction = findViewById(R.id.btnDetailCustomAction)
        btnDetailResetAppOps = findViewById(R.id.btnDetailResetAppOps)
        btnDetailRefresh = findViewById(R.id.btnDetailRefresh)
        pbDetailLoading = findViewById(R.id.pbDetailLoading)
        tvDetailEmpty = findViewById(R.id.tvDetailEmpty)
        lvDetailItems = findViewById(R.id.lvDetailItems)
        tvDetailStatus = findViewById(R.id.tvDetailStatus)

        toolbarAppDetail.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        listAdapter = AppDetailListAdapter(
            context = this,
            onAppOpClicked = { opItem ->
                AppDetailDialogs.showAppOpModeDialog(this, opItem) { op, mode ->
                    ensureLocalNetAndRun { viewModel.runSetAppOp(op, mode) }
                }
            },
            onPermissionClicked = { permItem ->
                ensureLocalNetAndRun { viewModel.runTogglePermission(permItem.name, !permItem.isGranted) }
            }
        )
        lvDetailItems.adapter = listAdapter
    }

    private fun setupListeners(targetPkg: String) {
        btnDetailToggleEnable.setOnClickListener { onToggleEnableClicked() }
        btnDetailSystemInfo.setOnClickListener {
            val sysIntent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$targetPkg")
            )
            runCatching { startActivity(sysIntent) }
        }
        btnDetailForceStop.setOnClickListener { onForceStopClicked() }
        btnDetailClear.setOnClickListener {
            val state = viewModel.uiState.value
            AppDetailDialogs.showClearDialog(
                activity = this,
                appLabel = state.appLabel,
                targetPackageName = state.targetPackageName,
                onClearCache = { ensureLocalNetAndRun { viewModel.runClearCache() } },
                onClearData = { ensureLocalNetAndRun { viewModel.runClearData() } }
            )
        }
        btnDetailUninstall.setOnClickListener {
            val state = viewModel.uiState.value
            AppDetailDialogs.showUninstallDialog(
                activity = this,
                appLabel = state.appLabel,
                targetPackageName = state.targetPackageName,
                isSystemApp = state.isSystemApp,
                onConfirmUninstall = { keepData ->
                    ensureLocalNetAndRun { viewModel.runUninstall(keepData = keepData) }
                }
            )
        }

        tabDetailMode.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (syncingTabSelection) return
                val showOps = tab.position == 1
                viewModel.setShowingAppOps(showOps)
                if (showOps && !viewModel.uiState.value.appOpsLoadedOnce) {
                    ensureLocalNetAndRun { viewModel.loadAppOpsFromAdb() }
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        etDetailSearch.dismissKeyboardOnSearchAction()
        etDetailSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                viewModel.setSearchQuery(s?.toString().orEmpty())
            }
        })

        btnDetailCustomAction.setOnClickListener {
            if (viewModel.uiState.value.showingAppOps) {
                AppDetailDialogs.showCustomAppOpDialog(this) { op, mode ->
                    ensureLocalNetAndRun { viewModel.runSetAppOp(op, mode) }
                }
            } else {
                AppDetailDialogs.showCustomPermissionDialog(this) { perm, grant ->
                    ensureLocalNetAndRun { viewModel.runTogglePermission(perm, grant) }
                }
            }
        }
        btnDetailResetAppOps.setOnClickListener {
            AppDetailDialogs.confirmResetAllAppOps(this, viewModel.uiState.value.targetPackageName) {
                ensureLocalNetAndRun { viewModel.runResetAllAppOps() }
            }
        }
        btnDetailRefresh.setOnClickListener {
            viewModel.loadPackageAndPermissions()
            if (viewModel.uiState.value.showingAppOps) {
                ensureLocalNetAndRun { viewModel.loadAppOpsFromAdb() }
            }
        }
        tvDetailStatus.setOnClickListener {
            AppDetailDialogs.showLastOutput(this, viewModel.uiState.value.statusText)
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            viewModel.uiState.collect { state -> renderState(state) }
        }
        lifecycleScope.launch {
            viewModel.events.collect { event ->
                when (event) {
                    is AppDetailEvent.ShowToast -> showAppToast(event.message, longDuration = event.longDuration)
                    AppDetailEvent.FinishScreen -> finish()
                }
            }
        }
    }

    private fun renderState(state: AppDetailUiState) {
        pbDetailLoading.visibility = if (state.isLoading) View.VISIBLE else View.GONE
        tvDetailStatus.text = state.statusText

        btnDetailToggleEnable.isEnabled = state.actionButtonsEnabled
        btnDetailForceStop.isEnabled = state.actionButtonsEnabled
        btnDetailClear.isEnabled = state.actionButtonsEnabled
        btnDetailUninstall.isEnabled = state.actionButtonsEnabled

        if (state.packageLoaded) {
            toolbarAppDetail.title = state.appLabel
            toolbarAppDetail.subtitle = state.targetPackageName
            tvDetailAppName.text = state.appLabel
            tvDetailAppMeta.text = state.metaSummary

            if (state.isAppEnabled) {
                tvDetailEnabledBadge.applyStatusPill("ENABLED", StatusPillState.OK)
                btnDetailToggleEnable.text = "Disable App"
            } else {
                tvDetailEnabledBadge.applyStatusPill(state.stateLabel.uppercase(Locale.ROOT), StatusPillState.OFF)
                btnDetailToggleEnable.text = "Enable App"
            }
        }

        val desiredTabIndex = if (state.showingAppOps) 1 else 0
        if (tabDetailMode.selectedTabPosition != desiredTabIndex) {
            syncingTabSelection = true
            tabDetailMode.getTabAt(desiredTabIndex)?.select()
            syncingTabSelection = false
        }

        if (state.showingAppOps) {
            btnDetailCustomAction.text = "Custom AppOp"
            btnDetailResetAppOps.visibility = View.VISIBLE
        } else {
            btnDetailCustomAction.text = "Custom Permission"
            btnDetailResetAppOps.visibility = View.GONE
        }

        val isEmpty = if (state.showingAppOps) state.filteredAppOps.isEmpty() else state.filteredPerms.isEmpty()
        tvDetailEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        lvDetailItems.visibility = if (isEmpty) View.GONE else View.VISIBLE
        if (isEmpty) {
            val q = state.searchQuery.trim()
            tvDetailEmpty.text = when {
                q.isNotEmpty() -> "No matches for \"$q\"."
                state.showingAppOps -> "No AppOps available."
                else -> "This app requests no permissions."
            }
        }

        listAdapter.submitState(
            showingAppOps = state.showingAppOps,
            perms = state.filteredPerms,
            appOps = state.filteredAppOps,
            busyKeys = state.busyKeys
        )
    }

    private fun ensureLocalNetAndRun(action: () -> Unit) {
        if (AdbConnectionManager.hasLocalNetworkPermission(this)) {
            action()
        } else {
            pendingActionAfterPerm = action
            requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    private fun onToggleEnableClicked() {
        val state = viewModel.uiState.value
        val targetEnable = !state.isAppEnabled
        if (!targetEnable && state.targetPackageName == packageName) {
            AppDetailDialogs.confirmDisableSelf(this) {
                ensureLocalNetAndRun { viewModel.runToggleEnable(false) }
            }
            return
        }
        if (!targetEnable && state.isSystemApp) {
            AppDetailDialogs.confirmDisableSystemApp(this, state.appLabel, state.targetPackageName) {
                ensureLocalNetAndRun { viewModel.runToggleEnable(false) }
            }
            return
        }
        ensureLocalNetAndRun { viewModel.runToggleEnable(targetEnable) }
    }

    private fun onForceStopClicked() {
        val state = viewModel.uiState.value
        if (state.targetPackageName == packageName) {
            AppDetailDialogs.confirmForceStopSelf(this) {
                ensureLocalNetAndRun { viewModel.runForceStop() }
            }
            return
        }
        ensureLocalNetAndRun { viewModel.runForceStop() }
    }

    companion object {
        const val EXTRA_PACKAGE_NAME = "extra_package_name"

        fun createIntent(context: Context, packageName: String): Intent {
            return Intent(context, AppDetailActivity::class.java).apply {
                putExtra(EXTRA_PACKAGE_NAME, packageName)
            }
        }
    }
}
