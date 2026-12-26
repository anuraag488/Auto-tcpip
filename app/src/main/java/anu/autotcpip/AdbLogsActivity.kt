package anu.autotcpip

import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class AdbLogsActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
        val searchBlobLower: String
    )

    private val allEntries = ArrayList<SearchableLogItem>()
    private val filteredEntries = ArrayList<AdbLogEntry>()
    private lateinit var adapter: LogListAdapter
    private var pendingExportEntries: List<AdbLogEntry> = emptyList()
    private var updatingUi: Boolean = false
    private var loadLogsJob: Job? = null

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        val entriesToExport = pendingExportEntries
        pendingExportEntries = emptyList()
        if (uri == null) return@registerForActivityResult

        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val content = AdbLogStore.formatExportDocument(applicationContext, entriesToExport)
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Unable to open destination file.")
                }
            }
            if (result.isSuccess) {
                Toast.makeText(
                    applicationContext,
                    "Exported ${entriesToExport.size} log entry(s)",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Export failed"
                Toast.makeText(applicationContext, "Export failed: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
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

        val initialVerbose = AdbConnectionManager.isVerboseLoggingEnabled(this)
        swVerboseLogging.isChecked = initialVerbose
        updateVerboseHint(initialVerbose)
        swVerboseLogging.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            AdbConnectionManager.setVerboseLoggingEnabled(this, isChecked)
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

        etLogSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = applyFilter()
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
        loadLogsJob = uiScope.launch {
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
                    SearchableLogItem(e, blob)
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
                filteredEntries.add(e)
            }
        }

        tvLogsCount.text = "Showing ${filteredEntries.size}/${allEntries.size} ($errCount err • $crashCount crash)"

        tvLogsEmpty.visibility = if (filteredEntries.isEmpty()) View.VISIBLE else View.GONE
        lvAdbLogs.visibility = if (filteredEntries.isEmpty()) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    private fun copyFilteredLogs() {
        if (filteredEntries.isEmpty()) {
            Toast.makeText(applicationContext, "No logs to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val text = AdbLogStore.formatExportDocument(applicationContext, filteredEntries)
        copyToClipboard("ADB Logs", text)
    }

    private fun startExportLogs() {
        val toExport = if (filteredEntries.isNotEmpty()) {
            ArrayList(filteredEntries)
        } else {
            allEntries.map { it.entry }
        }
        if (toExport.isEmpty()) {
            Toast.makeText(applicationContext, "No logs to export yet", Toast.LENGTH_SHORT).show()
            return
        }
        pendingExportEntries = toExport
        runCatching {
            exportLogsLauncher.launch(AdbLogStore.suggestExportFileName())
        }.onFailure { err ->
            pendingExportEntries = emptyList()
            Toast.makeText(applicationContext, "Cannot open file picker: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(applicationContext, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmClearLogs() {
        if (allEntries.isEmpty()) {
            Toast.makeText(applicationContext, "Logs are already empty", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear ADB logs?")
            .setMessage("Delete all ${allEntries.size} stored log and crash entries?")
            .setPositiveButton("Clear") { _, _ ->
                AdbLogStore.clear(applicationContext)
                loadLogs()
                Toast.makeText(applicationContext, "ADB logs cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(this)
    }

    private fun showEntryDetailDialog(entry: AdbLogEntry) {
        val formatted = AdbLogStore.formatEntryText(entry)
        MaterialAlertDialogBuilder(this)
            .setTitle("${entry.level} • ${entry.source}")
            .setMessage(formatted)
            .setPositiveButton("Copy") { _, _ ->
                copyToClipboard("ADB Log Entry", formatted)
            }
            .setNegativeButton("Close", null)
            .showLifecycleAware(this)
    }

    private inner class LogListAdapter : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@AdbLogsActivity)

        override fun getCount(): Int = filteredEntries.size
        override fun getItem(position: Int): AdbLogEntry = filteredEntries[position]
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

            val entry = filteredEntries[position]
            holder.tvLevel.text = entry.level
            when (entry.level) {
                AdbLogStore.LEVEL_CRASH, AdbLogStore.LEVEL_ERROR -> {
                    holder.tvLevel.setBackgroundResource(R.drawable.bg_status_pill_off)
                    holder.tvLevel.setTextColor(ContextCompat.getColor(this@AdbLogsActivity, R.color.status_off_fg))
                }
                AdbLogStore.LEVEL_INFO -> {
                    holder.tvLevel.setBackgroundResource(R.drawable.bg_status_pill_ok)
                    holder.tvLevel.setTextColor(ContextCompat.getColor(this@AdbLogsActivity, R.color.status_ok_fg))
                }
                else -> {
                    holder.tvLevel.setBackgroundResource(R.drawable.bg_status_pill_neutral)
                    holder.tvLevel.setTextColor(ContextCompat.getColor(this@AdbLogsActivity, R.color.status_neutral_fg))
                }
            }

            holder.tvMeta.text = buildString {
                append(AdbLogStore.formatTimestamp(entry.timestampMs))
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
        MainActivity.onUiActivityStarted()
    }

    override fun onResume() {
        super.onResume()
        val verbose = AdbConnectionManager.isVerboseLoggingEnabled(this)
        updatingUi = true
        swVerboseLogging.isChecked = verbose
        updatingUi = false
        updateVerboseHint(verbose)
        loadLogs()
    }

    override fun onStop() {
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        loadLogsJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    companion object {
        private val INSTALLER_SOURCES = setOf("Installer", "IPCBridge")
        private val APP_MANAGER_SOURCES = setOf("AppManager", "Permissions", "AppOps")
        private val ADB_SYSTEM_SOURCES = setOf("TcpipWorker", "Pairing", "Accessibility", "Boot", "DebugGuard")
    }
}

