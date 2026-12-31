#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

PROJECT_DIR="/storage/emulated/0/Download/auto-tcpip-android"
JAVA_DIR="$PROJECT_DIR/app/src/main/java/anu/autotcpip"
RES_DIR="$PROJECT_DIR/app/src/main/res"

if [ ! -d "$JAVA_DIR" ]; then
    echo "Error: Project directory not found at $PROJECT_DIR"
    exit 1
fi

echo "==> Updating Auto TCP/IP 5555 project at: $PROJECT_DIR"

# 1. Remove periodic polling worker
if [ -f "$JAVA_DIR/AccessibilityMonitorWorker.kt" ]; then
    rm -f "$JAVA_DIR/AccessibilityMonitorWorker.kt"
    echo "  [REMOVED] AccessibilityMonitorWorker.kt (replaced by event-driven triggers)"
fi

# 2. Update AutoTcpipApp.kt (async log preload off main thread)
cat << 'EOF' > "$JAVA_DIR/AutoTcpipApp.kt"
package anu.autotcpip

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.google.android.material.color.DynamicColors
import java.util.concurrent.atomic.AtomicInteger

class AutoTcpipApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        AdbLogStore.installCrashHandler(this)
        AdbLogStore.preloadAsync(this)
        DebuggingGuardManager.ensureStarted(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                isUiOpen = startedActivityCount.incrementAndGet() > 0
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivityCount.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                isUiOpen = remaining > 0
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    companion object {
        private val startedActivityCount = AtomicInteger(0)

        @Volatile
        var isUiOpen: Boolean = false
            private set
    }
}
EOF
echo "  [UPDATED] AutoTcpipApp.kt"

# 3. Update AdbLogStore.kt (eliminate main-thread synchronous disk I/O)
cat << 'EOF' > "$JAVA_DIR/AdbLogStore.kt"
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

        val clippedOutput = if (output.length > MAX_OUTPUT_CHARS) {
            output.take(MAX_OUTPUT_CHARS) + "\n... [truncated]"
        } else {
            output
        }

        val entry = AdbLogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            source = source,
            command = command?.take(600),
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

    fun getCachedStatsOrNull(): AdbLogStats? {
        return synchronized(stateLock) {
            if (!diskLoaded) return@synchronized null
            cachedEntries?.let { computeStats(it) }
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
        synchronized(diskLock) {
            if (clearGen > lastDiskGeneration) {
                lastDiskGeneration = clearGen
            }
            runCatching {
                File(appContext.filesDir, LOG_FILE_NAME).delete()
                File(appContext.filesDir, "$LOG_FILE_NAME.tmp").delete()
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
EOF
echo "  [UPDATED] AdbLogStore.kt"

# 4. Update AdbShellSession.kt (monotonic elapsedRealtime + leak-free timeout close)
cat << 'EOF' > "$JAVA_DIR/AdbShellSession.kt"
package anu.autotcpip

import android.os.SystemClock
import android.util.Log
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

sealed class ShellExecOutcome {
    data class Completed(val exitCode: Int, val output: String) : ShellExecOutcome()
    data class ShellDied(val partialOutput: String) : ShellExecOutcome()
    data class TimedOut(val partialOutput: String) : ShellExecOutcome()
}

/**
 * Unified persistent `exec:sh -s` session over an [AdbStream] with bounded line buffering.
 * Shared by [LocalAdbCommandRunner] (exit-code heredoc execution) and [AdbPackageInstaller]
 * (token-delimited commands and binary stdin streaming with inactivity watchdog).
 */
class AdbShellSession(
    private val stream: AdbStream,
    val endpoint: String = ""
) : Closeable {

    private val out = stream.openOutputStream()
    private val linesChannel = Channel<String>(capacity = CHANNEL_LINE_CAPACITY)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val alive = AtomicBoolean(true)

    init {
        ioScope.launch {
            val input = stream.openInputStream()
            val lineBuf = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var lineTruncated = false
            try {
                while (isActive && !stream.isClosed) {
                    val read = try {
                        input.read(buf)
                    } catch (e: IOException) {
                        val msg = e.message.orEmpty()
                        if (stream.isClosed || msg.contains("Stream closed", ignoreCase = true)) {
                            break
                        }
                        throw e
                    }
                    if (read < 0) break
                    for (i in 0 until read) {
                        val b = buf[i].toInt() and 0xFF
                        if (b == '\n'.code) {
                            val raw = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                            val line = if (lineTruncated) "$raw ... [line truncated]" else raw
                            lineBuf.reset()
                            lineTruncated = false
                            linesChannel.send(line)
                        } else if (lineBuf.size() < MAX_LINE_BYTES) {
                            lineBuf.write(b)
                        } else {
                            lineTruncated = true
                        }
                    }
                }
                if (lineBuf.size() > 0) {
                    val raw = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                    linesChannel.send(if (lineTruncated) "$raw ... [line truncated]" else raw)
                }
            } catch (_: Throwable) {
                // Closing linesChannel in finally unblocks active receivers immediately
            } finally {
                alive.set(false)
                linesChannel.close()
            }
        }
    }

    fun isAlive(): Boolean = alive.get() && !stream.isClosed

    suspend fun executeWithExitCode(
        command: String,
        timeoutMs: Long,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS
    ): ShellExecOutcome {
        val id = cmdSeq.getAndIncrement()
        val nonce = UUID.randomUUID().toString().substring(0, 6)
        val eofTag = "__ADB_EOF_${id}_${nonce}__"
        val donePrefix = "__ADB_DONE_${id}__:"

        while (linesChannel.tryReceive().getOrNull() != null) {
            // drain any stray buffered lines
        }

        val payload = buildString {
            append("sh -s <<'")
            append(eofTag)
            append("' 2>&1\n")
            append(command)
            append('\n')
            append(eofTag)
            append('\n')
            append("__rc=\$?\n")
            append("printf '\\n__ADB_DONE_''")
            append(id)
            append("__:%d\\n' \"\$__rc\"\n")
        }

        withContext(Dispatchers.IO) {
            out.write(payload.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val collected = ArrayList<String>()
        var totalChars = 0
        var truncated = false
        var shellClosedEarly = false

        val exitCode: Int? = withTimeoutOrNull(timeoutMs) {
            while (true) {
                val line = linesChannel.receiveCatching().getOrNull()
                if (line == null) {
                    shellClosedEarly = true
                    return@withTimeoutOrNull null
                }
                if (line.startsWith(donePrefix)) {
                    return@withTimeoutOrNull line.removePrefix(donePrefix).trim().toIntOrNull() ?: 0
                }
                if (line.contains("__ADB_DONE_''${id}__:")) {
                    continue
                }
                if (totalChars < maxOutputChars) {
                    collected.add(line)
                    totalChars += line.length + 1
                } else {
                    truncated = true
                }
            }
            null
        }

        while (collected.isNotEmpty() && collected.last().isEmpty()) {
            collected.removeAt(collected.size - 1)
        }
        if (truncated) {
            collected.add("... [output truncated at ${maxOutputChars / 1024} KB]")
        }
        val output = collected.joinToString("\n")

        return when {
            exitCode != null -> ShellExecOutcome.Completed(exitCode, output)
            shellClosedEarly -> ShellExecOutcome.ShellDied(output)
            else -> ShellExecOutcome.TimedOut(output)
        }
    }

    suspend fun runCommand(
        command: String,
        timeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS
    ): String {
        val id = cmdSeq.getAndIncrement()
        val doneToken = "__ADB_D_${id}__"
        val cmdLine = "$command 2>&1; echo \"\"; echo \"__ADB_D_\"\"${id}__\"\n"
        withContext(Dispatchers.IO) {
            out.write(cmdLine.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val collected = ArrayList<String>()
        val result = withTimeoutOrNull(timeoutMs) {
            while (true) {
                val line = linesChannel.receiveCatching().getOrNull()
                    ?: throw IOException("ADB shell closed while running: $command")
                val trimmed = line.trim()
                if (trimmed == doneToken) break
                if (trimmed.contains("__ADB_D_") || trimmed.contains("__ADB_R_")) continue
                if (trimmed.isNotEmpty()) collected.add(trimmed)
            }
            collected.joinToString("\n").trim()
        }
        if (result == null) {
            close()
            throw IOException("Timed out after ${timeoutMs / 1000}s waiting for: $command")
        }
        return result
    }

    suspend fun runStreamCommand(
        command: String,
        expectedSize: Long,
        openInputStream: () -> InputStream,
        stepTimeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS,
        inactivityTimeoutMs: Long = DEFAULT_STREAM_INACTIVITY_TIMEOUT_MS,
        onBytesWritten: (Int) -> Unit
    ): String {
        val id = cmdSeq.getAndIncrement()
        val readyToken = "__ADB_R_${id}__"
        val doneToken = "__ADB_D_${id}__"

        val cmdLine =
            "echo \"__ADB_R_\"\"${id}__\"; $command 2>&1; echo \"\"; echo \"__ADB_D_\"\"${id}__\"\n"
        withContext(Dispatchers.IO) {
            out.write(cmdLine.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val readySeen = withTimeoutOrNull(stepTimeoutMs) {
            while (true) {
                val line = linesChannel.receiveCatching().getOrNull()
                    ?: throw IOException("ADB shell closed before starting: $command")
                if (line.trim() == readyToken) return@withTimeoutOrNull true
            }
            false
        }
        if (readySeen != true) {
            close()
            throw IOException("Timed out waiting for shell ready before: $command")
        }

        val collected = ArrayList<String>()
        var doneSeenEarly = false
        val lastProgressAt = AtomicLong(SystemClock.elapsedRealtime())

        val watchdog: Job = ioScope.launch {
            while (isActive) {
                delay(2_000L)
                if (SystemClock.elapsedRealtime() - lastProgressAt.get() > inactivityTimeoutMs) {
                    Log.w(TAG, "Stream write watchdog triggered for: $command")
                    close()
                    break
                }
            }
        }

        try {
            val buf = ByteArray(WRITE_CHUNK_SIZE)
            var remaining = expectedSize
            openInputStream().use { input ->
                while (remaining > 0L) {
                    coroutineContext.ensureActive()

                    while (true) {
                        val polled = linesChannel.tryReceive().getOrNull() ?: break
                        val t = polled.trim()
                        if (t == doneToken) {
                            doneSeenEarly = true
                            break
                        } else if (t.isNotEmpty() && !t.contains("__ADB_D_") && !t.contains("__ADB_R_")) {
                            collected.add(t)
                        }
                    }
                    if (doneSeenEarly) {
                        throw IOException(
                            "Installer stopped early ($remaining bytes left): " +
                                collected.joinToString("\n").ifEmpty { "no output" }
                        )
                    }

                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read < 0) break
                    if (read == 0) continue

                    out.write(buf, 0, read)
                    lastProgressAt.set(SystemClock.elapsedRealtime())
                    remaining -= read
                    onBytesWritten(read)
                }
            }
            out.flush()
            lastProgressAt.set(SystemClock.elapsedRealtime())
            if (remaining > 0L) {
                throw IOException("Unexpected EOF while streaming ($remaining bytes short).")
            }
        } finally {
            watchdog.cancel()
        }

        val output = withTimeoutOrNull(stepTimeoutMs) {
            if (!doneSeenEarly) {
                while (true) {
                    val line = linesChannel.receiveCatching().getOrNull()
                        ?: throw IOException("ADB shell closed waiting for result of: $command")
                    val trimmed = line.trim()
                    if (trimmed == doneToken) break
                    if (trimmed.isNotEmpty() && !trimmed.contains("__ADB_D_") && !trimmed.contains("__ADB_R_")) {
                        collected.add(trimmed)
                    }
                }
            }
            collected.joinToString("\n").trim()
        }
        if (output == null) {
            close()
            throw IOException("Timed out waiting for completion of: $command")
        }
        return output
    }

    override fun close() {
        alive.set(false)
        runCatching { stream.close() }
        linesChannel.close()
        ioScope.cancel()
    }

    companion object {
        private const val TAG = "AdbShellSession"
        private const val WRITE_CHUNK_SIZE = 32 * 1024
        private const val MAX_LINE_BYTES = 64 * 1024
        private const val CHANNEL_LINE_CAPACITY = 512
        private const val DEFAULT_MAX_OUTPUT_CHARS = 512 * 1024
        private const val DEFAULT_STEP_TIMEOUT_MS = 30_000L
        private const val DEFAULT_STREAM_INACTIVITY_TIMEOUT_MS = 45_000L

        private val cmdSeq = AtomicInteger(0)
    }
}
EOF
echo "  [UPDATED] AdbShellSession.kt"

# 5. Update WifiNetworkHelper.kt (consolidate waitForWifi + progressive port check backoff)
cat << 'EOF' > "$JAVA_DIR/WifiNetworkHelper.kt"
package anu.autotcpip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

sealed class CurrentWifiSsidResult {
    data class Found(val ssid: String) : CurrentWifiSsidResult()
    data object NotOnWifi : CurrentWifiSsidResult()
    data object PermissionRequired : CurrentWifiSsidResult()
    data object LocationDisabled : CurrentWifiSsidResult()
    data class Unavailable(val reason: String) : CurrentWifiSsidResult()
}

object WifiNetworkHelper {

    private val WIFI_STATUS_SSID_REGEX = Regex("""Wifi is connected to "(.+)"""")

    fun isWifiConnected(context: Context): Boolean {
        return runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
    }

    suspend fun waitForWifi(context: Context, timeoutMs: Long): Boolean {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return false
        val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return true
        }

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()

                val unregistered = AtomicBoolean(false)
                lateinit var callback: ConnectivityManager.NetworkCallback
                fun unregisterOnce() {
                    if (unregistered.compareAndSet(false, true)) {
                        runCatching { cm.unregisterNetworkCallback(callback) }
                    }
                }
                callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) {
                            unregisterOnce()
                            cont.resume(true)
                        }
                    }
                }

                runCatching {
                    cm.registerNetworkCallback(request, callback)
                }.onFailure {
                    unregistered.set(true)
                    if (cont.isActive) cont.resume(false)
                }
                cont.invokeOnCancellation {
                    unregisterOnce()
                }
            }
        } ?: false
    }

    fun getLocalWifiIpv4(context: Context): String? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val network = cm.activeNetwork ?: return@runCatching null
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@runCatching null
            val linkProps = cm.getLinkProperties(network) ?: return@runCatching null
            linkProps.linkAddresses
                .map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()
    }

    suspend fun isTcpipPortOpen(
        context: Context? = null,
        port: Int = AdbConnectionManager.DEFAULT_TCPIP_PORT,
        timeoutMs: Int = 250
    ): Boolean = withContext(Dispatchers.IO) {
        if (port == AdbConnectionManager.DEFAULT_TCPIP_PORT && LocalAdbCommandRunner.isConnectedToTcpip5555()) {
            return@withContext true
        }
        val hosts = buildList {
            add("127.0.0.1")
            add("::1")
            context?.let { getLocalWifiIpv4(it) }?.let { add(it) }
        }.distinct()

        for (host in hosts) {
            val reachable = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
            if (reachable) return@withContext true
        }
        false
    }

    suspend fun waitForTcpipPortOpen(
        context: Context,
        port: Int = AdbConnectionManager.DEFAULT_TCPIP_PORT,
        timeoutMs: Long = 10_000L,
        pollIntervalMs: Long = 400L
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var stepDelay = minOf(150L, pollIntervalMs)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isTcpipPortOpen(context, port)) {
                return true
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            delay(minOf(stepDelay, remaining))
            stepDelay = minOf(pollIntervalMs, stepDelay + 100L)
        }
        return isTcpipPortOpen(context, port)
    }

    private fun cleanSsid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim().removeSurrounding("\"").trim()
        if (trimmed.isEmpty() || trimmed.equals("<unknown ssid>", ignoreCase = true)) {
            return null
        }
        return trimmed
    }

    private suspend fun readSsidViaConnectivityCallback(cm: ConnectivityManager): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return withTimeoutOrNull(2_000L) {
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()

                val unregistered = AtomicBoolean(false)
                lateinit var callback: ConnectivityManager.NetworkCallback
                fun unregisterOnce() {
                    if (unregistered.compareAndSet(false, true)) {
                        runCatching { cm.unregisterNetworkCallback(callback) }
                    }
                }
                callback = object : ConnectivityManager.NetworkCallback(
                    FLAG_INCLUDE_LOCATION_INFO
                ) {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        val wifiInfo = networkCapabilities.transportInfo as? WifiInfo
                        val ssid = cleanSsid(wifiInfo?.ssid)
                        if (cont.isActive) {
                            unregisterOnce()
                            cont.resume(ssid)
                        }
                    }
                }

                runCatching {
                    cm.registerNetworkCallback(request, callback)
                }.onFailure {
                    unregistered.set(true)
                    if (cont.isActive) cont.resume(null)
                }

                cont.invokeOnCancellation {
                    unregisterOnce()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readSsidViaWifiManager(context: Context): String? {
        return runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            cleanSsid(wm?.connectionInfo?.ssid)
        }.getOrNull()
    }

    private suspend fun readSsidViaLocalAdb5555(context: Context): String? =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!isTcpipPortOpen(appContext, AdbConnectionManager.DEFAULT_TCPIP_PORT)) return@withContext null
            val res = LocalAdbCommandRunner.runShellCommand(
                context = appContext,
                command = "cmd wifi status",
                timeoutMs = 8_000L,
                source = "WiFi"
            )
            if (!res.success) return@withContext null
            val match = WIFI_STATUS_SSID_REGEX.find(res.output)
            cleanSsid(match?.groupValues?.getOrNull(1))
        }

    suspend fun getCurrentWifiSsid(context: Context): CurrentWifiSsidResult =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val cm = appContext.getSystemService(ConnectivityManager::class.java)
            val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                return@withContext CurrentWifiSsidResult.NotOnWifi
            }

            val hasFineLocation = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (hasFineLocation) {
                val fromCallback = readSsidViaConnectivityCallback(cm)
                if (fromCallback != null) {
                    return@withContext CurrentWifiSsidResult.Found(fromCallback)
                }
                val fromWifiManager = readSsidViaWifiManager(appContext)
                if (fromWifiManager != null) {
                    return@withContext CurrentWifiSsidResult.Found(fromWifiManager)
                }
            }

            val fromAdb = readSsidViaLocalAdb5555(appContext)
            if (fromAdb != null) {
                return@withContext CurrentWifiSsidResult.Found(fromAdb)
            }

            if (!hasFineLocation) {
                return@withContext CurrentWifiSsidResult.PermissionRequired
            }

            val lm = appContext.getSystemService(LocationManager::class.java)
            if (lm != null && !lm.isLocationEnabled) {
                return@withContext CurrentWifiSsidResult.LocationDisabled
            }

            CurrentWifiSsidResult.Unavailable("Android returned <unknown ssid>. Enter SSID manually.")
        }
}
EOF
echo "  [UPDATED] WifiNetworkHelper.kt"

