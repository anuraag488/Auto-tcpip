package anu.autotcpip

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class AdbLogEntry(
    val timestampMs: Long,
    val level: String,      // DEBUG, INFO, WARN, ERROR, CRASH
    val source: String,     // Shell, Installer, IPCBridge, AppManager, Permissions, AppOps, TcpipWorker, Pairing, Accessibility, DebugGuard, Boot, AppCrash
    val command: String?,
    val exitCode: Int?,
    val endpoint: String?,
    val output: String
)

data class AdbLogStats(
    val total: Int,
    val errors: Int,
    val crashes: Int
)

object AdbLogStore {

    const val LEVEL_DEBUG = "DEBUG"
    const val LEVEL_INFO = "INFO"
    const val LEVEL_WARN = "WARN"
    const val LEVEL_ERROR = "ERROR"
    const val LEVEL_CRASH = "CRASH"

    private const val TAG = "AdbLogStore"
    private const val LOG_FILE_NAME = "adb_logs.json"
    private const val MAX_ENTRIES = 300
    private const val MAX_OUTPUT_CHARS = 8_000
    private const val FLUSH_COALESCE_MS = 750L

    private val PEM_PRIVATE_KEY_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"""
    )
    private val SECRET_KV_REGEX = Regex(
        """(?i)\b(password|passwd|psk|passphrase|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token)\s*([:=])\s*([^\s,;'"`]+)"""
    )
    private val BEARER_TOKEN_REGEX = Regex(
        """(?i)\b(Bearer)\s+[A-Za-z0-9._~+/=-]{8,}"""
    )
    private val PAIRING_CODE_REGEX = Regex(
        """(?i)\b(pair(?:ing)?\s+(?:code|pin)\s*[:=]?\s*)\d{6}\b"""
    )

    private val DISPLAY_TS_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val EXPORT_NAME_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    private val stateLock = Any()
    private val diskLock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val crashHandlerInstalled = AtomicBoolean(false)

    private var cachedEntries: ArrayDeque<AdbLogEntry>? = null
    private var diskLoaded = false
    private var preloadJob: Job? = null
    private var flushDirty = false
    private var flushJob: Job? = null
    private var writeGeneration: Long = 0L
    private var lastDiskGeneration: Long = -1L

    fun preloadAsync(context: Context) {
        val appContext = context.applicationContext
        synchronized(stateLock) {
            ensurePreloadStartedLocked(appContext)
        }
    }

    fun installCrashHandler(context: Context) {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stack = sw.toString()
                val source = when {
                    stack.contains("AdbShellActivity") || stack.contains("LocalAdbCommandRunner") -> "Shell"
                    stack.contains("AdbPackageInstaller") || stack.contains("PackageInstall") ||
                        stack.contains("SessionPackageInstaller") || stack.contains("SilentInstallBridgeService") -> "Installer"
                    stack.contains("AppManagerActivity") || stack.contains("AppDetailActivity") -> "AppManager"
                    stack.contains("DebuggingGuard") -> "DebugGuard"
                    else -> "AppCrash"
                }
                append(
                    context = appContext,
                    level = LEVEL_CRASH,
                    source = source,
                    command = "Uncaught exception on thread '${thread.name}'",
                    exitCode = null,
                    endpoint = null,
                    output = stack
                )
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun signalNameForExitCode(exitCode: Int?): String? {
        if (exitCode == null || exitCode !in 129..255) return null
        val sig = exitCode - 128
        return when (sig) {
            1 -> "SIGHUP"
            2 -> "SIGINT"
            3 -> "SIGQUIT"
            4 -> "SIGILL"
            6 -> "SIGABRT"
            7 -> "SIGBUS"
            8 -> "SIGFPE"
            9 -> "SIGKILL"
            11 -> "SIGSEGV"
            13 -> "SIGPIPE"
            14 -> "SIGALRM"
            15 -> "SIGTERM"
            else -> "SIG$sig"
        }
    }

    fun logDebug(
        context: Context,
        source: String,
        command: String?,
        output: String,
        exitCode: Int? = null,
        endpoint: String? = null
    ) {
        append(context, LEVEL_DEBUG, source, command, exitCode, endpoint, output)
    }

    fun logInfo(
        context: Context,
        source: String,
        command: String?,
        output: String,
        exitCode: Int? = 0,
        endpoint: String? = null
    ) {
        append(context, LEVEL_INFO, source, command, exitCode, endpoint, output)
    }

    fun logWarn(
        context: Context,
        source: String,
        command: String?,
        output: String,
        exitCode: Int? = null,
        endpoint: String? = null
    ) {
        append(context, LEVEL_WARN, source, command, exitCode, endpoint, output)
    }

    fun logError(
        context: Context,
        source: String,
        command: String?,
        output: String,
        exitCode: Int? = -1,
        endpoint: String? = null
    ) {
        append(context, LEVEL_ERROR, source, command, exitCode, endpoint, output)
    }

    fun logShellCrash(
        context: Context,
        source: String,
        command: String?,
        reason: String,
        partialOutput: String = "",
        exitCode: Int? = null,
        endpoint: String? = null,
        throwable: Throwable? = null
    ) {
        val body = buildString {
            append("[SHELL CRASH] ")
            append(reason)
            if (partialOutput.isNotBlank()) {
                append("\n\n--- Partial Output ---\n")
                append(partialOutput.trim())
            }
            if (throwable != null) {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                append("\n\n--- Stack Trace ---\n")
                append(sw.toString().trim())
            }
        }
        append(context, LEVEL_CRASH, source, command, exitCode, endpoint, body)
    }

    private fun redactSensitive(text: String): String {
        if (text.isEmpty()) return text
        var out = PEM_PRIVATE_KEY_REGEX.replace(text, "[REDACTED PRIVATE KEY]")
        out = SECRET_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]" }
        out = BEARER_TOKEN_REGEX.replace(out) { m -> "${m.groupValues[1]} [REDACTED]" }
        out = PAIRING_CODE_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        return out
    }

    fun append(
        context: Context,
        level: String,
        source: String,
        command: String?,
        exitCode: Int?,
        endpoint: String?,
        output: String
    ) {
        val appContext = context.applicationContext

        val alwaysRecord = level == LEVEL_CRASH || level == LEVEL_ERROR
        if (!alwaysRecord && !AppPrefs.isVerboseLoggingEnabled(appContext)) {
            return
        }

        val sanitizedOutput = redactSensitive(output)
        val clippedOutput = if (sanitizedOutput.length > MAX_OUTPUT_CHARS) {
            sanitizedOutput.take(MAX_OUTPUT_CHARS) + "\n... [truncated]"
        } else {
            sanitizedOutput
        }

        val entry = AdbLogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            source = source,
            command = command?.let { redactSensitive(it) }?.take(600),
            exitCode = exitCode,
            endpoint = endpoint,
            output = clippedOutput
        )

        val immediateWrite: Pair<Long, List<AdbLogEntry>>? = synchronized(stateLock) {
            if (level == LEVEL_CRASH) {
                val list = getOrLoadEntriesLocked(appContext)
                list.addFirst(entry)
                while (list.size > MAX_ENTRIES) {
                    list.removeLast()
                }
                val gen = ++writeGeneration
                flushDirty = false
                flushJob?.cancel()
                flushJob = null
                gen to ArrayList(list)
            } else {
                val list = cachedEntries ?: ArrayDeque<AdbLogEntry>().also { cachedEntries = it }
                list.addFirst(entry)
                while (list.size > MAX_ENTRIES) {
                    list.removeLast()
                }
                ++writeGeneration
                flushDirty = true
                if (diskLoaded) {
                    ensureFlushLoopRunningLocked(appContext)
                } else {
                    ensurePreloadStartedLocked(appContext)
                }
                null
            }
        }

        if (immediateWrite != null) {
            writeSnapshotToDisk(appContext, immediateWrite.second, immediateWrite.first)
        }
    }

