package anu.autotcpip

import android.graphics.Typeface
import android.net.Uri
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
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class AdbLogsActivity : AppCompatActivity() {

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarAdbLogs: MaterialToolbar
    private lateinit var swVerboseLogging: MaterialSwitch
    private lateinit var tvVerboseLoggingHint: TextView
    private lateinit var etLogSearch: EditText
    private lateinit var cgLogFilter: ChipGroup
    private lateinit var tvLogsCount: TextView
    private lateinit var btnRefreshLogs: Button
    private lateinit var btnCopyAllLogs: Button
    private lateinit var btnExportLogs: Button
    private lateinit var btnClearAllLogs: Button
    private lateinit var tvLogsEmpty: TextView
    private lateinit var lvAdbLogs: ListView

    private data class SearchableLogItem(
        val entry: AdbLogEntry,
        val formattedTimestamp: String,
        val searchBlobLower: String
    )

    private val allEntries = ArrayList<SearchableLogItem>()
    private val filteredEntries = ArrayList<SearchableLogItem>()
    private lateinit var adapter: LogListAdapter
    private var pendingExportEntries: List<AdbLogEntry> = emptyList()
    private var updatingUi: Boolean = false
    private var loadLogsJob: Job? = null
    private var logUpdatesJob: Job? = null
    private val pendingFilterRunnable = Runnable {
        if (!isFinishing && !isDestroyed) applyFilter()
    }

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        val entriesToExport = pendingExportEntries
        pendingExportEntries = emptyList()
        if (uri == null) return@registerForActivityResult

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val resolvedEntries = entriesToExport.ifEmpty { AdbLogStore.getEntries(applicationContext) }
                    val content = AdbLogStore.formatExportDocument(applicationContext, resolvedEntries)
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Unable to open destination file.")
                    resolvedEntries.size
                }
            }
            if (result.isSuccess) {
                showAppToast("Exported ${result.getOrDefault(0)} log entry(s)", longDuration = false)
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Export failed"
                showAppToast("Export failed: $msg", longDuration = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_adb_logs)

        rootContainer = findViewById(R.id.adbLogsRootContainer)
        toolbarAdbLogs = findViewById(R.id.toolbarAdbLogs)
        swVerboseLogging = findViewById(R.id.swVerboseLogging)
        tvVerboseLoggingHint = findViewById(R.id.tvVerboseLoggingHint)
        etLogSearch = findViewById(R.id.etLogSearch)
        cgLogFilter = findViewById(R.id.cgLogFilter)
        tvLogsCount = findViewById(R.id.tvLogsCount)
        btnRefreshLogs = findViewById(R.id.btnRefreshLogs)
        btnCopyAllLogs = findViewById(R.id.btnCopyAllLogs)
        btnExportLogs = findViewById(R.id.btnExportLogs)
        btnClearAllLogs = findViewById(R.id.btnClearAllLogs)
        tvLogsEmpty = findViewById(R.id.tvLogsEmpty)
        lvAdbLogs = findViewById(R.id.lvAdbLogs)

        toolbarAdbLogs.setNavigationOnClickListener { finish() }
        rootContainer.applyEdgeToEdgeInsets()

        val initialVerbose = AppPrefs.isVerboseLoggingEnabled(this)
        swVerboseLogging.isChecked = initialVerbose
        updateVerboseHint(initialVerbose)
        swVerboseLogging.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AppPrefs.setVerboseLoggingEnabled(this, isChecked)
            updateVerboseHint(isChecked)
            if (isChecked) {
                AdbLogStore.logInfo(
                    this,
                    "Settings",
                    "debug_logging=true",
                    "Debug / verbose logging enabled."
                )
                loadLogs()
            }
        }

        adapter = LogListAdapter()
        lvAdbLogs.adapter = adapter

        etLogSearch.dismissKeyboardOnSearchAction()
        etLogSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                etLogSearch.removeCallbacks(pendingFilterRunnable)
                etLogSearch.postDelayed(pendingFilterRunnable, 90L)
            }
        })

        cgLogFilter.setOnCheckedStateChangeListener { _, _ -> applyFilter() }

        btnRefreshLogs.setOnClickListener { loadLogs() }
        btnCopyAllLogs.setOnClickListener { copyFilteredLogs() }
        btnExportLogs.setOnClickListener { startExportLogs() }
        btnClearAllLogs.setOnClickListener { confirmClearLogs() }
    }

    private fun updateVerboseHint(enabled: Boolean) {
        tvVerboseLoggingHint.text = if (enabled) {
            "Enabled: logging all ADB commands, steps, outputs, warnings, errors, and crashes."
        } else {
            "Disabled: only crashes and errors are logged."
        }
    }


    private fun loadLogs() {
        loadLogsJob?.cancel()
        loadLogsJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                AdbLogStore.getEntries(applicationContext).map { e ->
                    val blob = buildString(
                        e.source.length + e.level.length + (e.command?.length ?: 0) + e.output.length + 4
                    ) {
                        append(e.source)
                        append('\n')
                        append(e.level)
                        if (!e.command.isNullOrEmpty()) {
                            append('\n')
                            append(e.command)
                        }
                        if (e.output.isNotEmpty()) {
                            append('\n')
                            append(e.output)
                        }
                    }.lowercase(Locale.ROOT)
                    SearchableLogItem(
                        entry = e,
                        formattedTimestamp = AdbLogStore.formatTimestamp(e.timestampMs),
                        searchBlobLower = blob
                    )
                }
            }
            if (isFinishing || isDestroyed) return@launch
            allEntries.clear()
            allEntries.addAll(loaded)
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = etLogSearch.text.toString().trim().lowercase(Locale.ROOT)
        val chipId = cgLogFilter.checkedChipId

        filteredEntries.clear()
        var errCount = 0
        var crashCount = 0
        for (item in allEntries) {
            val e = item.entry
            if (e.level == AdbLogStore.LEVEL_ERROR) errCount++
            else if (e.level == AdbLogStore.LEVEL_CRASH) crashCount++

            val matchesChip = when (chipId) {
                R.id.chipLogErrors -> e.level == AdbLogStore.LEVEL_ERROR || e.level == AdbLogStore.LEVEL_CRASH
                R.id.chipLogCrashes -> e.level == AdbLogStore.LEVEL_CRASH
                R.id.chipLogShell -> e.source.equals("Shell", ignoreCase = true)
                R.id.chipLogInstaller -> e.source in INSTALLER_SOURCES
                R.id.chipLogAppManager -> e.source in APP_MANAGER_SOURCES
                R.id.chipLogAdbSystem -> e.source in ADB_SYSTEM_SOURCES
                else -> true
            }
            val matchesQuery = q.isEmpty() || item.searchBlobLower.contains(q)

            if (matchesChip && matchesQuery) {
                filteredEntries.add(item)
            }
        }

        tvLogsCount.text = "Showing ${filteredEntries.size}/${allEntries.size} ($errCount err • $crashCount crash)"

        tvLogsEmpty.visibility = if (filteredEntries.isEmpty()) View.VISIBLE else View.GONE
        lvAdbLogs.visibility = if (filteredEntries.isEmpty()) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    private fun copyFilteredLogs() {
        if (filteredEntries.isEmpty()) {
            showAppToast("No logs to copy", longDuration = false)
            return
        }
        val snapshot = filteredEntries.map { it.entry }
        btnCopyAllLogs.isEnabled = false
        lifecycleScope.launch {
            val text = withContext(Dispatchers.Default) {
                AdbLogStore.formatExportDocument(applicationContext, snapshot)
            }
            if (isFinishing || isDestroyed) return@launch
            btnCopyAllLogs.isEnabled = true
            copyToClipboard("ADB Logs", text)
        }
    }

    private fun startExportLogs() {
        val toExport = if (filteredEntries.isNotEmpty()) {
            filteredEntries.map { it.entry }
        } else {
            allEntries.map { it.entry }
        }
        if (toExport.isEmpty()) {
            showAppToast("No logs to export yet", longDuration = false)
            return
        }
        pendingExportEntries = toExport
        runCatching {
            exportLogsLauncher.launch(AdbLogStore.suggestExportFileName())
        }.onFailure { err ->
            pendingExportEntries = emptyList()
            showAppToast("Cannot open file picker: ${err.message}", longDuration = true)
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        copyTextToClipboard(label, text)
    }

    private fun confirmClearLogs() {
        if (allEntries.isEmpty()) {
            showAppToast("Logs are already empty", longDuration = false)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear ADB logs?")
            .setMessage("Delete all ${allEntries.size} stored log and crash entries?")
            .setPositiveButton("Clear") { _, _ ->
                AdbLogStore.clear(applicationContext)
                loadLogs()
                showAppToast("ADB logs cleared", longDuration = false)
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun showEntryDetailDialog(entry: AdbLogEntry) {
        val formatted = AdbLogStore.formatEntryText(entry)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("${entry.level} • ${entry.source}")
            .setMessage(formatted)
            .setPositiveButton("Copy") { _, _ ->
                copyToClipboard("ADB Log Entry", formatted)
            }
            .setNegativeButton("Close", null)
            .showLifecycleAware(this)
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            textSize = 12f
        }
    }

    private inner class LogListAdapter : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@AdbLogsActivity)

        override fun getCount(): Int = filteredEntries.size
        override fun getItem(position: Int): AdbLogEntry = filteredEntries[position].entry
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: inflater.inflate(R.layout.item_adb_log, parent, false)
            val holder = (view.tag as? ViewHolder) ?: ViewHolder(
                card = view.findViewById(R.id.cardLogRow),
                tvLevel = view.findViewById(R.id.tvLogLevelBadge),
                tvMeta = view.findViewById(R.id.tvLogMeta),
                tvCommand = view.findViewById(R.id.tvLogCommand),
                tvPreview = view.findViewById(R.id.tvLogOutputPreview)
            ).also { view.tag = it }

            val item = filteredEntries[position]
            val entry = item.entry
            val pillState = when (entry.level) {
                AdbLogStore.LEVEL_CRASH, AdbLogStore.LEVEL_ERROR -> StatusPillState.OFF
                AdbLogStore.LEVEL_INFO -> StatusPillState.OK
                else -> StatusPillState.NEUTRAL
            }
            holder.tvLevel.applyStatusPill(entry.level, pillState)

            holder.tvMeta.text = buildString {
                append(item.formattedTimestamp)
                append(" • ")
                append(entry.source)
                entry.exitCode?.let { append(" • exit $it") }
            }

            if (!entry.command.isNullOrBlank()) {
                holder.tvCommand.visibility = View.VISIBLE
                holder.tvCommand.text = "$ ${entry.command}"
            } else {
                holder.tvCommand.visibility = View.GONE
            }

            holder.tvPreview.text = entry.output.ifBlank { "(no output)" }
            holder.card.setOnClickListener { showEntryDetailDialog(entry) }
            return view
        }
    }

    private data class ViewHolder(
        val card: MaterialCardView,
        val tvLevel: TextView,
        val tvMeta: TextView,
        val tvCommand: TextView,
        val tvPreview: TextView
    )

    override fun onStart() {
        super.onStart()
        logUpdatesJob?.cancel()
        logUpdatesJob = lifecycleScope.launch {
            AdbLogStore.logVersion.drop(1).collect {
                delay(150L)
                if (!isFinishing && !isDestroyed) {
                    loadLogs()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val verbose = AppPrefs.isVerboseLoggingEnabled(this)
        updatingUi = true
        swVerboseLogging.isChecked = verbose
        updatingUi = false
        updateVerboseHint(verbose)
        loadLogs()
    }

    override fun onStop() {
        logUpdatesJob?.cancel()
        logUpdatesJob = null
        super.onStop()
    }

    override fun onDestroy() {
        etLogSearch.removeCallbacks(pendingFilterRunnable)
        logUpdatesJob?.cancel()
        loadLogsJob?.cancel()
        super.onDestroy()
    }

    companion object {
        private val INSTALLER_SOURCES = setOf("Installer", "IPCBridge")
        private val APP_MANAGER_SOURCES = setOf("AppManager", "Permissions", "AppOps")
        private val ADB_SYSTEM_SOURCES = setOf("TcpipWorker", "Pairing", "Accessibility", "Boot", "DebugGuard")
    }
}