# 6. Update AdbConnectionManager.kt (unified a11y writer, timeout-guarded exec, instant sendTcpipSafely)
cat << 'EOF' > "$JAVA_DIR/AdbConnectionManager.kt"
package anu.autotcpip

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.atomic.AtomicReference

data class PostPairingResult(
    val connected: Boolean,
    val writeSecureGranted: Boolean,
    val timeoutDisabled: Boolean,
    val detail: String
)

sealed class LocalAdbEndpoint {
    data class Tcp(val host: String, val port: Int) : LocalAdbEndpoint()
    data object AutoMdns : LocalAdbEndpoint()

    fun describe(): String = when (this) {
        is Tcp -> "$host:$port"
        AutoMdns -> "Wireless ADB (mDNS)"
    }
}

class AdbConnectionManager private constructor(context: Context) : AbsAdbConnectionManager() {

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)

        val keyFile = File(context.filesDir, KEY_FILE_NAME)
        val certFile = File(context.filesDir, CERT_FILE_NAME)

        if (keyFile.exists() && certFile.exists()) {
            val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
            privateKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
            certificate = certFile.inputStream().use { input ->
                CertificateFactory.getInstance("X.509").generateCertificate(input)
            }
        } else {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048, SecureRandom())
            }.generateKeyPair()

            privateKey = keyPair.private
            certificate = generateSelfSignedCert(keyPair.public, keyPair.private)

            keyFile.writeBytes(privateKey.encoded)
            certFile.writeBytes(certificate.encoded)
        }
    }

    private fun generateSelfSignedCert(publicKey: PublicKey, privateKey: PrivateKey): Certificate {
        return SelfSignedX509Generator.generate(
            keyPair = KeyPair(publicKey, privateKey),
            commonName = "AutoTcpipApp"
        )
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "AutoTcpipApp"

    companion object {
        private const val TAG = "AdbConnectionManager"

        const val API_ANDROID_17 = 37
        const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

        const val KEY_FILE_NAME = "adb_private.key"
        const val CERT_FILE_NAME = "adb_cert.der"
        const val DEFAULT_TCPIP_PORT = 5555

        private val ioWatchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        internal val accessibilitySettingsLock = Any()

        @Volatile
        private var instance: AbsAdbConnectionManager? = null

        fun getInstance(context: Context): AbsAdbConnectionManager {
            return instance ?: synchronized(this) {
                instance ?: AdbConnectionManager(context.applicationContext).also { instance = it }
            }
        }

        fun hasSavedKeys(context: Context): Boolean {
            return File(context.filesDir, KEY_FILE_NAME).exists() &&
                File(context.filesDir, CERT_FILE_NAME).exists()
        }

        fun readStreamText(stream: AdbStream): String {
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val input = stream.openInputStream()
            while (true) {
                val read = try {
                    input.read(buf)
                } catch (e: IOException) {
                    val msg = e.message.orEmpty()
                    if (stream.isClosed || msg.contains("Stream closed", ignoreCase = true)) {
                        break
                    }
                    throw e
                }
                if (read < 0) break
                if (read > 0) {
                    baos.write(buf, 0, read)
                }
            }
            return baos.toString(Charsets.UTF_8.name()).trim()
        }

        fun hasLocalNetworkPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < API_ANDROID_17) return true
            return ContextCompat.checkSelfPermission(
                context,
                PERMISSION_ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasWriteSecureSettings(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun isAdbTimeoutDisabled(context: Context): Boolean {
            return runCatching {
                Settings.Global.getLong(context.contentResolver, "adb_allowed_connection_time", -1L) == 0L
            }.getOrDefault(false)
        }

        fun isAdbEnabled(context: Context): Boolean {
            return runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
            }.getOrDefault(false)
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val enabledFlag = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }.getOrDefault(0)
            if (enabledFlag != 1) return false

            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()

            val component = ComponentName(context, WirelessAdbAccessibilityService::class.java)
            val full = component.flattenToString()
            val short = component.flattenToShortString()

            return enabledServices.split(':')
                .map { it.trim() }
                .any { it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true) }
        }

        private fun readOtherAccessibilityServices(appContext: Context, full: String, short: String): MutableList<String> {
            val current = Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return current.split(':')
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() &&
                        !it.equals(full, ignoreCase = true) &&
                        !it.equals(short, ignoreCase = true)
                }
                .toMutableList()
        }

        fun setAccessibilityServiceEnabledViaSecureSettings(
            context: Context,
            enable: Boolean
        ): Boolean {
            val appContext = context.applicationContext
            if (!hasWriteSecureSettings(appContext)) return false

            return synchronized(accessibilitySettingsLock) {
                runCatching {
                    val component = ComponentName(appContext, WirelessAdbAccessibilityService::class.java)
                    val full = component.flattenToString()
                    val short = component.flattenToShortString()
                    val services = readOtherAccessibilityServices(appContext, full, short)

                    if (enable) {
                        services.add(full)
                    }

                    Settings.Secure.putString(
                        appContext.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        services.joinToString(":")
                    )
                    if (enable) {
                        Settings.Secure.putInt(
                            appContext.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            1
                        )
                    } else if (services.isEmpty()) {
                        Settings.Secure.putInt(
                            appContext.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            0
                        )
                    }
                    true
                }.onFailure { err ->
                    Log.w(TAG, "Failed updating accessibility service setting: ${err.message}")
                }.getOrDefault(false)
            }
        }

        suspend fun setAccessibilityServiceEnabledWithBounce(
            context: Context,
            enable: Boolean,
            bounceIfAlreadyListed: Boolean = false
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!hasWriteSecureSettings(appContext)) return@withContext false

            if (enable && bounceIfAlreadyListed) {
                synchronized(accessibilitySettingsLock) {
                    runCatching {
                        val component = ComponentName(appContext, WirelessAdbAccessibilityService::class.java)
                        val others = readOtherAccessibilityServices(
                            appContext,
                            component.flattenToString(),
                            component.flattenToShortString()
                        )
                        Settings.Secure.putString(
                            appContext.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            others.joinToString(":")
                        )
                    }
                }
                delay(400L)
            }
            setAccessibilityServiceEnabledViaSecureSettings(appContext, enable)
        }

        private suspend fun execOverConnectedManagerWithTimeout(
            manager: AbsAdbConnectionManager,
            command: String,
            timeoutMs: Long = 3_500L
        ): String? {
            val stream = openStreamWithTimeout(manager, "exec:$command", timeoutMs) ?: return null
            val readJob = ioWatchdogScope.async {
                runCatching { stream.use { readStreamText(it) } }.getOrNull()
            }
            return try {
                val res = withTimeoutOrNull(timeoutMs) { readJob.await() }
                if (res == null) {
                    runCatching { stream.close() }
                    readJob.cancel()
                }
                res
            } catch (e: CancellationException) {
                runCatching { stream.close() }
                readJob.cancel()
                throw e
            }
        }

        suspend fun ensureAdbEnabled(
            context: Context,
            connectedManager: AbsAdbConnectionManager? = null,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (isAdbEnabled(appContext)) {
                return@withContext true
            }

            if (hasWriteSecureSettings(appContext)) {
                runCatching {
                    Settings.Global.putInt(
                        appContext.contentResolver,
                        Settings.Global.ADB_ENABLED,
                        1
                    )
                }.onFailure { err ->
                    Log.w(TAG, "Failed writing Settings.Global.ADB_ENABLED=1: ${err.message}")
                }
                if (isAdbEnabled(appContext)) {
                    if (notifyGuardExternalReenable) {
                        DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
                    }
                    Log.i(TAG, "Enabled adb_enabled=1 via WRITE_SECURE_SETTINGS.")
                    return@withContext true
                }
            }

            if (connectedManager != null && connectedManager.isConnected()) {
                execOverConnectedManagerWithTimeout(connectedManager, "settings put global adb_enabled 1")
                if (isAdbEnabled(appContext)) {
                    if (notifyGuardExternalReenable) {
                        DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
                    }
                    Log.i(TAG, "Enabled adb_enabled=1 over connected ADB.")
                    return@withContext true
                }
            }

            if (connectedManager == null && WifiNetworkHelper.isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) {
                runLocalTcpipExec(appContext, "settings put global adb_enabled 1")
            }

            val enabledNow = isAdbEnabled(appContext)
            if (enabledNow && notifyGuardExternalReenable) {
                DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
            }
            enabledNow
        }

        suspend fun tryReopenTcpipViaUsbDebugging(
            context: Context,
            port: Int = DEFAULT_TCPIP_PORT,
            waitTimeoutMs: Long = 3_500L,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (WifiNetworkHelper.isTcpipPortOpen(appContext, port)) return@withContext true
            if (isAdbEnabled(appContext)) return@withContext false
            if (!hasWriteSecureSettings(appContext)) return@withContext false

            runCatching {
                Settings.Global.putLong(
                    appContext.contentResolver,
                    "adb_allowed_connection_time",
                    0L
                )
                Settings.Global.putInt(
                    appContext.contentResolver,
                    Settings.Global.ADB_ENABLED,
                    1
                )
            }.onFailure { err ->
                Log.w(TAG, "Failed enabling USB debugging for offline tcpip:$port reopen: ${err.message}")
            }

            if (!isAdbEnabled(appContext)) return@withContext false
            if (notifyGuardExternalReenable) {
                DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
            }
            WifiNetworkHelper.waitForTcpipPortOpen(
                context = appContext,
                port = port,
                timeoutMs = waitTimeoutMs,
                pollIntervalMs = 200L
            )
        }

        fun restoreUsbDebuggingOffAfterTemporaryEnable(context: Context): Boolean {
            val appContext = context.applicationContext
            if (!hasWriteSecureSettings(appContext)) return !isAdbEnabled(appContext)

            runCatching {
                if (isAdbEnabled(appContext)) {
                    Settings.Global.putInt(
                        appContext.contentResolver,
                        Settings.Global.ADB_ENABLED,
                        0
                    )
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed restoring USB debugging back off: ${err.message}")
            }
            return !isAdbEnabled(appContext)
        }

        suspend fun disableWirelessDebuggingAfterTcpipIfEnabled(
            context: Context,
            connectedManager: AbsAdbConnectionManager? = null
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!AppPrefs.isAutoDisableWirelessAfterTcpipEnabled(appContext)) return@withContext false
            if (AppPrefs.isAutoPairingActive(appContext)) return@withContext false
            if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) return@withContext false

            if (hasWriteSecureSettings(appContext)) {
                runCatching {
                    Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 0)
                }.onFailure { err ->
                    Log.w(TAG, "Failed disabling adb_wifi_enabled via WRITE_SECURE_SETTINGS: ${err.message}")
                }
                if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        "TcpipWorker",
                        "adb_wifi_enabled=0",
                        "Turned off Wireless debugging after TCP port $DEFAULT_TCPIP_PORT opened.",
                        exitCode = 0
                    )
                    return@withContext true
                }
            }

            if (connectedManager != null && connectedManager.isConnected()) {
                execOverConnectedManagerWithTimeout(connectedManager, "settings put global adb_wifi_enabled 0")
                if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        "TcpipWorker",
                        "adb_wifi_enabled=0",
                        "Turned off Wireless debugging over local ADB after TCP port $DEFAULT_TCPIP_PORT opened.",
                        exitCode = 0
                    )
                    return@withContext true
                }
            }

            if (connectedManager == null && WifiNetworkHelper.isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) {
                runLocalTcpipExec(appContext, "settings put global adb_wifi_enabled 0")
                if (!DebuggingGuardManager.isWirelessDebuggingEnabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        "TcpipWorker",
                        "adb_wifi_enabled=0",
                        "Turned off Wireless debugging over local ADB after TCP port $DEFAULT_TCPIP_PORT opened.",
                        exitCode = 0
                    )
                    return@withContext true
                }
            }

            false
        }

        suspend fun sendTcpipSafely(
            context: Context,
            manager: AbsAdbConnectionManager,
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Long = 3_500L
        ): String {
            val appContext = context.applicationContext
            val streamRef = AtomicReference<AdbStream?>(null)
            val sendDone = CompletableDeferred<String>()
            val sendJob = ioWatchdogScope.launch {
                val result = runCatching {
                    val stream = manager.openStream("tcpip:$port")
                    streamRef.set(stream)
                    stream.use { s -> readStreamText(s) }
                }.getOrDefault("")
                sendDone.complete(result)
            }

            return try {
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (SystemClock.elapsedRealtime() < deadline) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    val finished = withTimeoutOrNull(minOf(250L, remaining)) { sendDone.await() }
                    if (finished != null) return finished
                    if (WifiNetworkHelper.isTcpipPortOpen(appContext, port, timeoutMs = 200)) break
                }

                if (!sendDone.isCompleted) {
                    runCatching { streamRef.get()?.close() }
                    runCatching { manager.disconnect() }
                    sendJob.cancel()
                    ""
                } else {
                    sendDone.await()
                }
            } catch (e: CancellationException) {
                runCatching { streamRef.get()?.close() }
                runCatching { manager.disconnect() }
                sendJob.cancel()
                throw e
            }
        }

        private suspend fun runLocalTcpipExec(appContext: Context, command: String) {
            LocalAdbCommandRunner.withExclusiveAdbAccess(appContext) {
                val manager = getInstance(appContext)
                try {
                    val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", DEFAULT_TCPIP_PORT)
                    if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs = 4_000L, mdnsDiscoveryTimeoutMs = 4_000L)) {
                        execOverConnectedManagerWithTimeout(manager, command, timeoutMs = 3_000L)
                    }
                } finally {
                    runCatching { manager.disconnect() }
                }
            }
        }

        suspend fun connectToEndpoint(
            context: Context,
            manager: AbsAdbConnectionManager,
            endpoint: LocalAdbEndpoint,
            connectTimeoutMs: Long = 10_000L,
            mdnsDiscoveryTimeoutMs: Long = 9_000L
        ): Boolean {
            runCatching { manager.disconnect() }
            val connectJob = ioWatchdogScope.async {
                when (endpoint) {
                    is LocalAdbEndpoint.Tcp -> {
                        runCatching { manager.connect(endpoint.host, endpoint.port) }.getOrDefault(false) ||
                            manager.isConnected()
                    }
                    LocalAdbEndpoint.AutoMdns -> {
                        runCatching { manager.autoConnect(context.applicationContext, mdnsDiscoveryTimeoutMs) }
                            .getOrDefault(false) || manager.isConnected()
                    }
                }
            }
            return try {
                val ok = withTimeoutOrNull(connectTimeoutMs) { connectJob.await() }
                if (ok == true) {
                    true
                } else {
                    runCatching { manager.disconnect() }
                    connectJob.cancel()
                    false
                }
            } catch (e: CancellationException) {
                runCatching { manager.disconnect() }
                connectJob.cancel()
                throw e
            }
        }

        suspend fun openStreamWithTimeout(
            manager: AbsAdbConnectionManager,
            service: String,
            timeoutMs: Long
        ): AdbStream? {
            val lock = Any()
            var callerAbandoned = false
            var openedStream: AdbStream? = null

            val openJob = ioWatchdogScope.async {
                val stream = runCatching { manager.openStream(service) }.getOrNull() ?: return@async null
                val shouldClose = synchronized(lock) {
                    if (callerAbandoned) {
                        true
                    } else {
                        openedStream = stream
                        false
                    }
                }
                if (shouldClose) {
                    runCatching { stream.close() }
                    null
                } else {
                    stream
                }
            }

            fun abandonAndCleanup() {
                val toClose = synchronized(lock) {
                    callerAbandoned = true
                    openedStream.also { openedStream = null }
                }
                if (toClose != null) {
                    runCatching { toClose.close() }
                }
                runCatching { manager.disconnect() }
                openJob.cancel()
            }

            return try {
                val stream = withTimeoutOrNull(timeoutMs) { openJob.await() }
                if (stream != null) {
                    synchronized(lock) { openedStream = null }
                    stream
                } else {
                    abandonAndCleanup()
                    null
                }
            } catch (e: CancellationException) {
                abandonAndCleanup()
                throw e
            }
        }

        suspend fun connectLocalAdb(
            context: Context,
            manager: AbsAdbConnectionManager,
            connectTimeoutMs: Long = 10_000L,
            mdnsTimeoutMs: Long = 9_000L,
            wifiEnableDelayMs: Long = 800L,
            tcpipWaitTimeoutMs: Long = 6_000L,
            notifyGuardExternalReenable: Boolean = true,
            onStep: ((String) -> Unit)? = null
        ): LocalAdbEndpoint? {
            val appContext = context.applicationContext
            var portOpen = WifiNetworkHelper.isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)
            if (!portOpen && !isAdbEnabled(appContext) && hasWriteSecureSettings(appContext)) {
                onStep?.invoke("Port 5555 is closed and USB debugging is off; enabling USB debugging to reopen port 5555 offline...")
                portOpen = tryReopenTcpipViaUsbDebugging(
                    context = appContext,
                    port = DEFAULT_TCPIP_PORT,
                    notifyGuardExternalReenable = notifyGuardExternalReenable
                )
            }

            if (portOpen) {
                onStep?.invoke("Port 5555 is open; connecting to 127.0.0.1:$DEFAULT_TCPIP_PORT...")
                val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", DEFAULT_TCPIP_PORT)
                if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs, mdnsTimeoutMs)) {
                    ensureAdbEnabled(
                        context = appContext,
                        connectedManager = manager,
                        notifyGuardExternalReenable = notifyGuardExternalReenable
                    )
                    disableWirelessDebuggingAfterTcpipIfEnabled(appContext, manager)
                    return tcp
                }
                onStep?.invoke("TCP $DEFAULT_TCPIP_PORT probe open, but ADB handshake failed; checking Wireless ADB fallback.")
            }

            if (!AppPrefs.isPaired(appContext)) {
                onStep?.invoke("Port 5555 is closed and Wireless ADB is not paired.")
                return null
            }
            if (!WifiNetworkHelper.isWifiConnected(appContext)) {
                onStep?.invoke("Port 5555 is closed and Wi-Fi is disconnected; Wireless ADB unavailable.")
                return null
            }
            if (!hasLocalNetworkPermission(appContext)) {
                onStep?.invoke("Port 5555 is closed and Local Network permission is not granted.")
                return null
            }

            if (hasWriteSecureSettings(appContext)) {
                val wirelessOn = runCatching {
                    Settings.Global.getInt(appContext.contentResolver, "adb_wifi_enabled", 0) == 1
                }.getOrDefault(false)
                if (!wirelessOn) {
                    onStep?.invoke("Port 5555 is closed; enabling Wireless Debugging...")
                    runCatching {
                        Settings.Global.putLong(appContext.contentResolver, "adb_allowed_connection_time", 0L)
                        Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 1)
                    }
                    delay(wifiEnableDelayMs)
                }
            }

            onStep?.invoke("Connecting to Wireless Debugging via mDNS...")
            if (!connectToEndpoint(appContext, manager, LocalAdbEndpoint.AutoMdns, connectTimeoutMs, mdnsTimeoutMs)) {
                return null
            }

            onStep?.invoke("Connected via Wireless Debugging. Opening TCP port $DEFAULT_TCPIP_PORT...")
            sendTcpipSafely(appContext, manager, DEFAULT_TCPIP_PORT, 3_500L)
            runCatching { manager.disconnect() }

            if (WifiNetworkHelper.waitForTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT, tcpipWaitTimeoutMs)) {
                val tcp = LocalAdbEndpoint.Tcp("127.0.0.1", DEFAULT_TCPIP_PORT)
                if (connectToEndpoint(appContext, manager, tcp, connectTimeoutMs, mdnsTimeoutMs)) {
                    ensureAdbEnabled(
                        context = appContext,
                        connectedManager = manager,
                        notifyGuardExternalReenable = notifyGuardExternalReenable
                    )
                    disableWirelessDebuggingAfterTcpipIfEnabled(appContext, manager)
                    onStep?.invoke("Connected to 127.0.0.1:$DEFAULT_TCPIP_PORT (adb_enabled verified).")
                    return tcp
                }
            }

            return if (connectToEndpoint(appContext, manager, LocalAdbEndpoint.AutoMdns, connectTimeoutMs, mdnsTimeoutMs)) {
                LocalAdbEndpoint.AutoMdns
            } else {
                null
            }
        }

        fun applySelfPermissionsOverConnectedAdb(
            context: Context,
            manager: AbsAdbConnectionManager
        ) {
            val appContext = context.applicationContext
            val commands = buildList {
                add("pm grant ${appContext.packageName} android.permission.WRITE_SECURE_SETTINGS")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add("pm grant ${appContext.packageName} android.permission.POST_NOTIFICATIONS")
                }
                if (Build.VERSION.SDK_INT >= API_ANDROID_17) {
                    add("pm grant ${appContext.packageName} $PERMISSION_ACCESS_LOCAL_NETWORK")
                }
                add("settings put global adb_allowed_connection_time 0")
            }

            for (cmd in commands) {
                runCatching {
                    manager.openStream("exec:$cmd").use { stream ->
                        val output = readStreamText(stream)
                        AdbLogStore.logDebug(appContext, "Pairing", cmd, output.ifEmpty { "OK" }, exitCode = 0)
                        if (output.isNotEmpty()) {
                            Log.d(TAG, "Command [$cmd] output: $output")
                        }
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Command [$cmd] failed: ${err.message}")
                    AdbLogStore.logError(appContext, "Pairing", cmd, err.message ?: err.javaClass.simpleName)
                }
            }

            if (hasWriteSecureSettings(appContext)) {
                runCatching {
                    Settings.Global.putLong(
                        appContext.contentResolver,
                        "adb_allowed_connection_time",
                        0L
                    )
                }
            }
        }

        suspend fun applyPostPairingSetup(context: Context): PostPairingResult {
            val appContext = context.applicationContext
            return LocalAdbCommandRunner.withExclusiveAdbAccess(appContext) {
                val manager = getInstance(appContext)
                var connected = false

                for (attempt in 1..3) {
                    delay(if (attempt == 1) 800L else 1_500L)
                    connected = connectToEndpoint(
                        context = appContext,
                        manager = manager,
                        endpoint = LocalAdbEndpoint.AutoMdns,
                        connectTimeoutMs = 11_000L,
                        mdnsDiscoveryTimeoutMs = 10_000L
                    )
                    if (connected) break
                }

                if (!connected) {
                    return@withExclusiveAdbAccess PostPairingResult(
                        connected = false,
                        writeSecureGranted = hasWriteSecureSettings(appContext),
                        timeoutDisabled = isAdbTimeoutDisabled(appContext),
                        detail = "Paired, but auto-connect failed. Keep Wireless Debugging ON and tap Test tcpip 5555."
                    ).also { AdbLogStore.logError(appContext, "Pairing", "applyPostPairingSetup", it.detail) }
                }

                try {
                    applySelfPermissionsOverConnectedAdb(appContext, manager)

                    val granted = hasWriteSecureSettings(appContext)
                    val timeoutDisabled = isAdbTimeoutDisabled(appContext)

                    val detail = buildString {
                        append("Paired.")
                        append(if (granted) " Self permissions granted." else " WRITE_SECURE_SETTINGS pending.")
                        append(if (timeoutDisabled) " adb_allowed_connection_time=0." else " Timeout setting pending.")
                    }

                    AdbLogStore.logInfo(appContext, "Pairing", "applyPostPairingSetup", detail, exitCode = 0)
                    PostPairingResult(
                        connected = true,
                        writeSecureGranted = granted,
                        timeoutDisabled = timeoutDisabled,
                        detail = detail
                    )
                } finally {
                    runCatching { manager.disconnect() }
                }
            }
        }
    }
}
EOF
echo "  [UPDATED] AdbConnectionManager.kt"

