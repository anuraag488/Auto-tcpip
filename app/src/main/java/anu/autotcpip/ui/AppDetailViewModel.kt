package anu.autotcpip.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import anu.autotcpip.LocalAdbCommandRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AppDetailUiState(
    val targetPackageName: String = "",
    val appLabel: String = "",
    val isSystemApp: Boolean = false,
    val isAppEnabled: Boolean = true,
    val stateLabel: String = "Enabled",
    val metaSummary: String = "",
    val packageLoaded: Boolean = false,
    val showingAppOps: Boolean = false,
    val appOpsLoadedOnce: Boolean = false,
    val searchQuery: String = "",
    val isLoading: Boolean = false,
    val actionButtonsEnabled: Boolean = true,
    val statusText: String = "Status: Ready",
    val allPerms: List<PermItem> = emptyList(),
    val filteredPerms: List<PermItem> = emptyList(),
    val allAppOps: List<AppOpItem> = emptyList(),
    val filteredAppOps: List<AppOpItem> = emptyList(),
    val busyKeys: Set<String> = emptySet()
)

sealed class AppDetailEvent {
    data class ShowToast(val message: String, val longDuration: Boolean = false) : AppDetailEvent()
    data object FinishScreen : AppDetailEvent()
}

class AppDetailViewModel(application: Application) : AndroidViewModel(application) {

    private val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(AppDetailUiState())
    val uiState: StateFlow<AppDetailUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<AppDetailEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<AppDetailEvent> = _events.asSharedFlow()

    private var initialized = false
    private var loadingPkg = false
    private var loadingAppOps = false
    private var loadPkgJob: Job? = null
    private var loadAppOpsJob: Job? = null

    fun initialize(packageName: String) {
        if (initialized && _uiState.value.targetPackageName == packageName) return
        initialized = true
        _uiState.update { it.copy(targetPackageName = packageName) }
        loadPackageAndPermissions()
    }

    fun setStatus(text: String) {
        _uiState.update { it.copy(statusText = text) }
    }

    fun setShowingAppOps(showing: Boolean) {
        _uiState.update { state ->
            state.copy(
                showingAppOps = showing,
                filteredPerms = if (!showing) AppDetailRepository.filterPermissions(state.allPerms, state.searchQuery) else state.filteredPerms,
                filteredAppOps = if (showing) AppDetailRepository.filterAppOps(state.allAppOps, state.searchQuery) else state.filteredAppOps
            )
        }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { state ->
            state.copy(
                searchQuery = query,
                filteredPerms = AppDetailRepository.filterPermissions(state.allPerms, query),
                filteredAppOps = AppDetailRepository.filterAppOps(state.allAppOps, query)
            )
        }
    }

    fun loadPackageAndPermissions() {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        loadPkgJob?.cancel()
        loadingPkg = true
        syncLoadingFlag()
        loadPkgJob = vmScope.launch {
            val result = withContext(Dispatchers.IO) {
                AppDetailRepository.readPackageDetails(getApplication(), pkg)
            }
            loadingPkg = false
            if (result == null) {
                _uiState.update {
                    it.copy(
                        isLoading = loadingPkg || loadingAppOps,
                        statusText = "Error: Package $pkg not found."
                    )
                }
                return@launch
            }

            _uiState.update { state ->
                state.copy(
                    appLabel = result.label,
                    isSystemApp = result.isSystem,
                    isAppEnabled = result.isEnabled,
                    stateLabel = result.stateLabel,
                    metaSummary = result.metaSummary,
                    packageLoaded = true,
                    isLoading = loadingPkg || loadingAppOps,
                    allPerms = result.permissions,
                    filteredPerms = AppDetailRepository.filterPermissions(result.permissions, state.searchQuery)
                )
            }
        }
    }

    fun loadAppOpsFromAdb() {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        loadAppOpsJob?.cancel()
        loadingAppOps = true
        _uiState.update {
            it.copy(
                isLoading = true,
                statusText = "Loading AppOps via local ADB..."
            )
        }
        loadAppOpsJob = vmScope.launch {
            val (res, sortedOps) = AppDetailRepository.loadAppOps(getApplication(), pkg)
            loadingAppOps = false

            val activeCount = sortedOps.count { it.isExplicitlySet }
            val nextStatus = if (!res.success) {
                "AppOps load failed: ${res.output}"
            } else {
                "Loaded $activeCount active AppOp(s) (${res.endpointLabel ?: "ADB"}). Tap any op to change mode."
            }

            _uiState.update { state ->
                state.copy(
                    isLoading = loadingPkg || loadingAppOps,
                    appOpsLoadedOnce = state.appOpsLoadedOnce || res.success,
                    statusText = nextStatus,
                    allAppOps = sortedOps,
                    filteredAppOps = AppDetailRepository.filterAppOps(sortedOps, state.searchQuery)
                )
            }
        }
    }

