package anu.autotcpip

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class AdbLogEntry(
    val timestampMs: Long,
    val level: String,      // INFO, WARN, ERROR, CRASH
    val source: String,     // Shell, Installer, AppManager, Permissions, AppOps, TcpipWorker, AppCrash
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

    const val LEVEL_INFO = "INFO"
    const val LEVEL_WARN = "WARN"
    const val LEVEL_ERROR = "ERROR"
    const val LEVEL_CRASH = "CRASH"

    private const val TAG = "AdbLogStore"
    private const val LOG_FILE_NAME = "adb_logs.json"
    private const val MAX_ENTRIES = 100
    private const val MAX_OUTPUT_CHARS = 8_000

    private val fileLock = Any()
    private val crashHandlerInstalled = AtomicBoolean(false)

    fun installCrashHandler(context: Context) {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stack = sw.toString()
                val source = if (stack.contains("AdbShellActivity") || stack.contains("LocalAdbCommandRunner")) {
                    "Shell"
                } else if (stack.contains("AdbPackageInstaller") || stack.contains("PackageInstall")) {
                    "Installer"
                } else {
                    "AppCrash"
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

        synchronized(fileLock) {
            runCatching {
                val current = readEntriesLocked(appContext).toMutableList()
                current.add(0, entry)
                while (current.size > MAX_ENTRIES) {
                    current.removeAt(current.size - 1)
                }
                writeEntriesLocked(appContext, current)
            }.onFailure { err ->
                Log.w(TAG, "Failed writing ADB log entry: ${err.message}")
            }
        }
    }

    fun getEntries(context: Context): List<AdbLogEntry> {
        val appContext = context.applicationContext
        return synchronized(fileLock) {
            readEntriesLocked(appContext)
        }
    }

    fun getStats(context: Context): AdbLogStats {
        val entries = getEntries(context)
        val crashes = entries.count { it.level == LEVEL_CRASH }
        val errors = entries.count { it.level == LEVEL_ERROR }
        return AdbLogStats(total = entries.size, errors = errors, crashes = crashes)
    }

    fun clear(context: Context) {
        val appContext = context.applicationContext
        synchronized(fileLock) {
            runCatching {
                File(appContext.filesDir, LOG_FILE_NAME).delete()
                File(appContext.filesDir, "$LOG_FILE_NAME.tmp").delete()
            }
        }
    }

    fun formatTimestamp(tsMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return sdf.format(Date(tsMs))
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

    fun formatAllForClipboard(entries: List<AdbLogEntry>): String {
        return entries.joinToString("\n\n----------------------------------------\n\n") {
            formatEntryText(it)
        }
    }

    private fun readEntriesLocked(context: Context): List<AdbLogEntry> {
        val file = File(context.filesDir, LOG_FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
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

    private fun writeEntriesLocked(context: Context, entries: List<AdbLogEntry>) {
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
        val target = File(context.filesDir, LOG_FILE_NAME)
        val tmp = File(context.filesDir, "$LOG_FILE_NAME.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(arr.toString(), Charsets.UTF_8)
            runCatching { tmp.delete() }
        }
    }
}