# 7. Update DebuggingGuardManager.kt (pure event-driven, dynamic observers, zero periodic wakeups, unified a11y writer, synchronized jobs)
cat << 'EOF' > "$JAVA_DIR/DebuggingGuardManager.kt"
package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class ToggleActionResult(
    val success: Boolean,
    val message: String
)

enum class AccessibilitySyncStatus {
    RUNNING,
    ENABLED_AUTOMATICALLY,
    DISABLED_NOT_NEEDED,
    IDLE_OFF,
    NEEDS_PERMISSION_OR_MANUAL,
    NOT_BOUND
}

object DebuggingGuardManager {

    private const val TAG = "DebuggingGuardManager"
    private const val LOG_SOURCE = "DebugGuard"
    private const val PREFS_NAME = "debugging_guard_prefs"

    private const val KEY_AUTO_DISABLE_AUTH_TIMEOUT = "auto_disable_adb_auth_timeout"
    private const val KEY_DISABLE_USB_DEBUG_SELECTED_APPS = "disable_usb_debug_selected_apps"
    private const val KEY_USB_DEBUG_GUARD_PACKAGES = "usb_debug_guard_packages"
    private const val KEY_REENABLE_USB_DEBUG_ON_BACKGROUND = "reenable_usb_debug_on_app_background"
    private const val KEY_REENABLE_USB_DEBUG_SCREEN_OFF = "reenable_usb_debug_screen_off"
    private const val KEY_USB_DEBUG_DISABLED_BY_GUARD = "usb_debug_disabled_by_guard"
    private const val KEY_AUTO_MANAGE_ACCESSIBILITY = "auto_manage_accessibility_service"