    fun runToggleEnable(enable: Boolean) {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                actionButtonsEnabled = false,
                statusText = "${if (enable) "Enabling" else "Disabling"} $pkg..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.setPackageEnabled(
                context = getApplication(),
                packageName = pkg,
                enable = enable
            )
            _uiState.update {
                it.copy(
                    actionButtonsEnabled = true,
                    statusText = if (res.success) {
                        res.output.ifBlank { "${if (enable) "Enabled" else "Disabled"} $pkg" }
                    } else {
                        "Failed: ${res.output}"
                    }
                )
            }
            if (res.success) {
                loadPackageAndPermissions()
            }
        }
    }

    fun runForceStop() {
        val state = _uiState.value
        val pkg = state.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                actionButtonsEnabled = false,
                statusText = "Force stopping $pkg..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.forceStopPackage(
                context = getApplication(),
                packageName = pkg
            )
            _uiState.update {
                it.copy(
                    actionButtonsEnabled = true,
                    statusText = if (res.success) {
                        res.output.ifBlank { "Force stopped $pkg." }
                    } else {
                        "Force stop failed: ${res.output}"
                    }
                )
            }
            if (res.success) {
                _events.tryEmit(AppDetailEvent.ShowToast("Force stopped ${_uiState.value.appLabel}"))
            }
        }
    }

    fun runClearCache() {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                actionButtonsEnabled = false,
                statusText = "Clearing cache for $pkg..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.clearPackageCache(
                context = getApplication(),
                packageName = pkg
            )
            _uiState.update {
                it.copy(
                    actionButtonsEnabled = true,
                    statusText = if (res.success) {
                        res.output.ifBlank { "Cleared cache for $pkg." }
                    } else {
                        "Clear cache failed: ${res.output}"
                    }
                )
            }
            if (res.success) {
                _events.tryEmit(AppDetailEvent.ShowToast("Cleared cache for ${_uiState.value.appLabel}"))
            }
        }
    }

    fun runClearData() {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                actionButtonsEnabled = false,
                statusText = "Clearing all data for $pkg..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.clearPackageData(
                context = getApplication(),
                packageName = pkg
            )
            _uiState.update {
                it.copy(
                    actionButtonsEnabled = true,
                    statusText = if (res.success) {
                        res.output.ifBlank { "Cleared all data for $pkg." }
                    } else {
                        "Clear data failed: ${res.output}"
                    }
                )
            }
            if (res.success) {
                _events.tryEmit(AppDetailEvent.ShowToast("Cleared data for ${_uiState.value.appLabel}"))
                loadPackageAndPermissions()
            }
        }
    }

    fun runUninstall(keepData: Boolean) {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                actionButtonsEnabled = false,
                statusText = "Uninstalling $pkg for user 0..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.uninstallPackageForUser0(
                context = getApplication(),
                packageName = pkg,
                keepData = keepData
            )
            _uiState.update {
                it.copy(
                    actionButtonsEnabled = true,
                    statusText = if (res.success) it.statusText else "Uninstall failed: ${res.output}"
                )
            }
            if (res.success) {
                _events.tryEmit(AppDetailEvent.ShowToast("Uninstalled ${_uiState.value.appLabel}"))
                _events.tryEmit(AppDetailEvent.FinishScreen)
            }
        }
    }

    fun runTogglePermission(permName: String, grant: Boolean) {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                busyKeys = it.busyKeys + permName,
                statusText = "${if (grant) "Granting" else "Revoking"} $permName..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.setRuntimePermission(
                context = getApplication(),
                packageName = pkg,
                permission = permName,
                grant = grant
            )
            _uiState.update {
                it.copy(
                    busyKeys = it.busyKeys - permName,
                    statusText = if (res.success) {
                        "${if (grant) "Granted" else "Revoked"} $permName."
                    } else {
                        "Failed ($permName): ${res.output}"
                    }
                )
            }
            if (res.success) {
                loadPackageAndPermissions()
            }
        }
    }

    fun runSetAppOp(opName: String, mode: String) {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update {
            it.copy(
                busyKeys = it.busyKeys + opName,
                statusText = "Setting $opName -> $mode..."
            )
        }
        vmScope.launch {
            val res = LocalAdbCommandRunner.setAppOpMode(
                context = getApplication(),
                packageName = pkg,
                opName = opName,
                mode = mode
            )
            _uiState.update {
                it.copy(
                    busyKeys = it.busyKeys - opName,
                    statusText = if (res.success) {
                        "Set $opName = $mode."
                    } else {
                        "Failed ($opName -> $mode): ${res.output}"
                    }
                )
            }
            if (res.success) {
                loadAppOpsFromAdb()
            }
        }
    }

    fun runResetAllAppOps() {
        val pkg = _uiState.value.targetPackageName
        if (pkg.isEmpty()) return
        _uiState.update { it.copy(statusText = "Resetting AppOps for $pkg...") }
        vmScope.launch {
            val res = LocalAdbCommandRunner.resetAppOps(getApplication(), pkg)
            _uiState.update {
                it.copy(
                    statusText = if (res.success) {
                        "Reset all AppOps for $pkg."
                    } else {
                        "Reset failed: ${res.output}"
                    }
                )
            }
            if (res.success) {
                loadAppOpsFromAdb()
            }
        }
    }

    private fun syncLoadingFlag() {
        _uiState.update { it.copy(isLoading = loadingPkg || loadingAppOps) }
    }

    override fun onCleared() {
        loadPkgJob?.cancel()
        loadAppOpsJob?.cancel()
        vmScope.cancel()
        super.onCleared()
    }
}
