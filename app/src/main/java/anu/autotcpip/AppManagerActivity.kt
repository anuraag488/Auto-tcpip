package anu.autotcpip

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class AppManagerActivity : AppCompatActivity() {

    private data class ManagedAppItem(
        val packageName: String,
        val label: String,
        val isSystemApp: Boolean,
        val isUpdatedSystemApp: Boolean,
        val isLaunchable: Boolean,
        val isEnabled: Boolean,
        val enabledStateLabel: String,
        val labelLower: String = label.lowercase(Locale.getDefault()),
        val packageLower: String = packageName.lowercase(Locale.ROOT)
    )

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAppManager: MaterialToolbar
    private lateinit var etAppSearch: EditText
    private lateinit var cgAppFilter: ChipGroup
    private lateinit var tvAppManagerCount: TextView
    private lateinit var btnRefreshApps: Button
    private lateinit var pbAppManagerLoading: LinearProgressIndicator
    private lateinit var tvAppsEmpty: TextView
    private lateinit var lvApps: ListView
    private lateinit var tvAppManagerStatus: TextView

    private val allApps = ArrayList<ManagedAppItem>()
    private val filteredApps = ArrayList<ManagedAppItem>()
    private lateinit var adapter: AppListAdapter
    private val busyPackages = HashSet<String>()
    private var loadAppsJob: Job? = null
    private val pendingFilterRunnable = Runnable {
        if (!isFinishing && !isDestroyed) applyFilters()
    }
    private var lastOpenedPackage: String? = null
    private var pendingToggleAfterPerm: Pair<ManagedAppItem, Boolean>? = null

    private val requestLocalNetworkPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingToggleAfterPerm
        pendingToggleAfterPerm = null
        if (granted && pending != null) {
            performToggleAppEnabled(pending.first, pending.second)
        } else if (!granted) {
            tvAppManagerStatus.text = "Status: ACCESS_LOCAL_NETWORK permission denied."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_manager)

        rootContainer = findViewById(R.id.appManagerRootContainer)
        toolbarAppManager = findViewById(R.id.toolbarAppManager)
        etAppSearch = findViewById(R.id.etAppSearch)
        cgAppFilter = findViewById(R.id.cgAppFilter)
        tvAppManagerCount = findViewById(R.id.tvAppManagerCount)
        btnRefreshApps = findViewById(R.id.btnRefreshApps)
        pbAppManagerLoading = findViewById(R.id.pbAppManagerLoading)
        tvAppsEmpty = findViewById(R.id.tvAppsEmpty)
        lvApps = findViewById(R.id.lvApps)
        tvAppManagerStatus = findViewById(R.id.tvAppManagerStatus)

        toolbarAppManager.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        adapter = AppListAdapter()
        lvApps.adapter = adapter

        etAppSearch.dismissKeyboardOnSearchAction()
        etAppSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                etAppSearch.removeCallbacks(pendingFilterRunnable)
                etAppSearch.postDelayed(pendingFilterRunnable, 90L)
            }
        })

        cgAppFilter.setOnCheckedStateChangeListener { _, _ ->
            applyFilters()
        }

        btnRefreshApps.setOnClickListener { loadAllPackages() }
    }

    private fun loadAllPackages() {
        loadAppsJob?.cancel()
        pbAppManagerLoading.visibility = View.VISIBLE
        btnRefreshApps.isEnabled = false
        tvAppManagerCount.text = "Loading all installed & disabled packages..."

        loadAppsJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                queryAllInstalledApps()
            }
            if (isFinishing || isDestroyed) return@launch

            allApps.clear()
            allApps.addAll(loaded)
            pbAppManagerLoading.visibility = View.GONE
            btnRefreshApps.isEnabled = true
            applyFilters()
        }
    }

    private fun buildManagedAppItem(
        app: ApplicationInfo,
        isLaunchable: Boolean
    ): ManagedAppItem {
        val pm = applicationContext.packageManager
        val isSys = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val isUpdatedSys = (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        val label = runCatching { pm.getApplicationLabel(app).toString().trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: app.packageName

        val enabledSetting = runCatching { pm.getApplicationEnabledSetting(app.packageName) }
            .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        val isEnabled = app.enabled &&
            enabledSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            enabledSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER &&
            enabledSetting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED

        val stateLabel = when {
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> "Disabled (User)"
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> "Disabled (Until used)"
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED || !app.enabled -> "Disabled"
            else -> "Enabled"
        }

        return ManagedAppItem(
            packageName = app.packageName,
            label = label,
            isSystemApp = isSys,
            isUpdatedSystemApp = isUpdatedSys,
            isLaunchable = isLaunchable,
            isEnabled = isEnabled,
            enabledStateLabel = stateLabel
        )
    }

    private fun queryAllInstalledApps(): List<ManagedAppItem> {
        val pm = applicationContext.packageManager
        val flags = (PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong()

        val apps = runCatching { pm.getInstalledApplicationsCompat(flags) }.getOrDefault(emptyList())
        val launchablePkgs = runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivitiesCompat(mainIntent, flags)
                .mapNotNull { it.activityInfo?.packageName }
                .toHashSet()
        }.getOrDefault(HashSet())

        val list = ArrayList<ManagedAppItem>(apps.size)
        for (app in apps) {
            list.add(buildManagedAppItem(app, app.packageName in launchablePkgs))
        }
        list.sortWith(
            compareBy<ManagedAppItem> { it.labelLower }
                .thenBy { it.packageName }
        )
        return list
    }

    private fun querySingleInstalledApp(pkgName: String): ManagedAppItem? {
        val pm = applicationContext.packageManager
        val flags = (PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong()
        val app = runCatching { pm.getApplicationInfoCompat(pkgName, flags) }.getOrNull() ?: return null
        val launchIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(pkgName)
        val isLaunchable = runCatching {
            pm.queryIntentActivitiesCompat(launchIntent, flags).isNotEmpty()
        }.getOrDefault(false)
        return buildManagedAppItem(app, isLaunchable)
    }

    private fun applyFilters() {
        val query = etAppSearch.text.toString().trim().lowercase(Locale.getDefault())
        val checkedChipId = cgAppFilter.checkedChipId

        filteredApps.clear()
        var disabledTotal = 0
        var systemTotal = 0
        for (app in allApps) {
            if (!app.isEnabled) disabledTotal++
            if (app.isSystemApp) systemTotal++

            val matchesFilter = when (checkedChipId) {
                R.id.chipFilterUser -> !app.isSystemApp
                R.id.chipFilterSystem -> app.isSystemApp
                R.id.chipFilterDisabled -> !app.isEnabled
                R.id.chipFilterNonLaunchable -> !app.isLaunchable
                else -> true
            }
            val matchesQuery = query.isEmpty() ||
                app.labelLower.contains(query) ||
                app.packageLower.contains(query)

            if (matchesFilter && matchesQuery) {
                filteredApps.add(app)
            }
        }
        tvAppManagerCount.text =
            "Showing ${filteredApps.size} of ${allApps.size} apps ($systemTotal system • $disabledTotal disabled)"
        val isEmpty = filteredApps.isEmpty() && allApps.isNotEmpty()
        tvAppsEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        lvApps.visibility = if (isEmpty) View.GONE else View.VISIBLE
        if (isEmpty) {
            tvAppsEmpty.text = if (query.isNotEmpty()) {
                "No apps matching \"$query\"."
            } else {
                "No apps match the selected filter."
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun requestToggleAppEnabled(item: ManagedAppItem) {
        val targetEnable = !item.isEnabled
        if (!targetEnable && item.packageName == packageName) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Disable Auto TCP/IP 5555?")
                .setMessage("Disabling this app will stop it immediately and you will need ADB from a PC to re-enable it.")
                .setPositiveButton("Disable Anyway") { _, _ -> performToggleAppEnabled(item, false) }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
            return
        }
        if (!targetEnable && item.isSystemApp) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Disable system app?")
                .setMessage("Disable \"${item.label}\" (${item.packageName}) for user 0?\n\nDisabling core Android system packages can cause crashes or boot issues.")
                .setPositiveButton("Disable") { _, _ -> performToggleAppEnabled(item, false) }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(this)
            return
        }
        performToggleAppEnabled(item, targetEnable)
    }

    private fun performToggleAppEnabled(item: ManagedAppItem, enable: Boolean) {
        if (!AdbConnectionManager.hasLocalNetworkPermission(this)) {
            pendingToggleAfterPerm = item to enable
            requestLocalNetworkPerm.launch(AdbConnectionManager.PERMISSION_ACCESS_LOCAL_NETWORK)
            return
        }

        busyPackages.add(item.packageName)
        adapter.notifyDataSetChanged()
        val verb = if (enable) "Enabling" else "Disabling"
        tvAppManagerStatus.text = "$verb ${item.packageName}..."

        lifecycleScope.launch {
            val res = LocalAdbCommandRunner.setPackageEnabled(
                context = this@AppManagerActivity,
                packageName = item.packageName,
                enable = enable
            )
            if (isFinishing || isDestroyed) return@launch
            busyPackages.remove(item.packageName)

            if (res.success) {
                tvAppManagerStatus.text = res.output.ifBlank {
                    "${if (enable) "Enabled" else "Disabled"} ${item.packageName}"
                }
                showAppToast("${if (enable) "Enabled" else "Disabled"} ${item.label}", longDuration = false)
                refreshSinglePackage(item.packageName)
            } else {
                tvAppManagerStatus.text = "Failed: ${res.output}"
                showAppToast("Action failed (check status)", longDuration = true)
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun refreshSinglePackage(pkgName: String) {
        lifecycleScope.launch {
            val refreshed = withContext(Dispatchers.IO) {
                querySingleInstalledApp(pkgName)
            }
            if (isFinishing || isDestroyed) return@launch
            val idx = allApps.indexOfFirst { it.packageName == pkgName }
            if (refreshed != null) {
                if (idx >= 0) {
                    allApps[idx] = refreshed
                } else {
                    allApps.add(refreshed)
                    allApps.sortWith(
                        compareBy<ManagedAppItem> { it.labelLower }
                            .thenBy { it.packageName }
                    )
                }
            } else if (idx >= 0) {
                allApps.removeAt(idx)
            }
            applyFilters()
        }
    }

    private inner class AppListAdapter : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@AppManagerActivity)
        private val colorOk = ContextCompat.getColor(this@AppManagerActivity, R.color.status_ok_fg)
        private val colorOff = ContextCompat.getColor(this@AppManagerActivity, R.color.status_off_fg)

        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): ManagedAppItem = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: inflater.inflate(R.layout.item_app_manager, parent, false)
            val holder = (view.tag as? ViewHolder) ?: ViewHolder(
                card = view.findViewById(R.id.cardAppRow),
                tvName = view.findViewById(R.id.tvRowAppName),
                tvPkg = view.findViewById(R.id.tvRowPackageName),
                tvMeta = view.findViewById(R.id.tvRowMeta),
                btnToggle = view.findViewById(R.id.btnRowToggleEnable)
            ).also { view.tag = it }

            val item = filteredApps[position]
            val isBusy = item.packageName in busyPackages

            holder.tvName.text = item.label
            holder.tvPkg.text = item.packageName

            val typeTag = when {
                item.isUpdatedSystemApp -> "System (Updated)"
                item.isSystemApp -> "System"
                else -> "User"
            }
            val launchTag = if (item.isLaunchable) "Launchable" else "No launcher"
            holder.tvMeta.text = "$typeTag • $launchTag • ${item.enabledStateLabel}"
            holder.tvMeta.setTextColor(if (item.isEnabled) colorOk else colorOff)

            holder.btnToggle.isEnabled = !isBusy
            holder.btnToggle.text = when {
                isBusy -> "..."
                item.isEnabled -> "Disable"
                else -> "Enable"
            }
            holder.btnToggle.setOnClickListener {
                requestToggleAppEnabled(item)
            }
            holder.card.setOnClickListener {
                lastOpenedPackage = item.packageName
                startActivity(AppDetailActivity.createIntent(this@AppManagerActivity, item.packageName))
            }
            return view
        }
    }

    private data class ViewHolder(
        val card: MaterialCardView,
        val tvName: TextView,
        val tvPkg: TextView,
        val tvMeta: TextView,
        val btnToggle: Button
    )

    override fun onResume() {
        super.onResume()
        val reopened = lastOpenedPackage
        lastOpenedPackage = null
        if (allApps.isEmpty()) {
            loadAllPackages()
        } else if (reopened != null) {
            refreshSinglePackage(reopened)
        }
    }

    override fun onDestroy() {
        etAppSearch.removeCallbacks(pendingFilterRunnable)
        loadAppsJob?.cancel()
        super.onDestroy()
    }
}