    private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val SETTING_ADB_AUTH_TIMEOUT = "adb_allowed_connection_time"

    private const val ACCESSIBILITY_CHANNEL_ID = "adb_a11y_monitor_channel"
    private const val ACCESSIBILITY_NOTIFICATION_ID = 3901
    private const val REQ_OPEN_ACCESSIBILITY_SETTINGS = 3902
    private const val REQ_ENABLE_ACCESSIBILITY_NOW = 3903
    private const val LEGACY_WATCHDOG_WORK_NAME = "accessibility_service_monitor_periodic"

    private const val AUTO_RESTORE_COOLDOWN_MS = 45_000L
    private const val AUTH_TIMEOUT_DEBOUNCE_MS = 500L
    private const val BACKGROUND_REENABLE_DEBOUNCE_MS = 700L
    private const val GUARD_DISABLE_COOLDOWN_MS = 1_500L
    private const val BROADCAST_SYNC_TIMEOUT_MS = 8_000L

    private val AUTH_TIMEOUT_SETTING_KEYS = setOf(
        SETTING_ADB_AUTH_TIMEOUT,
        Settings.Global.ADB_ENABLED,
        SETTING_ADB_WIFI_ENABLED,
        Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
    )

    private val ACCESSIBILITY_SETTING_KEYS = setOf(
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        Settings.Secure.ACCESSIBILITY_ENABLED
    )