    fun getEntries(context: Context): List<AdbLogEntry> {
        val appContext = context.applicationContext
        return synchronized(stateLock) {
            ArrayList(getOrLoadEntriesLocked(appContext))
        }
    }

    fun getStats(context: Context): AdbLogStats {
        val appContext = context.applicationContext
        return synchronized(stateLock) {
            computeStats(getOrLoadEntriesLocked(appContext))
        }
    }

    private fun computeStats(entries: List<AdbLogEntry>): AdbLogStats {
        var crashes = 0
        var errors = 0
        for (e in entries) {
            if (e.level == LEVEL_CRASH) crashes++
            else if (e.level == LEVEL_ERROR) errors++
        }
        return AdbLogStats(total = entries.size, errors = errors, crashes = crashes)
    }

    fun clear(context: Context) {
        val appContext = context.applicationContext
        val clearGen = synchronized(stateLock) {
            preloadJob?.cancel()
            preloadJob = null
            diskLoaded = true
            flushDirty = false
            flushJob?.cancel()
            flushJob = null
            cachedEntries = ArrayDeque()
            ++writeGeneration
        }
        ioScope.launch {
            synchronized(diskLock) {
                if (clearGen < lastDiskGeneration) return@synchronized
                lastDiskGeneration = clearGen
                runCatching {
                    File(appContext.filesDir, LOG_FILE_NAME).delete()
                    File(appContext.filesDir, "$LOG_FILE_NAME.tmp").delete()
                }
            }
        }
    }

