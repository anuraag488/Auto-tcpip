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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    private val allEntries = ArrayList<AdbLogEntry>()
    private val filteredEntries = ArrayList<AdbLogEntry>()
    private lateinit var adapter: LogListAdapter
    private var pendingExportEntries: List<AdbLogEntry> = emptyList()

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
        applySystemBarInsets()

        val initialVerbose = AdbConnectionManager.isVerboseLoggingEnabled(this)
        swVerboseLogging.isChecked = initialVerbose
        updateVerboseHint(initialVerbose)
        swVerboseLogging.setOnCheckedChangeListener { _, isChecked ->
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

    private fun loadLogs() {
        uiScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                AdbLogStore.getEntries(applicationContext)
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
        for (e in allEntries) {
            val matchesChip = when (chipId) {
                R.id.chipLogErrors -> e.level == AdbLogStore.LEVEL_ERROR || e.level == AdbLogStore.LEVEL_CRASH
                R.id.chipLogCrashes -> e.level == AdbLogStore.LEVEL_CRASH
                R.id.chipLogShell -> e.source.equals("Shell", ignoreCase = true)
                R.id.chipLogInstaller -> e.source.equals("Installer", ignoreCase = true)
                R.id.chipLogAppManager -> e.source in setOf("AppManager", "Permissions", "AppOps")
                R.id.chipLogAdbSystem -> e.source in setOf("TcpipWorker", "Pairing", "Accessibility", "Boot")
                else -> true
            }
            val matchesQuery = q.isEmpty() ||
                e.source.lowercase(Locale.ROOT).contains(q) ||
                e.level.lowercase(Locale.ROOT).contains(q) ||
                e.command.orEmpty().lowercase(Locale.ROOT).contains(q) ||
                e.output.lowercase(Locale.ROOT).contains(q)

            if (matchesChip && matchesQuery) {
                filteredEntries.add(e)
            }
        }

        val errCount = allEntries.count { it.level == AdbLogStore.LEVEL_ERROR }
        val crashCount = allEntries.count { it.level == AdbLogStore.LEVEL_CRASH }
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
            ArrayList(allEntries)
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
            .show()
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
            .show()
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
        swVerboseLogging.isChecked = AdbConnectionManager.isVerboseLoggingEnabled(this)
        updateVerboseHint(swVerboseLogging.isChecked)
        loadLogs()
    }

    override fun onStop() {
        MainActivity.onUiActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