    private val TRANSIENT_OVERLAY_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.gms",
        "com.google.android.ext.services",
        "com.android.intentresolver",
        "com.samsung.android.biometrics.app.setting",
        "com.miui.securitycenter"
    )

    private val TRANSIENT_CLASS_PREFIXES = arrayOf(
        "android.widget.",
        "android.view.",
        "android.inputmethodservice."
    )

    private val TRANSIENT_CLASS_KEYWORDS = arrayOf(
        "toast",
        "popupwindow",
        "softinputwindow",
        "inputmethod",
        "autofill"
    )

    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val observerLock = Any()
    private val jobLock = Any()
    private val legacyWatchdogCancelled = AtomicBoolean(false)
    private val tcpipPromptAssistActive = AtomicBoolean(false)
    private val debugToggleMutex = Mutex()
    private val authTimeoutMutex = Mutex()
    private val accessibilitySyncMutex = Mutex()
    private val accessibilityConnectedFlow = MutableStateFlow(false)

    private var registeredObserver: ContentObserver? = null
    private var registeredScreenReceiver: BroadcastReceiver? = null

    @Volatile
    private var accessibilityServiceRef: WeakReference<AccessibilityService>? = null

    @Volatile
    private var cachedGuardPackages: Set<String>? = null

    @Volatile
    private var cachedUsbDebugDisabledByGuard: Boolean? = null

    @Volatile
    private var cachedDefaultImePackage: String? = null

    @Volatile
    private var lastAutoRestoreAttemptMs: Long = 0L

    @Volatile
    private var lastGuardedTriggerPkg: String? = null

    @Volatile
    private var lastGuardedTriggerMs: Long = 0L

    @Volatile
    private var activeGuardedPackage: String? = null

    @Volatile
    private var lastGuardedBeforeScreenOff: String? = null

    private var pendingAccessibilitySyncJob: Job? = null
    private var pendingAuthTimeoutJob: Job? = null
    private var pendingBackgroundReenableJob: Job? = null
    private var pendingScreenOffReenableJob: Job? = null
    private var pendingUnlockGuardJob: Job? = null
    private var pendingGuardDisableJob: Job? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun resetGuardTriggerCooldown() {
        lastGuardedTriggerPkg = null
        lastGuardedTriggerMs = 0L
    }

    private fun anyGuardFeatureEnabled(appContext: Context): Boolean {
        return isAutoDisableAuthTimeoutEnabled(appContext) ||
            isDisableUsbDebugForSelectedAppsEnabled(appContext) ||
            isAutoManageAccessibilityEnabled(appContext) ||
            isReenableUsbDebugOnAppBackgroundEnabled(appContext) ||
            isReenableUsbDebugOnScreenOffEnabled(appContext)
    }

    fun needsBootOrUpdateSync(context: Context): Boolean {
        val appContext = context.applicationContext
        return isAutoDisableAuthTimeoutEnabled(appContext) ||
            isAutoManageAccessibilityEnabled(appContext)
    }

    suspend fun awaitAccessibilityConnected(timeoutMs: Long): Boolean {
        if (WirelessAdbAccessibilityService.isConnected) {
            accessibilityConnectedFlow.value = true
            return true
        }
        return withTimeoutOrNull(timeoutMs) {
            accessibilityConnectedFlow.first { it }
        } == true || WirelessAdbAccessibilityService.isConnected
    }

    // --- Preferences ---

    fun isAutoDisableAuthTimeoutEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, false)

    fun setAutoDisableAuthTimeoutEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit().putBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, enabled).apply()
        ensureStarted(appContext)
        if (enabled) {
            scheduleDebouncedAuthTimeoutCheck(appContext, "option-enabled", delayMs = 0L)
        }
    }

    fun isDisableUsbDebugForSelectedAppsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, false)

    fun setDisableUsbDebugForSelectedAppsEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        val editor = prefs(appContext).edit()
            .putBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, enabled)

        if (enabled) {
            editor.putBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, true)
            editor.apply()
            ensureStarted(appContext)
            WirelessAdbAccessibilityService.refreshConfiguration()
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "usb-guard-enabled", bypassCooldown = true)
            }
        } else {
            activeGuardedPackage = null
            lastGuardedBeforeScreenOff = null
            resetGuardTriggerCooldown()
            synchronized(jobLock) {
                pendingGuardDisableJob?.cancel()
                pendingBackgroundReenableJob?.cancel()
                pendingScreenOffReenableJob?.cancel()
                pendingUnlockGuardJob?.cancel()
            }
            cachedUsbDebugDisabledByGuard = false
            editor.putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)
            editor.apply()
            WirelessAdbAccessibilityService.refreshConfiguration()
            ensureStarted(appContext)
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "usb-guard-disabled", bypassCooldown = true)
            }
        }
    }

    fun getUsbDebugGuardPackages(context: Context): Set<String> {
        cachedGuardPackages?.let { return it }
        val raw = prefs(context).getStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, emptySet())
        val parsed = raw?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        cachedGuardPackages = parsed
        return parsed
    }

    fun setUsbDebugGuardPackages(context: Context, packages: Set<String>) {
        val appContext = context.applicationContext
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        cachedGuardPackages = cleaned
        prefs(appContext).edit().putStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, cleaned).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
        if (isAutoManageAccessibilityEnabled(appContext)) {
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "guard-packages-updated", bypassCooldown = true)
            }
        }
    }

    fun isReenableUsbDebugOnAppBackgroundEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_ON_BACKGROUND, false)

    fun setReenableUsbDebugOnAppBackgroundEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit().putBoolean(KEY_REENABLE_USB_DEBUG_ON_BACKGROUND, enabled).apply()
        ensureStarted(appContext)
    }

    fun isReenableUsbDebugOnScreenOffEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, false)

    fun setReenableUsbDebugOnScreenOffEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit().putBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, enabled).apply()
        ensureStarted(appContext)
    }

    fun isUsbDebugDisabledByGuard(context: Context): Boolean {
        cachedUsbDebugDisabledByGuard?.let { return it }
        val stored = prefs(context).getBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)
        cachedUsbDebugDisabledByGuard = stored
        return stored
    }

    private fun setUsbDebugDisabledByGuard(context: Context, value: Boolean) {
        cachedUsbDebugDisabledByGuard = value
        prefs(context).edit().putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, value).apply()
    }

    internal fun onUsbDebuggingReenabledExternally(context: Context) {
        resetGuardTriggerCooldown()
        setUsbDebugDisabledByGuard(context.applicationContext, false)
    }

    fun getActiveGuardedForegroundPackage(context: Context): String? {
        val appContext = context.applicationContext
        if (!isDisableUsbDebugForSelectedAppsEnabled(appContext)) return null
        val guarded = getUsbDebugGuardPackages(appContext)
        if (guarded.isEmpty()) return null

        val liveRootPkg = currentForegroundPackageFromService()
        if (!liveRootPkg.isNullOrEmpty()) {
            if (liveRootPkg in guarded && liveRootPkg != appContext.packageName) {
                activeGuardedPackage = liveRootPkg
                return liveRootPkg
            }
            if (!isTransientPackage(liveRootPkg)) {
                return null
            }
        }

        val tracked = activeGuardedPackage
        return if (!tracked.isNullOrEmpty() && tracked in guarded && tracked != appContext.packageName) {
            tracked
        } else {
            null
        }
    }

    fun isAutoManageAccessibilityEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, false)

    fun setAutoManageAccessibilityEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit()
            .putBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, enabled)
            .apply()
        ensureStarted(appContext)
        if (!enabled) {
            cancelAccessibilityAlertNotification(appContext)
        } else {
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "auto-manage-enabled", bypassCooldown = true)
            }
        }
    }

    suspend fun setTcpipPromptAssistActive(context: Context, active: Boolean) {
        val appContext = context.applicationContext
        val changed = tcpipPromptAssistActive.compareAndSet(!active, active)
        if (!changed) return
        if (isAutoManageAccessibilityEnabled(appContext)) {
            syncAccessibilityServiceState(
                context = appContext,
                reason = if (active) "tcpip-prompt-assist-start" else "tcpip-prompt-assist-end",
                bypassCooldown = true
            )
        }
    }

    fun syncAccessibilityServiceStateAsync(context: Context, reason: String) {
        val appContext = context.applicationContext
        if (!isAutoManageAccessibilityEnabled(appContext)) return
        guardScope.launch {
            syncAccessibilityServiceState(appContext, reason, bypassCooldown = true)
        }
    }

    fun runBroadcastSync(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult,
        reason: String
    ) {
        val appContext = context.applicationContext
        guardScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_SYNC_TIMEOUT_MS) {
                    syncAccessibilityServiceState(
                        context = appContext,
                        reason = reason,
                        bypassCooldown = true
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    fun isAccessibilityServiceNeeded(context: Context): Boolean {
        val appContext = context.applicationContext
        val guardActive = isDisableUsbDebugForSelectedAppsEnabled(appContext) &&
            getUsbDebugGuardPackages(appContext).isNotEmpty()
        return guardActive ||
            AppPrefs.isAutoPairingActive(appContext) ||
            tcpipPromptAssistActive.get()
    }

    // --- Live System Settings State ---

    fun isDeveloperOptionsEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0
        ) == 1
    }.getOrDefault(false)

    fun isUsbDebuggingEnabled(context: Context): Boolean =
        AdbConnectionManager.isAdbEnabled(context.applicationContext)

    fun isWirelessDebuggingEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            SETTING_ADB_WIFI_ENABLED,
            0
        ) == 1
    }.getOrDefault(false)

    fun getAdbAuthTimeoutMs(context: Context): Long = runCatching {
        Settings.Global.getLong(
            context.applicationContext.contentResolver,
            SETTING_ADB_AUTH_TIMEOUT,
            -1L
        )
    }.getOrDefault(-1L)

    fun isAdbAuthTimeoutDisabled(context: Context): Boolean =
        getAdbAuthTimeoutMs(context) == 0L

    fun formatAdbAuthTimeout(context: Context): String {
        val ms = getAdbAuthTimeoutMs(context)
        return when {
            ms == 0L -> "Disabled (0)"
            ms < 0L -> "Enabled (7 days)"
            ms % 86_400_000L == 0L -> "Enabled (${ms / 86_400_000L} days)"
            else -> "Enabled (${ms} ms)"
        }
    }

    private fun refreshCachedDefaultIme(appContext: Context) {
        cachedDefaultImePackage = runCatching {
            Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )?.substringBefore('/')?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    // --- Lifecycle & Dynamic Event Observers ---

    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        syncBackgroundWatchdogWorker(appContext)
        val shouldListen = anyGuardFeatureEnabled(appContext)
        synchronized(observerLock) {
            if (shouldListen) {
                if (registeredObserver == null) {
                    guardScope.launch { refreshCachedDefaultIme(appContext) }
                    registerSettingsObserversLocked(appContext)
                }
                if (registeredScreenReceiver == null) {
                    registerScreenStateReceiverLocked(appContext)
                }
            } else {
                unregisterObserversLocked(appContext)
            }
        }
    }

    fun onBootCompleted(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult? = null
    ) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        if (!needsBootOrUpdateSync(appContext)) {
            pendingResult?.finish()
            return
        }
        guardScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_SYNC_TIMEOUT_MS) {
                    if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "boot")
                    }
                    if (isAutoManageAccessibilityEnabled(appContext)) {
                        delay(3_000L)
                        syncAccessibilityServiceState(appContext, "boot", bypassCooldown = true)
                    }
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    fun onAppUpdated(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult? = null
    ) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        if (!needsBootOrUpdateSync(appContext)) {
            pendingResult?.finish()
            return
        }
        guardScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_SYNC_TIMEOUT_MS) {
                    if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "package-replaced")
                    }
                    if (isAutoManageAccessibilityEnabled(appContext)) {
                        syncAccessibilityServiceState(appContext, "package-replaced", bypassCooldown = true)
                    }
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    fun onAccessibilityServiceConnected(context: Context) {
        (context as? AccessibilityService)?.let {
            accessibilityServiceRef = WeakReference(it)
        }
        accessibilityConnectedFlow.value = true
        val appContext = context.applicationContext
        ensureStarted(appContext)
        synchronized(jobLock) {
            pendingAccessibilitySyncJob?.cancel()
        }
        cancelAccessibilityAlertNotification(appContext)
        AdbLogStore.logDebug(
            appContext,
            "Accessibility",
            "onServiceConnected",
            "Accessibility Service connected."
        )
        if (isAutoDisableAuthTimeoutEnabled(appContext)) {
            scheduleDebouncedAuthTimeoutCheck(appContext, "accessibility-connected", delayMs = 200L)
        }
        if (isAutoManageAccessibilityEnabled(appContext) && !isAccessibilityServiceNeeded(appContext)) {
            scheduleDebouncedAccessibilitySync(appContext, "connected-while-unneeded", delayMs = 2_000L)
        }
    }

    fun onAccessibilityServiceDisconnected(context: Context) {
        accessibilityServiceRef = null
        accessibilityConnectedFlow.value = false
        val appContext = context.applicationContext
        activeGuardedPackage = null
        AdbLogStore.logWarn(
            appContext,
            "Accessibility",
            "onServiceDisconnected",
            "Accessibility Service disconnected."
        )
        if (isAutoManageAccessibilityEnabled(appContext) && isAccessibilityServiceNeeded(appContext)) {
            scheduleDebouncedAccessibilitySync(appContext, "service-disconnected", delayMs = 2_500L)
        }
    }

    private fun currentForegroundPackageFromService(): String? {
        val svc = accessibilityServiceRef?.get() ?: return null
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        return try {
            root.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
    }

    private fun isTransientWindowType(event: AccessibilityEvent): Boolean {
        val svc = accessibilityServiceRef?.get() ?: return false
        val windowId = event.windowId
        if (windowId < 0) return false
        val windows = runCatching { svc.windows }.getOrNull() ?: return false
        return try {
            val matchedType = windows.firstOrNull { it.id == windowId }?.type
            matchedType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                matchedType == AccessibilityWindowInfo.TYPE_SYSTEM ||
                matchedType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                for (w in windows) {
                    runCatching { w.recycle() }
                }
            }
        }
    }

    private fun isTransientPackage(pkg: String): Boolean {
        if (pkg in TRANSIENT_OVERLAY_PACKAGES) return true
        val imePkg = cachedDefaultImePackage
        if (!imePkg.isNullOrEmpty() && pkg.equals(imePkg, ignoreCase = true)) return true
        val lowerPkg = pkg.lowercase(Locale.ROOT)
        return lowerPkg.contains("inputmethod") ||
            lowerPkg.contains("keyboard") ||
            lowerPkg.contains("gboard")
    }

    private fun isTransientWindowEvent(event: AccessibilityEvent, pkg: String): Boolean {
        if (isTransientPackage(pkg)) return true

        val rawClass = event.className?.toString()?.trim().orEmpty()
        if (rawClass.isNotEmpty()) {
            for (prefix in TRANSIENT_CLASS_PREFIXES) {
                if (rawClass.startsWith(prefix)) return true
            }
            val lowerClass = rawClass.lowercase(Locale.ROOT)
            for (kw in TRANSIENT_CLASS_KEYWORDS) {
                if (lowerClass.contains(kw)) return true
            }
        }

        return isTransientWindowType(event)
    }

    fun onAccessibilityEvent(context: Context, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val appContext = context.applicationContext
        if (!isDisableUsbDebugForSelectedAppsEnabled(appContext)) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return

        val guarded = getUsbDebugGuardPackages(appContext)
        if (pkg in guarded && pkg != appContext.packageName) {
            triggerGuardDisableForPackage(appContext, pkg, reason = "app-opened:$pkg")
            return
        }

        val disabledByGuard = isUsbDebugDisabledByGuard(appContext)
        if (activeGuardedPackage == null && lastGuardedBeforeScreenOff == null && !disabledByGuard) {
            return
        }

        if (isTransientWindowEvent(event, pkg)) return

        activeGuardedPackage = null
        lastGuardedBeforeScreenOff = null
        resetGuardTriggerCooldown()
        synchronized(jobLock) {
            pendingGuardDisableJob?.cancel()
        }

        if (!disabledByGuard || !isReenableUsbDebugOnAppBackgroundEnabled(appContext)) return

        synchronized(jobLock) {
            pendingBackgroundReenableJob?.cancel()
            pendingBackgroundReenableJob = guardScope.launch {
                delay(BACKGROUND_REENABLE_DEBOUNCE_MS)
                if (activeGuardedPackage != null) return@launch
                if (!isReenableUsbDebugOnAppBackgroundEnabled(appContext)) return@launch
                if (!isUsbDebugDisabledByGuard(appContext)) return@launch

                val liveRootPkg = currentForegroundPackageFromService()
                if (!liveRootPkg.isNullOrEmpty() && liveRootPkg in getUsbDebugGuardPackages(appContext)) {
                    activeGuardedPackage = liveRootPkg
                    return@launch
                }

                if (isUsbDebuggingEnabled(appContext)) {
                    setUsbDebugDisabledByGuard(appContext, false)
                    return@launch
                }
                val res = setUsbDebuggingEnabled(
                    context = appContext,
                    enable = true,
                    triggeredByGuard = false,
                    reason = "app-background:$pkg"
                )
                if (res.success) {
                    AdbLogStore.logInfo(
                        appContext,
                        LOG_SOURCE,
                        "USB debugging on (left guarded app)",
                        "Re-enabled USB debugging after guarded app moved to the background (active: ${liveRootPkg ?: pkg}).",
                        exitCode = 0
                    )
                    restoreTcpipIfConfigured(appContext)
                } else {
                    AdbLogStore.logError(
                        appContext,
                        LOG_SOURCE,
                        "USB debugging on (left guarded app)",
                        res.message,
                        exitCode = 1
                    )
                }
            }
        }
    }

    private fun triggerGuardDisableForPackage(appContext: Context, pkg: String, reason: String) {
        synchronized(jobLock) {
            pendingBackgroundReenableJob?.cancel()
            pendingScreenOffReenableJob?.cancel()
        }
        activeGuardedPackage = pkg

        val now = SystemClock.elapsedRealtime()
        if (pkg == lastGuardedTriggerPkg && now - lastGuardedTriggerMs < GUARD_DISABLE_COOLDOWN_MS) {
            return
        }
        if (!isUsbDebuggingEnabled(appContext)) {
            return
        }
        lastGuardedTriggerPkg = pkg
        lastGuardedTriggerMs = now

        synchronized(jobLock) {
            pendingGuardDisableJob?.cancel()
            pendingGuardDisableJob = guardScope.launch {
                if (activeGuardedPackage != pkg) return@launch
                val res = setUsbDebuggingEnabled(
                    context = appContext,
                    enable = false,
                    triggeredByGuard = true,
                    reason = reason
                )
                if (res.success) {
                    AdbLogStore.logInfo(
                        appContext,
                        LOG_SOURCE,
                        "USB debugging off ($pkg)",
                        "Disabled USB debugging because '$pkg' is in the foreground.",
                        exitCode = 0
                    )
                } else {
                    AdbLogStore.logError(
                        appContext,
                        LOG_SOURCE,
                        "USB debugging off ($pkg)",
                        res.message,
                        exitCode = 1
                    )
                }
            }
        }
    }

    private suspend fun restoreTcpipIfConfigured(appContext: Context) {
        if (WifiNetworkHelper.waitForTcpipPortOpen(
                context = appContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                timeoutMs = 2_500L,
                pollIntervalMs = 250L
            )
        ) {
            AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(appContext)
            return
        }
        val pm = appContext.getSystemService(PowerManager::class.java)
        val km = appContext.getSystemService(KeyguardManager::class.java)
        if ((pm != null && !pm.isInteractive) || (km != null && km.isKeyguardLocked)) {
            return
        }
        if (!AppPrefs.isPaired(appContext)) return
        if (!WifiNetworkHelper.isWifiConnected(appContext)) return
        if (!AdbConnectionManager.hasLocalNetworkPermission(appContext)) return
        val req = OneTimeWorkRequestBuilder<EnableTcpipWorker>()
            .addTag(EnableTcpipWorker.WORK_TAG)
            .setInputData(workDataOf(EnableTcpipWorker.KEY_IS_BACKGROUND_AUTO to true))
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            "usb_guard_restore_tcpip",
            ExistingWorkPolicy.KEEP,
            req
        )
    }

    private fun registerSettingsObserversLocked(appContext: Context) {
        val cr = appContext.contentResolver
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val key = uri?.lastPathSegment.orEmpty()
                if (key == Settings.Secure.DEFAULT_INPUT_METHOD) {
                    refreshCachedDefaultIme(appContext)
                    return
                }
                if (isAutoDisableAuthTimeoutEnabled(appContext) && key in AUTH_TIMEOUT_SETTING_KEYS) {
                    scheduleDebouncedAuthTimeoutCheck(appContext, "observer:$key")
                }
                if (isAutoManageAccessibilityEnabled(appContext) && key in ACCESSIBILITY_SETTING_KEYS) {
                    scheduleDebouncedAccessibilitySync(appContext, "observer:$key", delayMs = 2_000L)
                }
            }
        }

        val uris = listOf(
            Settings.Global.getUriFor(SETTING_ADB_AUTH_TIMEOUT),
            Settings.Global.getUriFor(Settings.Global.ADB_ENABLED),
            Settings.Global.getUriFor(SETTING_ADB_WIFI_ENABLED),
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD)
        )
        var anyRegistered = false
        for (u in uris) {
            runCatching {
                cr.registerContentObserver(u, false, observer)
                anyRegistered = true
            }.onFailure {
                Log.w(TAG, "Failed registering observer for $u: ${it.message}")
            }
        }
        if (anyRegistered) {
            registeredObserver = observer
        }
    }

    private fun registerScreenStateReceiverLocked(appContext: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        lastGuardedBeforeScreenOff = activeGuardedPackage
                        activeGuardedPackage = null
                        resetGuardTriggerCooldown()
                        synchronized(jobLock) {
                            pendingGuardDisableJob?.cancel()
                            pendingBackgroundReenableJob?.cancel()
                            pendingUnlockGuardJob?.cancel()
                        }
                        if (isReenableUsbDebugOnScreenOffEnabled(appContext) &&
                            isUsbDebugDisabledByGuard(appContext) &&
                            !isUsbDebuggingEnabled(appContext)
                        ) {
                            synchronized(jobLock) {
                                pendingScreenOffReenableJob?.cancel()
                                pendingScreenOffReenableJob = guardScope.launch {
                                    val res = setUsbDebuggingEnabled(
                                        context = appContext,
                                        enable = true,
                                        triggeredByGuard = false,
                                        reason = "screen-off"
                                    )
                                    if (res.success) {
                                        AdbLogStore.logInfo(
                                            appContext,
                                            LOG_SOURCE,
                                            "USB debugging on (screen off)",
                                            "Re-enabled USB debugging when the screen turned off.",
                                            exitCode = 0
                                        )
                                        restoreTcpipIfConfigured(appContext)
                                    } else {
                                        AdbLogStore.logError(
                                            appContext,
                                            LOG_SOURCE,
                                            "USB debugging on (screen off)",
                                            res.message,
                                            exitCode = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        synchronized(jobLock) {
                            pendingScreenOffReenableJob?.cancel()
                            pendingUnlockGuardJob?.cancel()
                            pendingUnlockGuardJob = guardScope.launch {
                                if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                                    enforceDisableAuthTimeoutIfNeeded(appContext, "screen-unlocked")
                                }
                                if (isAutoManageAccessibilityEnabled(appContext)) {
                                    syncAccessibilityServiceState(appContext, "screen-unlocked")
                                }
                                if (isDisableUsbDebugForSelectedAppsEnabled(appContext)) {
                                    delay(350L)
                                    val guarded = getUsbDebugGuardPackages(appContext)
                                    val activePkg = currentForegroundPackageFromService()
                                        ?: lastGuardedBeforeScreenOff
                                    lastGuardedBeforeScreenOff = null
                                    if (!activePkg.isNullOrEmpty() && activePkg in guarded) {
                                        triggerGuardDisableForPackage(
                                            appContext,
                                            activePkg,
                                            reason = "screen-unlocked:$activePkg"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            registeredScreenReceiver = receiver
        }.onFailure {
            Log.w(TAG, "Failed registering screen receiver: ${it.message}")
        }
    }

    private fun unregisterObserversLocked(appContext: Context) {
        registeredObserver?.let { obs ->
            runCatching { appContext.contentResolver.unregisterContentObserver(obs) }
            registeredObserver = null
        }
        registeredScreenReceiver?.let { rcv ->
            runCatching { appContext.unregisterReceiver(rcv) }
            registeredScreenReceiver = null
        }
    }

    private fun scheduleDebouncedAuthTimeoutCheck(
        appContext: Context,
        reason: String,
        delayMs: Long = AUTH_TIMEOUT_DEBOUNCE_MS
    ) {
        synchronized(jobLock) {
            pendingAuthTimeoutJob?.cancel()
            pendingAuthTimeoutJob = guardScope.launch {
                if (delayMs > 0L) delay(delayMs)
                enforceDisableAuthTimeoutIfNeeded(appContext, reason)
            }
        }
    }

    private fun scheduleDebouncedAccessibilitySync(
        appContext: Context,
        reason: String,
        delayMs: Long
    ) {
        synchronized(jobLock) {
            pendingAccessibilitySyncJob?.cancel()
            pendingAccessibilitySyncJob = guardScope.launch {
                delay(delayMs)
                syncAccessibilityServiceState(appContext, reason)
            }
        }
    }

    /**
     * Cancels any previously scheduled periodic polling worker from older app builds.
     * Guard state is now maintained purely via event-driven observers and system broadcasts.
     */
    fun syncBackgroundWatchdogWorker(context: Context) {
        if (legacyWatchdogCancelled.compareAndSet(false, true)) {
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(LEGACY_WATCHDOG_WORK_NAME)
            }
        }
    }

    // --- Toggle Actions (Mutex-serialized) ---

    suspend fun setDeveloperOptionsEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            if (!enable) {
                if (isUsbDebuggingEnabled(appContext)) {
                    writeGlobalIntSetting(appContext, Settings.Global.ADB_ENABLED, 0, "USB debugging")
                }
                if (isWirelessDebuggingEnabled(appContext)) {
                    writeGlobalIntSetting(appContext, SETTING_ADB_WIFI_ENABLED, 0, "Wireless debugging")
                }
                setUsbDebugDisabledByGuard(appContext, false)
            }
            val res = writeGlobalIntSetting(
                appContext,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                if (enable) 1 else 0,
                "Developer options"
            )
            if (res.success && enable && isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "developer-options-enabled")
            }
            res
        }
    }

    suspend fun setUsbDebuggingEnabled(
        context: Context,
        enable: Boolean,
        triggeredByGuard: Boolean = false,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            val res = writeGlobalIntSetting(
                appContext,
                Settings.Global.ADB_ENABLED,
                if (enable) 1 else 0,
                "USB debugging"
            )
            if (res.success) {
                if (enable) {
                    resetGuardTriggerCooldown()
                    setUsbDebugDisabledByGuard(appContext, false)
                    if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "usb-debugging-enabled:$reason")
                    }
                } else {
                    setUsbDebugDisabledByGuard(appContext, triggeredByGuard)
                }
            }
            res
        }
    }

    suspend fun setWirelessDebuggingEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            if (enable && !isDeveloperOptionsEnabled(appContext)) {
                writeGlobalIntSetting(
                    appContext,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    1,
                    "Developer options"
                )
            }
            val res = writeGlobalIntSetting(
                appContext,
                SETTING_ADB_WIFI_ENABLED,
                if (enable) 1 else 0,
                "Wireless debugging"
            )
            if (res.success && enable && isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "wireless-debugging-enabled")
            }
            res
        }
    }

    suspend fun disableAdbAuthTimeoutNow(
        context: Context,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        authTimeoutMutex.withLock {
            if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                val ok = runCatching {
                    Settings.Global.putLong(appContext.contentResolver, SETTING_ADB_AUTH_TIMEOUT, 0L)
                }.getOrDefault(false)
                if (ok && isAdbAuthTimeoutDisabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        LOG_SOURCE,
                        "ADB auth timeout = 0 ($reason)",
                        "Disabled ADB authorization timeout (0).",
                        exitCode = 0
                    )
                    return@withLock ToggleActionResult(
                        success = true,
                        message = "ADB authorization timeout disabled (0)."
                    )
                }
            }

            val adbRes = LocalAdbCommandRunner.runShellCommand(
                appContext,
                "settings put global $SETTING_ADB_AUTH_TIMEOUT 0",
                timeoutMs = 10_000L,
                source = LOG_SOURCE
            )
            if (adbRes.success && isAdbAuthTimeoutDisabled(appContext)) {
                ToggleActionResult(
                    success = true,
                    message = "ADB authorization timeout disabled (0) via local ADB."
                )
            } else {
                val msg = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                    "WRITE_SECURE_SETTINGS is not granted and local ADB is unavailable."
                } else {
                    "Failed to disable ADB authorization timeout: ${adbRes.output}"
                }
                AdbLogStore.logError(appContext, LOG_SOURCE, "ADB auth timeout = 0 ($reason)", msg)
                ToggleActionResult(success = false, message = msg)
            }
        }
    }

    suspend fun enforceDisableAuthTimeoutIfNeeded(
        context: Context,
        reason: String
    ): Boolean {
        val appContext = context.applicationContext
        if (!isAutoDisableAuthTimeoutEnabled(appContext)) return false
        if (isAdbAuthTimeoutDisabled(appContext)) return false
        return disableAdbAuthTimeoutNow(appContext, reason).success
    }

    private suspend fun writeGlobalIntSetting(
        appContext: Context,
        key: String,
        value: Int,
        label: String
    ): ToggleActionResult {
        val verb = if (value == 1) "Enabled" else "Disabled"
        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val writeOk = runCatching {
                Settings.Global.putInt(appContext.contentResolver, key, value)
            }.getOrDefault(false)
            val actual = runCatching {
                Settings.Global.getInt(appContext.contentResolver, key, -1)
            }.getOrDefault(-1)
            if (writeOk && actual == value) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "settings put global $key $value",
                    "$verb $label.",
                    exitCode = 0
                )
                return ToggleActionResult(success = true, message = "$verb $label.")
            }
        }

        val adbRes = LocalAdbCommandRunner.runShellCommand(
            appContext,
            "settings put global $key $value",
            timeoutMs = 10_000L,
            source = LOG_SOURCE
        )
        val actualAfterAdb = runCatching {
            Settings.Global.getInt(appContext.contentResolver, key, -1)
        }.getOrDefault(-1)
        return if (adbRes.success && actualAfterAdb == value) {
            ToggleActionResult(
                success = true,
                message = "$verb $label via local ADB."
            )
        } else {
            val detail = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                "WRITE_SECURE_SETTINGS is not granted and local ADB failed (${adbRes.output})."
            } else {
                "Unable to update $label (current value: $actualAfterAdb)."
            }
            AdbLogStore.logError(appContext, LOG_SOURCE, "settings put global $key $value", detail)
            ToggleActionResult(success = false, message = detail)
        }
    }

    // --- On-Demand Accessibility Service Management (Mutex-serialized) ---

    suspend fun syncAccessibilityServiceState(
        context: Context,
        reason: String,
        bypassCooldown: Boolean = false
    ): AccessibilitySyncStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        accessibilitySyncMutex.withLock {
            val needed = isAccessibilityServiceNeeded(appContext)
            val enabledInSettings = AdbConnectionManager.isAccessibilityServiceEnabled(appContext)
            val isBound = WirelessAdbAccessibilityService.isConnected

            if (!needed) {
                cancelAccessibilityAlertNotification(appContext)
                if (isAutoManageAccessibilityEnabled(appContext) && enabledInSettings) {
                    val turnedOff = setAccessibilityServiceEnabledLocked(
                        appContext = appContext,
                        enable = false,
                        bounceIfAlreadyListed = false,
                        reason = reason
                    )
                    if (turnedOff) {
                        return@withLock AccessibilitySyncStatus.DISABLED_NOT_NEEDED
                    }
                }
                return@withLock if (enabledInSettings && isBound) {
                    AccessibilitySyncStatus.RUNNING
                } else {
                    AccessibilitySyncStatus.IDLE_OFF
                }
            }

            if (enabledInSettings && isBound) {
                cancelAccessibilityAlertNotification(appContext)
                return@withLock AccessibilitySyncStatus.RUNNING
            }

            val now = SystemClock.elapsedRealtime()
            val canAttemptAutoEnable = isAutoManageAccessibilityEnabled(appContext) &&
                AdbConnectionManager.hasWriteSecureSettings(appContext) &&
                (bypassCooldown || now - lastAutoRestoreAttemptMs >= AUTO_RESTORE_COOLDOWN_MS)

            if (canAttemptAutoEnable) {
                lastAutoRestoreAttemptMs = now
                val enabledOk = setAccessibilityServiceEnabledLocked(
                    appContext = appContext,
                    enable = true,
                    bounceIfAlreadyListed = enabledInSettings && !isBound,
                    reason = reason
                )
                if (enabledOk && awaitAccessibilityConnected(timeoutMs = 1_500L) &&
                    AdbConnectionManager.isAccessibilityServiceEnabled(appContext)
                ) {
                    cancelAccessibilityAlertNotification(appContext)
                    return@withLock AccessibilitySyncStatus.ENABLED_AUTOMATICALLY
                }
            }

            val status = if (!enabledInSettings) {
                AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL
            } else {
                AccessibilitySyncStatus.NOT_BOUND
            }

            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "sync ($reason)",
                when (status) {
                    AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL ->
                        "Accessibility Service is required but currently disabled."
                    else ->
                        "Accessibility Service is enabled in Android settings but not currently running."
                },
                exitCode = 1
            )

            if (isAutoManageAccessibilityEnabled(appContext)) {
                postAccessibilityAlertNotification(appContext, status)
            }
            status
        }
    }

    private suspend fun setAccessibilityServiceEnabledLocked(
        appContext: Context,
        enable: Boolean,
        bounceIfAlreadyListed: Boolean,
        reason: String
    ): Boolean {
        if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            if (enable) {
                AdbLogStore.logError(
                    appContext,
                    "Accessibility",
                    "enable ($reason)",
                    "Cannot auto-enable Accessibility Service: WRITE_SECURE_SETTINGS is not granted."
                )
            }
            return false
        }

        val ok = AdbConnectionManager.setAccessibilityServiceEnabledWithBounce(
            context = appContext,
            enable = enable,
            bounceIfAlreadyListed = bounceIfAlreadyListed
        )
        if (ok) {
            AdbLogStore.logInfo(
                appContext,
                "Accessibility",
                "${if (enable) "enable" else "disable"} ($reason)",
                if (enable) {
                    "Enabled WirelessAdbAccessibilityService via WRITE_SECURE_SETTINGS."
                } else {
                    "Disabled WirelessAdbAccessibilityService because no active feature currently requires it."
                },
                exitCode = 0
            )
        } else {
            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "${if (enable) "enable" else "disable"} ($reason)",
                "Failed updating Accessibility Service via WRITE_SECURE_SETTINGS."
            )
        }
        return ok
    }

    private fun postAccessibilityAlertNotification(
        appContext: Context,
        status: AccessibilitySyncStatus
    ) {
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                ACCESSIBILITY_CHANNEL_ID,
                "Accessibility Service Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when the Accessibility Service is required but could not be started automatically."
            }
        )

        val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val settingsPi = PendingIntent.getActivity(
            appContext,
            REQ_OPEN_ACCESSIBILITY_SETTINGS,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (status == AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL) {
            "Accessibility Service is off"
        } else {
            "Accessibility Service is not running"
        }
        val body = if (status == AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL) {
            "USB Debugging App Guard needs the Auto TCP/IP Accessibility Service. Tap Enable Now or open Accessibility Settings."
        } else {
            "The Accessibility Service is enabled in Android settings but not currently active. Tap Enable Now to restart it."
        }

        val builder = NotificationCompat.Builder(appContext, ACCESSIBILITY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(settingsPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(android.R.drawable.ic_menu_preferences, "Settings", settingsPi)

        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val restoreIntent = Intent(appContext, AccessibilityRestoreReceiver::class.java).apply {
                action = AccessibilityRestoreReceiver.ACTION_RESTORE_NOW
            }
            val restorePi = PendingIntent.getBroadcast(
                appContext,
                REQ_ENABLE_ACCESSIBILITY_NOW,
                restoreIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_menu_rotate, "Enable Now", restorePi)
        }

        nm.notify(ACCESSIBILITY_NOTIFICATION_ID, builder.build())
    }

    fun cancelAccessibilityAlertNotification(context: Context) {
        val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
        nm?.cancel(ACCESSIBILITY_NOTIFICATION_ID)
    }
}
EOF
echo "  [UPDATED] DebuggingGuardManager.kt"