    fun formatTimestamp(tsMs: Long): String {
        return Instant.ofEpochMilli(tsMs)
            .atZone(ZoneId.systemDefault())
            .format(DISPLAY_TS_FORMAT)
    }

    fun suggestExportFileName(): String {
        val stamp = Instant.now()
            .atZone(ZoneId.systemDefault())
            .format(EXPORT_NAME_FORMAT)
        return "auto-tcpip-logs-$stamp.txt"
    }

    fun formatEntryText(entry: AdbLogEntry): String {
        return buildString {
            append("[${formatTimestamp(entry.timestampMs)}] [${entry.level}] [${entry.source}]")
            entry.exitCode?.let { append(" exit=$it") }
            entry.endpoint?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
            entry.command?.takeIf { it.isNotBlank() }?.let {
                append("\n$ ")
                append(it)
            }
            if (entry.output.isNotBlank()) {
                append("\n")
                append(entry.output.trimEnd())
            } else {
                append("\n(no output)")
            }
        }
    }

    fun formatExportDocument(context: Context, entries: List<AdbLogEntry>): String {
        val appContext = context.applicationContext
        val versionStr = runCatching {
            val pi = appContext.packageManager.getPackageInfoCompat(appContext.packageName, 0L)
            "${pi.versionName ?: "?"} (${pi.longVersionCode})"
        }.getOrDefault("unknown")

        val verboseOn = AppPrefs.isVerboseLoggingEnabled(appContext)
        return buildString {
            appendLine("=== Auto TCP/IP 5555 Diagnostic Logs ===")
            appendLine("Exported: ${formatTimestamp(System.currentTimeMillis())}")
            appendLine("App: ${appContext.packageName} v$versionStr")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Debug/Verbose Logging: ${if (verboseOn) "ENABLED" else "DISABLED (errors & crashes only)"}")
            appendLine("Entries Exported: ${entries.size}")
            appendLine("========================================")
            appendLine()
            if (entries.isEmpty()) {
                appendLine("(No log entries)")
            } else {
                append(
                    entries.joinToString("\n\n----------------------------------------\n\n") {
                        formatEntryText(it)
                    }
                )
                appendLine()
            }
        }
    }

    private fun ensurePreloadStartedLocked(appContext: Context) {
        if (diskLoaded || preloadJob?.isActive == true) return
        preloadJob = ioScope.launch {
            val fromDisk = readEntriesFromDisk(appContext)
            synchronized(stateLock) {
                if (!diskLoaded) {
                    val existing = cachedEntries
                    val merged = ArrayDeque<AdbLogEntry>()
                    if (existing != null) {
                        for (e in existing) {
                            if (merged.size < MAX_ENTRIES) merged.addLast(e)
                        }
                    }
                    for (e in fromDisk) {
                        if (merged.size < MAX_ENTRIES) merged.addLast(e)
                    }
                    cachedEntries = merged
                    diskLoaded = true
                }
                preloadJob = null
                if (flushDirty) {
                    ensureFlushLoopRunningLocked(appContext)
                }
            }
        }
    }