# 8. Update EnableTcpipWorker.kt (event-driven a11y bind wait, shared waitForWifi, faster settle)
cat << 'EOF' > "$JAVA_DIR/EnableTcpipWorker.kt"
package anu.autotcpip

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class EnableTcpipWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private fun updateProgress(
        stepText: String,
        title: String = "Auto TCP/IP 5555 running",
        alwaysShow: Boolean = false
    ) {
        val isAutoBackground = inputData.getBoolean(KEY_IS_BACKGROUND_AUTO, false)
        if (alwaysShow || isAutoBackground || !AutoTcpipApp.isUiOpen) {
            AppNotifications.showProgressNotification(
                context = applicationContext,
                title = title,
                text = stepText
            )
        }
    }

    private fun isScreenOffOrLocked(): Boolean {
        val pm = applicationContext.getSystemService(PowerManager::class.java)
        val km = applicationContext.getSystemService(KeyguardManager::class.java)
        val screenOff = pm != null && !pm.isInteractive
        val locked = km != null && km.isKeyguardLocked
        return screenOff || locked
    }

    override suspend fun doWork(): Result {
        return LocalAdbCommandRunner.withExclusiveAdbAccess(applicationContext) {
            doWorkInternal()
        }
    }

    private suspend fun doWorkInternal(): Result {
        var hasPerm = AdbConnectionManager.hasWriteSecureSettings(applicationContext)
        var promptAssistActivated = false
        var enabledAccessibilityInThisRun = false
        var disabledA11yAfterSuccess = false
        var keepProgressNotificationOnExit = false
        val manager = AdbConnectionManager.getInstance(applicationContext)

        val isAutoBackground = inputData.getBoolean(KEY_IS_BACKGROUND_AUTO, false)

        return try {
            if (isAutoBackground && !AdbConnectionManager.isAdbEnabled(applicationContext)) {
                val guardedPkg = DebuggingGuardManager.getActiveGuardedForegroundPackage(applicationContext)
                if (guardedPkg != null) {
                    val skipMsg = "Skipped background TCP/IP reopen: guarded app '$guardedPkg' is in the foreground."
                    Log.i(TAG, skipMsg)
                    AdbLogStore.logInfo(applicationContext, "TcpipWorker", "skip (App Guard)", skipMsg, exitCode = 0)
                    return Result.success(workDataOf(KEY_RESULT_MESSAGE to skipMsg))
                }
            }

            updateProgress("Checking if ADB TCP port 5555 is already open...")

            if (WifiNetworkHelper.isTcpipPortOpen(applicationContext, AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
                Log.i(TAG, "TCP port 5555 is already open; skipping adbd tcpip restart.")
                AdbLogStore.logInfo(applicationContext, "TcpipWorker", "check port 5555", "TCP port 5555 already open; skipped adbd restart.", exitCode = 0)

                if (hasPerm) {
                    runCatching {
                        Settings.Global.putLong(
                            applicationContext.contentResolver,
                            "adb_allowed_connection_time",
                            0L
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Failed updating adb_allowed_connection_time: ${err.message}")
                    }
                } else {
                    try {
                        val connected = AdbConnectionManager.connectToEndpoint(
                            context = applicationContext,
                            manager = manager,
                            endpoint = LocalAdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT),
                            connectTimeoutMs = 6_000L
                        )
                        if (connected) {
                            AdbConnectionManager.applySelfPermissionsOverConnectedAdb(
                                applicationContext,
                                manager
                            )
                            hasPerm = AdbConnectionManager.hasWriteSecureSettings(applicationContext)
                        }
                    } finally {
                        runCatching { manager.disconnect() }
                    }
                }

                val wasAdbEnabled = AdbConnectionManager.isAdbEnabled(applicationContext)
                val adbEnabledNow = AdbConnectionManager.ensureAdbEnabled(applicationContext)
                if (!wasAdbEnabled && adbEnabledNow) {
                    WifiNetworkHelper.waitForTcpipPortOpen(
                        context = applicationContext,
                        port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                        timeoutMs = 5_000L
                    )
                }

                val disabledWireless = AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(
                    applicationContext
                )
                val disabledA11y = disableAccessibilityHelperIfUnneeded(enabledAccessibilityInThisRun)
                disabledA11yAfterSuccess = disabledA11y
                AppNotifications.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = true)

                val msg = buildString {
                    append("Port 5555 is already open. Skipped adbd restart.")
                    if (adbEnabledNow) append(" adb_enabled=1.")
                    if (disabledWireless) append(" Wireless debugging turned off.")
                    if (disabledA11y) append(" Accessibility helper disabled.")
                }

                return Result.success(workDataOf(KEY_RESULT_MESSAGE to msg))
            }

            if (hasPerm && !AdbConnectionManager.isAdbEnabled(applicationContext)) {
                updateProgress("Re-enabling USB debugging to reopen port 5555...")
                val reopenedOffline = AdbConnectionManager.tryReopenTcpipViaUsbDebugging(
                    context = applicationContext,
                    port = AdbConnectionManager.DEFAULT_TCPIP_PORT
                )
                if (reopenedOffline) {
                    Log.i(TAG, "Re-enabled USB debugging; TCP port 5555 reopened offline without Wi-Fi.")
                    AdbLogStore.logInfo(
                        applicationContext,
                        "TcpipWorker",
                        "adb_enabled=1 (offline reopen)",
                        "Re-enabled USB debugging; TCP port 5555 reopened without Wi-Fi.",
                        exitCode = 0,
                        endpoint = "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
                    )
                    val disabledWireless = AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(
                        applicationContext
                    )
                    AppNotifications.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = false)

                    val msg = buildString {
                        append("Re-enabled USB debugging. Port 5555 reopened without Wi-Fi.")
                        if (disabledWireless) append(" Wireless debugging turned off.")
                    }
                    return Result.success(workDataOf(KEY_RESULT_MESSAGE to msg))
                }
            }

            if (!WifiNetworkHelper.isWifiConnected(applicationContext)) {
                updateProgress(
                    stepText = "Waiting for Wi-Fi connection to enable TCP port 5555...",
                    title = "Auto TCP/IP 5555 waiting",
                    alwaysShow = true
                )
            }
            if (!WifiNetworkHelper.waitForWifi(applicationContext, timeoutMs = 60_000L)) {
                Log.w(TAG, "Wi-Fi not connected within timeout; retrying.")
                AdbLogStore.logWarn(applicationContext, "TcpipWorker", "waitForWifi", "Wi-Fi not connected within 60s; retrying.")
                keepProgressNotificationOnExit = true
                updateProgress(
                    stepText = "Still waiting for Wi-Fi connection (retrying)...",
                    title = "Auto TCP/IP 5555 waiting",
                    alwaysShow = true
                )
                return Result.retry()
            }

            currentCoroutineContext().ensureActive()

            if (isAutoBackground && !AdbConnectionManager.isAdbEnabled(applicationContext)) {
                val guardedPkg = DebuggingGuardManager.getActiveGuardedForegroundPackage(applicationContext)
                if (guardedPkg != null) {
                    val skipMsg = "Skipped background TCP/IP reopen after Wi-Fi connect: guarded app '$guardedPkg' is in the foreground."
                    Log.i(TAG, skipMsg)
                    AdbLogStore.logInfo(applicationContext, "TcpipWorker", "skip (App Guard)", skipMsg, exitCode = 0)
                    return Result.success(workDataOf(KEY_RESULT_MESSAGE to skipMsg))
                }
            }

            val needsPromptAssist = AppPrefs.isAutoAllowDialogEnabled(applicationContext) &&
                (AppPrefs.isAllowAnyWifi(applicationContext) ||
                    AppPrefs.getTrustedWifiEntries(applicationContext).isNotEmpty())
            if (needsPromptAssist) {
                DebuggingGuardManager.setTcpipPromptAssistActive(applicationContext, true)
                promptAssistActivated = true
            }

            if (hasPerm) {
                if (AppPrefs.isAutoAllowDialogEnabled(applicationContext)) {
                    updateProgress("Enabling Accessibility helper for trusted Wi-Fi prompt...")
                    val alreadyEnabled = AdbConnectionManager.isAccessibilityServiceEnabled(applicationContext)
                    if (!alreadyEnabled) {
                        val enabledOk = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
                            applicationContext,
                            true
                        )
                        enabledAccessibilityInThisRun = enabledOk
                        Log.i(TAG, "Enabled Accessibility helper before Wireless Debugging: $enabledOk")
                    }
                    DebuggingGuardManager.awaitAccessibilityConnected(timeoutMs = 2_000L)
                }

                updateProgress("Enabling Wireless Debugging...")
                runCatching {
                    Settings.Global.putLong(
                        applicationContext.contentResolver,
                        "adb_allowed_connection_time",
                        0L
                    )
                    Settings.Global.putInt(applicationContext.contentResolver, "adb_wifi_enabled", 1)
                }.onFailure { err ->
                    Log.w(TAG, "Failed writing global ADB settings: ${err.message}")
                }
                delay(1_000L)
            } else {
                Log.w(TAG, "Missing WRITE_SECURE_SETTINGS; proceeding only if Wireless Debugging is already on.")
            }

            currentCoroutineContext().ensureActive()

            updateProgress("Connecting to local Wireless ADB via mDNS...")
            val connected = AdbConnectionManager.connectToEndpoint(
                context = applicationContext,
                manager = manager,
                endpoint = LocalAdbEndpoint.AutoMdns,
                connectTimeoutMs = 16_000L,
                mdnsDiscoveryTimeoutMs = 15_000L
            )
            currentCoroutineContext().ensureActive()

            if (!connected) {
                if (isScreenOffOrLocked()) {
                    Log.w(TAG, "Wireless ADB connect failed while screen is off/locked; retrying.")
                    AdbLogStore.logWarn(applicationContext, "TcpipWorker", "autoConnect (Wireless ADB)", "Screen is off/locked; waiting for unlock to allow Wireless Debugging prompt.")
                    keepProgressNotificationOnExit = true
                    updateProgress(
                        stepText = "Waiting for screen unlock to allow Wireless Debugging prompt...",
                        title = "Auto TCP/IP 5555 waiting",
                        alwaysShow = true
                    )
                } else {
                    Log.e(TAG, "Failed to discover or connect to local ADB daemon.")
                    AdbLogStore.logError(applicationContext, "TcpipWorker", "autoConnect (Wireless ADB)", "Failed to discover or connect to local Wireless ADB daemon.", exitCode = -1)
                }
                return Result.retry()
            }

            if (!hasPerm || !AdbConnectionManager.isAdbTimeoutDisabled(applicationContext)) {
                AdbConnectionManager.applySelfPermissionsOverConnectedAdb(
                    applicationContext,
                    manager
                )
            }

            updateProgress("Switching adbd to TCP port 5555...")
            val adbdResponse = AdbConnectionManager.sendTcpipSafely(applicationContext, manager, AdbConnectionManager.DEFAULT_TCPIP_PORT)
            Log.i(TAG, "adbd tcpip response: ${adbdResponse.ifEmpty { "(restarted)" }}")

            runCatching { manager.disconnect() }

            updateProgress("Verifying TCP port 5555 is listening...")
            var portOpen = WifiNetworkHelper.waitForTcpipPortOpen(
                context = applicationContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                timeoutMs = 10_000L
            )

            var adbEnabledNow = AdbConnectionManager.isAdbEnabled(applicationContext)
            if (portOpen) {
                val wasAdbEnabled = adbEnabledNow
                if (!wasAdbEnabled) {
                    updateProgress("Ensuring USB debugging (adb_enabled=1) is enabled...")
                }
                adbEnabledNow = AdbConnectionManager.ensureAdbEnabled(applicationContext)
                if (!wasAdbEnabled && adbEnabledNow) {
                    portOpen = WifiNetworkHelper.waitForTcpipPortOpen(
                        context = applicationContext,
                        port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                        timeoutMs = 5_000L
                    )
                }
            }

            var disabledWirelessAfterSuccess = false
            if (portOpen) {
                disabledWirelessAfterSuccess = AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(
                    applicationContext
                )
                disabledA11yAfterSuccess = disableAccessibilityHelperIfUnneeded(enabledAccessibilityInThisRun)
                AppNotifications.notifyTcpipDoneIfUiClosed(applicationContext, alreadyOpen = false)
            }

            if (portOpen) {
                AdbLogStore.logInfo(applicationContext, "TcpipWorker", "tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}", adbdResponse.ifEmpty { "Switched adbd to TCP port 5555 (verified open)." }, exitCode = 0, endpoint = "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}")
            } else {
                AdbLogStore.logError(applicationContext, "TcpipWorker", "tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}", "Sent tcpip:5555 (${adbdResponse.ifEmpty { "no output" }}), but port 5555 did not open within 10s.", exitCode = 1)
            }
            val resultMsg = if (portOpen) {
                buildString {
                    append("Switched adbd to TCP port 5555 (verified open).")
                    append(if (adbEnabledNow) " adb_enabled=1." else " adb_enabled=0.")
                    if (disabledWirelessAfterSuccess) append(" Wireless debugging turned off.")
                    if (disabledA11yAfterSuccess) append(" Accessibility helper disabled.")
                }
            } else {
                "Sent tcpip:5555 (${adbdResponse.ifEmpty { "no output" }}), but port 5555 did not open within 10s."
            }

            Result.success(workDataOf(KEY_RESULT_MESSAGE to resultMsg))
        } catch (e: CancellationException) {
            keepProgressNotificationOnExit = false
            Log.i(TAG, "EnableTcpipWorker cancelled.")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error switching ADB to tcpip 5555", e)
            AdbLogStore.logShellCrash(applicationContext, "TcpipWorker", "tcpip:5555", e.message ?: e.javaClass.simpleName, throwable = e)
            Result.retry()
        } finally {
            runCatching { manager.disconnect() }
            if (promptAssistActivated) {
                withContext(NonCancellable) {
                    DebuggingGuardManager.setTcpipPromptAssistActive(applicationContext, false)
                }
            }
            if (!keepProgressNotificationOnExit) {
                AppNotifications.cancelProgressNotification(applicationContext)
            }
            if (enabledAccessibilityInThisRun && !disabledA11yAfterSuccess && !keepProgressNotificationOnExit) {
                disableAccessibilityHelperIfUnneeded(enabledByThisRun = true)
            }
        }
    }

    private fun disableAccessibilityHelperIfUnneeded(enabledByThisRun: Boolean): Boolean {
        if (!enabledByThisRun) return false
        if (DebuggingGuardManager.isAutoManageAccessibilityEnabled(applicationContext)) return false
        if (DebuggingGuardManager.isAccessibilityServiceNeeded(applicationContext)) return false
        if (!AdbConnectionManager.hasWriteSecureSettings(applicationContext)) return false
        if (!AdbConnectionManager.isAccessibilityServiceEnabled(applicationContext)) return false

        val disabledOk = AdbConnectionManager.setAccessibilityServiceEnabledViaSecureSettings(
            applicationContext,
            false
        )
        Log.i(TAG, "Disabled temporary Accessibility helper after tcpip 5555: $disabledOk")
        return disabledOk
    }

    companion object {
        private const val TAG = "EnableTcpipWorker"
        const val WORK_TAG = "auto_tcpip_5555_work"
        const val UNIQUE_BOOT_WORK = "enable_adb_tcpip_on_boot"
        const val UNIQUE_MANUAL_WORK = "manual_test_tcpip_5555"
        const val KEY_RESULT_MESSAGE = "result_message"
        const val KEY_IS_BACKGROUND_AUTO = "is_background_auto"
    }
}
EOF
echo "  [UPDATED] EnableTcpipWorker.kt"