    private fun ensureFlushLoopRunningLocked(appContext: Context) {
        if (flushJob?.isActive == true) return
        flushJob = ioScope.launch {
            while (true) {
                delay(FLUSH_COALESCE_MS)
                val pending = synchronized(stateLock) {
                    if (!flushDirty) {
                        flushJob = null
                        return@launch
                    }
                    flushDirty = false
                    cachedEntries?.let { writeGeneration to ArrayList(it) }
                } ?: return@launch
                writeSnapshotToDisk(appContext, pending.second, pending.first)
                val keepLooping = synchronized(stateLock) {
                    if (!flushDirty) {
                        flushJob = null
                        false
                    } else {
                        true
                    }
                }
                if (!keepLooping) return@launch
            }
        }
    }

    private fun getOrLoadEntriesLocked(context: Context): ArrayDeque<AdbLogEntry> {
        if (diskLoaded) {
            return cachedEntries ?: ArrayDeque<AdbLogEntry>().also { cachedEntries = it }
        }
        val fromDisk = readEntriesFromDisk(context)
        val existing = cachedEntries
        val merged = ArrayDeque<AdbLogEntry>()
        if (existing != null) {
            for (e in existing) {
                if (merged.size < MAX_ENTRIES) merged.addLast(e)
            }
        }
        for (e in fromDisk) {
            if (merged.size < MAX_ENTRIES) merged.addLast(e)
        }
        cachedEntries = merged
        diskLoaded = true
        return merged
    }

    private fun readEntriesFromDisk(context: Context): List<AdbLogEntry> {
        return synchronized(diskLock) {
            val file = File(context.filesDir, LOG_FILE_NAME)
            if (!file.exists()) return@synchronized emptyList()
            runCatching {
                val text = file.readText(Charsets.UTF_8)
                if (text.isBlank()) return@runCatching emptyList()
                val arr = JSONArray(text)
                val list = ArrayList<AdbLogEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list.add(
                        AdbLogEntry(
                            timestampMs = o.optLong("ts", 0L),
                            level = o.optString("level", LEVEL_INFO),
                            source = o.optString("source", "ADB"),
                            command = if (o.isNull("cmd")) null else o.optString("cmd").takeIf { it.isNotBlank() },
                            exitCode = if (o.isNull("exit")) null else o.optInt("exit"),
                            endpoint = if (o.isNull("ep")) null else o.optString("ep").takeIf { it.isNotBlank() },
                            output = o.optString("out", "")
                        )
                    )
                }
                list
            }.onFailure { err ->
                Log.w(TAG, "Failed reading ADB logs: ${err.message}")
            }.getOrDefault(emptyList())
        }
    }

    private fun writeSnapshotToDisk(context: Context, entries: List<AdbLogEntry>, generation: Long) {
        synchronized(diskLock) {
            if (generation < lastDiskGeneration) return
            lastDiskGeneration = generation
            runCatching {
                val arr = JSONArray()
                for (e in entries) {
                    val o = JSONObject().apply {
                        put("ts", e.timestampMs)
                        put("level", e.level)
                        put("source", e.source)
                        if (e.command != null) put("cmd", e.command) else put("cmd", JSONObject.NULL)
                        if (e.exitCode != null) put("exit", e.exitCode) else put("exit", JSONObject.NULL)
                        if (e.endpoint != null) put("ep", e.endpoint) else put("ep", JSONObject.NULL)
                        put("out", e.output)
                    }
                    arr.put(o)
                }
                val json = arr.toString()
                val target = File(context.filesDir, LOG_FILE_NAME)
                val tmp = File(context.filesDir, "$LOG_FILE_NAME.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(json, Charsets.UTF_8)
                    runCatching { tmp.delete() }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed writing ADB log file: ${err.message}")
            }
        }
    }
}