# 9. Update BootReceiver.kt (use goAsync when guard boot sync is needed)
cat << 'EOF' > "$JAVA_DIR/BootReceiver.kt"
package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val appContext = context.applicationContext
        val pendingResult = if (DebuggingGuardManager.needsBootOrUpdateSync(appContext)) goAsync() else null
        DebuggingGuardManager.onBootCompleted(appContext, pendingResult)

        if (!AppPrefs.isStartOnBootEnabled(appContext)) return
        AdbLogStore.logDebug(
            appContext,
            "Boot",
            "ACTION_BOOT_COMPLETED",
            "Enqueuing EnableTcpipWorker (wifiConnected=${WifiNetworkHelper.isWifiConnected(appContext)})."
        )

        if (!WifiNetworkHelper.isWifiConnected(appContext)) {
            AppNotifications.showProgressNotification(
                context = appContext,
                title = "Auto TCP/IP 5555 waiting",
                text = "Waiting for Wi-Fi connection to enable TCP port 5555..."
            )
        }

        val wifiNetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkRequest(wifiNetworkRequest, NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<EnableTcpipWorker>()
            .addTag(EnableTcpipWorker.WORK_TAG)
            .setInputData(workDataOf(EnableTcpipWorker.KEY_IS_BACKGROUND_AUTO to true))
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            EnableTcpipWorker.UNIQUE_BOOT_WORK,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}
EOF
echo "  [UPDATED] BootReceiver.kt"

# 10. Update PackageReplacedReceiver.kt (event-driven post-update guard sync)
cat << 'EOF' > "$JAVA_DIR/PackageReplacedReceiver.kt"
package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File

class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val appContext = context.applicationContext
        Log.i(TAG, "MY_PACKAGE_REPLACED received for ${appContext.packageName}")

        val pendingResult = if (DebuggingGuardManager.needsBootOrUpdateSync(appContext)) goAsync() else null
        DebuggingGuardManager.onAppUpdated(appContext, pendingResult)

        runCatching {
            File(appContext.cacheDir, "installer_tmp").deleteRecursively()
        }

        val currentVersion = appContext.readSelfVersionLabel()
        val selfUpdate = AppPrefs.consumeSelfUpdateInfo(appContext)

        val appName = runCatching { appContext.getString(R.string.app_name) }
            .getOrDefault("Auto TCP/IP 5555")
        val title = "$appName updated"

        val body = if (selfUpdate != null) {
            val prev = selfUpdate.previousVersion
            when {
                !prev.isNullOrBlank() && !currentVersion.isNullOrBlank() && prev != currentVersion ->
                    "Self-update complete: $prev -> $currentVersion. Tap to open."
                !currentVersion.isNullOrBlank() ->
                    "Self-update complete ($currentVersion). Tap to open."
                else ->
                    "Self-update finished successfully. Tap to open."
            }
        } else {
            if (!currentVersion.isNullOrBlank()) {
                "Updated to $currentVersion. Tap to open."
            } else {
                "App updated successfully. Tap to open."
            }
        }

        AdbLogStore.logInfo(appContext, "Installer", "MY_PACKAGE_REPLACED", "$title: $body", exitCode = 0)
        AppNotifications.postSelfUpdateNotification(appContext, title, body)
    }

    companion object {
        private const val TAG = "PackageReplacedReceiver"
    }
}
EOF
echo "  [UPDATED] PackageReplacedReceiver.kt"

# 11. Update AdbPairingService.kt (volatile fields + safe stopSelf(startId))
cat << 'EOF' > "$JAVA_DIR/AdbPairingService.kt"
package anu.autotcpip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

class AdbPairingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager

    private var adbMdns: AdbMdns? = null

    @Volatile
    private var discoveredHost: String? = null

    @Volatile
    private var discoveredPort: Int = -1

    @Volatile
    private var latestStartId: Int = -1

    private val pairingInProgress = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START -> startDiscovery()
            ACTION_SUBMIT_CODE -> handlePairingCode(intent, startId)
            ACTION_STOP -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startDiscovery() {
        val searchingNotification = buildStatusNotification(
            title = "Searching for Wireless Debugging...",
            text = "Open Developer options - Wireless debugging - Pair device with pairing code."
        )

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            searchingNotification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            } else {
                0
            }
        )

        adbMdns?.stop()
        discoveredHost = null
        discoveredPort = -1
        val serviceRef = WeakReference(this)
        adbMdns = AdbMdns(applicationContext, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
            val svc = serviceRef.get() ?: return@AdbMdns
            val host = hostAddress?.hostAddress
            if (host == null || port <= 0) return@AdbMdns
            if (host == svc.discoveredHost && port == svc.discoveredPort) return@AdbMdns

            svc.discoveredHost = host
            svc.discoveredPort = port
            Log.i(TAG, "Discovered ADB pairing service at $host:$port")

            svc.notificationManager.notify(
                NOTIFICATION_ID,
                svc.buildPairingInputNotification(host, port)
            )
        }.also { it.start() }
    }

    private fun handlePairingCode(intent: Intent, startId: Int) {
        if (!pairingInProgress.compareAndSet(false, true)) return
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_PAIRING_CODE)
            ?.toString()
            ?.trim()

        val host = intent.getStringExtra(EXTRA_HOST) ?: discoveredHost
        val port = intent.getIntExtra(EXTRA_PORT, discoveredPort)

        if (code.isNullOrEmpty() || host.isNullOrEmpty() || port <= 0) {
            pairingInProgress.set(false)
            postFinalNotification("Pairing failed", "Missing pairing code or port.")
            stopSelf(startId)
            return
        }

        adbMdns?.stop()
        adbMdns = null

        notificationManager.notify(
            NOTIFICATION_ID,
            buildStatusNotification("Pairing...", "Connecting to $host:$port")
        )

        serviceScope.launch {
            try {
                LocalAdbCommandRunner.withExclusiveAdbAccess(applicationContext) {
                    val manager = AdbConnectionManager.getInstance(applicationContext)
                    val paired = try {
                        manager.pair(host, port, code)
                    } finally {
                        runCatching { manager.disconnect() }
                    }
                    if (!paired) {
                        postFinalNotification("Pairing failed", "Wrong pairing code or expired dialog.")
                        return@withExclusiveAdbAccess
                    }

                    AppPrefs.setPaired(applicationContext, true)
                    val setup = AdbConnectionManager.applyPostPairingSetup(applicationContext)
                    val title = if (setup.connected && setup.writeSecureGranted) {
                        "Pairing successful"
                    } else {
                        "Paired (setup partial)"
                    }
                    postFinalNotification(title, setup.detail)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Pairing error", e)
                postFinalNotification("Pairing error", e.message ?: "Unknown error")
            } finally {
                pairingInProgress.set(false)
                stopSelf(latestStartId)
            }
        }
    }

    private fun buildPairingInputNotification(host: String, port: Int): Notification {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("6-digit pairing code")
            .build()

        val replyIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_SUBMIT_CODE
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_PORT, port)
        }

        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

        val replyPendingIntent = PendingIntent.getService(
            this,
            REQ_CODE_REPLY,
            replyIntent,
            pendingFlags
        )

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Enter pairing code",
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setShowsUserInterface(false)
            .build()

        val body = "Tap \"Enter pairing code\" and type the 6-digit code."
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle("Pairing service found (port $port)")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(replyAction)
            .addAction(buildCancelAction())
            .build()
    }

    private fun buildStatusNotification(title: String, text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(buildCancelAction())
            .build()
    }

    private fun postFinalNotification(title: String, text: String) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
        val resultNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(RESULT_NOTIFICATION_ID, resultNotification)
    }

    private fun buildCancelAction(): NotificationCompat.Action {
        val stopIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_CODE_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancel",
            stopPendingIntent
        ).build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ADB Wireless Pairing",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Discovers local Wireless Debugging pairing port and accepts pairing code."
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onTimeout(startId: Int) {
        postFinalNotification("Pairing timed out", "Restart pairing from the app to try again.")
        stopSelf(startId)
    }

    override fun onDestroy() {
        adbMdns?.stop()
        adbMdns = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AdbPairingService"
        private const val CHANNEL_ID = "adb_pairing_channel"
        private const val NOTIFICATION_ID = 1001
        private const val RESULT_NOTIFICATION_ID = 1002
        private const val REQ_CODE_REPLY = 101
        private const val REQ_CODE_STOP = 102

        const val ACTION_START = "action_start_pairing"
        const val ACTION_SUBMIT_CODE = "action_submit_code"
        const val ACTION_STOP = "action_stop_pairing"

        private const val KEY_PAIRING_CODE = "key_pairing_code"
        private const val EXTRA_HOST = "extra_host"
        private const val EXTRA_PORT = "extra_port"

        fun start(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }
    }
}
EOF
echo "  [UPDATED] AdbPairingService.kt"

# 12. Update StopWorkReceiver.kt (remove redundant main-thread Handler wrapper)
cat << 'EOF' > "$JAVA_DIR/StopWorkReceiver.kt"
package anu.autotcpip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.work.WorkManager

class StopWorkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP_WORK) return
        Log.i(TAG, "Stop action tapped from notification; cancelling background work.")

        val appContext = context.applicationContext
        val wasAutoPairing = AppPrefs.isAutoPairingActive(appContext)

        AppPrefs.stopAutoPairingSession(appContext)
        WirelessAdbAccessibilityService.cancelActiveAutoPairing()
        if (wasAutoPairing) {
            AppPrefs.setLastAccessibilityAction(appContext, "Auto-pairing stopped by user")
        }

        val wm = WorkManager.getInstance(appContext)
        wm.cancelAllWorkByTag(EnableTcpipWorker.WORK_TAG)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_BOOT_WORK)
        wm.cancelUniqueWork(EnableTcpipWorker.UNIQUE_MANUAL_WORK)

        AppNotifications.cancelAutoPairingNotification(appContext)
        AppNotifications.cancelProgressNotification(appContext)

        val toastMsg = if (wasAutoPairing) {
            "Auto-pairing stopped"
        } else {
            "Auto TCP/IP work stopped"
        }
        Toast.makeText(appContext, toastMsg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "StopWorkReceiver"
        const val ACTION_STOP_WORK = "anu.autotcpip.action.STOP_BACKGROUND_WORK"
    }
}
EOF
echo "  [UPDATED] StopWorkReceiver.kt"

# 13. Update Material 3 fallback theme & color tokens (light + night)
cat << 'EOF' > "$RES_DIR/values/colors.xml"
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="seed_primary">#1565C0</color>
    <color name="seed_on_primary">#FFFFFF</color>
    <color name="seed_primary_container">#D6E3FF</color>
    <color name="seed_on_primary_container">#001B3E</color>
    <color name="seed_secondary">#00796B</color>
    <color name="seed_on_secondary">#FFFFFF</color>
    <color name="seed_secondary_container">#C7EDE7</color>
    <color name="seed_on_secondary_container">#00201C</color>
    <color name="status_ok_bg">#1F2E7D32</color>
    <color name="status_ok_fg">#2E7D32</color>
    <color name="status_off_bg">#1FC62828</color>
    <color name="status_off_fg">#C62828</color>
    <color name="status_neutral_bg">#1F607D8B</color>
    <color name="status_neutral_fg">#546E7A</color>
</resources>
EOF

cat << 'EOF' > "$RES_DIR/values-night/colors.xml"
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="seed_primary">#90CAF9</color>
    <color name="seed_on_primary">#003063</color>
    <color name="seed_primary_container">#0D47A1</color>
    <color name="seed_on_primary_container">#D6E3FF</color>
    <color name="seed_secondary">#80CBC4</color>
    <color name="seed_on_secondary">#003731</color>
    <color name="seed_secondary_container">#005047</color>
    <color name="seed_on_secondary_container">#C7EDE7</color>
    <color name="status_ok_bg">#2E81C784</color>
    <color name="status_ok_fg">#81C784</color>
    <color name="status_off_bg">#2EEF9A9A</color>
    <color name="status_off_fg">#EF9A9A</color>
    <color name="status_neutral_bg">#2EB0BEC5</color>
    <color name="status_neutral_fg">#B0BEC5</color>
</resources>
EOF

cat << 'EOF' > "$RES_DIR/values/themes.xml"
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="Theme.AutoTcpip" parent="Theme.Material3.DayNight.NoActionBar">
        <item name="colorPrimary">@color/seed_primary</item>
        <item name="colorOnPrimary">@color/seed_on_primary</item>
        <item name="colorPrimaryContainer">@color/seed_primary_container</item>
        <item name="colorOnPrimaryContainer">@color/seed_on_primary_container</item>
        <item name="colorSecondary">@color/seed_secondary</item>
        <item name="colorOnSecondary">@color/seed_on_secondary</item>
        <item name="colorSecondaryContainer">@color/seed_secondary_container</item>
        <item name="colorOnSecondaryContainer">@color/seed_on_secondary_container</item>
        <item name="android:windowBackground">?attr/colorSurface</item>
    </style>
</resources>
EOF
echo "  [UPDATED] colors.xml, values-night/colors.xml, themes.xml"

# 14. Cleanly group permissions in AndroidManifest.xml
cat << 'EOF' > "$PROJECT_DIR/app/src/main/AndroidManifest.xml"
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />
    <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
    <uses-permission
        android:name="android.permission.WRITE_SECURE_SETTINGS"
        tools:ignore="ProtectedPermissions" />

    <queries>
        <package android:name="com.android.systemui" />
        <package android:name="com.android.settings" />
    </queries>

    <application
        android:name=".AutoTcpipApp"
        android:allowBackup="false"
        android:icon="@mipmap/ic_launcher"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@style/Theme.AutoTcpip">

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <receiver
            android:name=".BootReceiver"
            android:enabled="true"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.BOOT_COMPLETED" />
            </intent-filter>
        </receiver>

        <service
            android:name=".AdbPairingService"
            android:exported="false"
            android:foregroundServiceType="shortService" />

        <service
            android:name=".WirelessAdbAccessibilityService"
            android:exported="false"
            android:label="@string/accessibility_service_label"
            android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
            <intent-filter>
                <action android:name="android.accessibilityservice.AccessibilityService" />
            </intent-filter>
            <meta-data
                android:name="android.accessibilityservice"
                android:resource="@xml/accessibility_service_config" />
        </service>

        <receiver
            android:name=".StopWorkReceiver"
            android:exported="false" />

        <activity
            android:name=".PackageInstallerActivity"
            android:enabled="false"
            android:exported="true"
            android:label="@string/package_installer_label">

            <!-- Standard APK view/install intents -->
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <action android:name="android.intent.action.INSTALL_PACKAGE" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="content" />
                <data android:scheme="file" />
                <data android:mimeType="application/vnd.android.package-archive" />
            </intent-filter>

            <!-- Split/bundle archive MIME types (.apks, .xapk, .apkm, .aspk, .zip) -->
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="content" />
                <data android:scheme="file" />
                <data android:mimeType="application/zip" />
                <data android:mimeType="application/x-zip-compressed" />
                <data android:mimeType="application/octet-stream" />
                <data android:mimeType="application/vnd.apkm" />
                <data android:mimeType="application/x-apks" />
                <data android:mimeType="application/x-xapk" />
                <data android:mimeType="application/xapk" />
            </intent-filter>

            <!-- Extension matching when file managers pass generic MIME types -->
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:scheme="content" />
                <data android:scheme="file" />
                <data android:host="*" />
                <data android:mimeType="*/*" />
                <data android:pathPattern=".*\\.apk" />
                <data android:pathPattern=".*\\..*\\.apk" />
                <data android:pathPattern=".*\\..*\\..*\\.apk" />
                <data android:pathPattern=".*\\.apks" />
                <data android:pathPattern=".*\\..*\\.apks" />
                <data android:pathPattern=".*\\..*\\..*\\.apks" />
                <data android:pathPattern=".*\\.xapk" />
                <data android:pathPattern=".*\\..*\\.xapk" />
                <data android:pathPattern=".*\\..*\\..*\\.xapk" />
                <data android:pathPattern=".*\\.apkm" />
                <data android:pathPattern=".*\\..*\\.apkm" />
                <data android:pathPattern=".*\\..*\\..*\\.apkm" />
                <data android:pathPattern=".*\\.aspk" />
                <data android:pathPattern=".*\\..*\\.aspk" />
                <data android:pathPattern=".*\\.apkb" />
                <data android:pathPattern=".*\\..*\\.apkb" />
            </intent-filter>

            <!-- Share sheet support for single or multiple APK/bundle files -->
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <action android:name="android.intent.action.SEND_MULTIPLE" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="application/vnd.android.package-archive" />
                <data android:mimeType="application/zip" />
                <data android:mimeType="application/x-zip-compressed" />
                <data android:mimeType="application/octet-stream" />
            </intent-filter>
        </activity>

        <service
            android:name=".PackageInstallService"
            android:exported="false"
            android:foregroundServiceType="shortService" />

        <receiver
            android:name=".PackageReplacedReceiver"
            android:exported="false">
            <intent-filter>
                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
            </intent-filter>
        </receiver>

        <receiver
            android:name=".SessionInstallResultReceiver"
            android:exported="false" />

        <activity
            android:name=".PairingSettingsActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <activity
            android:name=".InstallerSettingsActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <activity
            android:name=".AutomationWifiSettingsActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <activity
            android:name=".AdbShellActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <activity
            android:name=".AppManagerActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <activity
            android:name=".AppDetailActivity"
            android:exported="false"
            android:parentActivityName=".AppManagerActivity" />

        <activity
            android:name=".AdbLogsActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <service
            android:name=".SilentInstallBridgeService"
            android:exported="true">
            <intent-filter>
                <action android:name="anu.autotcpip.action.BIND_SILENT_INSTALLER" />
            </intent-filter>
        </service>

        <activity
            android:name=".DebuggingGuardActivity"
            android:exported="false"
            android:parentActivityName=".MainActivity" />

        <receiver
            android:name=".AccessibilityRestoreReceiver"
            android:exported="false" />
    </application>
</manifest>
EOF
echo "  [UPDATED] AndroidManifest.xml"

echo "==> Done! All audited core files updated cleanly."
