package anu.autotcpip

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException

data class AdbCommandResult(
    val success: Boolean,
    val exitCode: Int,
    val output: String,
    val endpointLabel: String? = null,
    val adbUnavailable: Boolean = false,
    val shellCrashed: Boolean = false
)

object LocalAdbCommandRunner {

    private const val TAG = "LocalAdbCommandRunner"
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val DEFAULT_CMD_TIMEOUT_MS = 25_000L
    private const val EXIT_MARKER = "__ADB_EXIT_CODE__:"
    private const val MAX_OUTPUT_BYTES = 512 * 1024

    private val SAFE_TOKEN_REGEX = Regex("""^[A-Za-z0-9._:+-]+$""")
    private val SAFE_MODE_REGEX = Regex("""^(allow|ignore|deny|default|foreground)$""", RegexOption.IGNORE_CASE)
    private val APPOPS_LINE_REGEX = Regex("""^(?:Uid mode:\s*)?([A-Za-z0-9_:.-]+):\s*([A-Za-z]+)(?:;.*)?$""")

    private val adbMutex = Mutex()

    suspend fun runShellCommand(
        context: Context,
        command: String,
        timeoutMs: Long = DEFAULT_CMD_TIMEOUT_MS,
        source: String = "Shell"
    ): AdbCommandResult = withContext(Dispatchers.IO) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return@withContext AdbCommandResult(
                success = false,
                exitCode = -1,
                output = "Command is empty."
            )
        }

        val appContext = context.applicationContext
        adbMutex.withLock {
            val manager = AdbConnectionManager.getInstance(appContext)
            var stream: AdbStream? = null
            var activeEndpoint: String? = null
            try {
                val endpoint = connectLocalAdb(appContext, manager)
                if (endpoint == null) {
                    val msg = "Could not connect to local ADB (port 5555 or Wireless Debugging). Enable TCP/IP 5555 on the dashboard first."
                    AdbLogStore.logError(
                        context = appContext,
                        source = source,
                        command = trimmed,
                        output = msg,
                        exitCode = -1,
                        endpoint = null
                    )
                    return@withLock AdbCommandResult(
                        success = false,
                        exitCode = -1,
                        output = msg,
                        adbUnavailable = true
                    )
                }
                activeEndpoint = endpoint

                stream = withTimeoutOrNull(8_000L) {
                    manager.openStream("exec:sh -s")
                } ?: throw IOException("Timed out opening ADB shell on $endpoint.")

                val activeStream = stream
                val out = activeStream.openOutputStream()
                val payload = buildString {
                    append("(")
                    append(trimmed)
                    append(") 2>&1\n")
                    append("__rc=\$?\n")
                    append("printf '\\n__ADB_EXIT_''CODE__:%d\\n' \"\$__rc\"\n")
                    append("exit\n")
                }
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()

                val rawText = withTimeoutOrNull(timeoutMs) {
                    readBoundedStream(activeStream, MAX_OUTPUT_BYTES)
                }

                if (rawText == null) {
                    runCatching { activeStream.close() }
                    val timeoutMsg = "Command timed out after ${timeoutMs / 1000}s."
                    AdbLogStore.logError(
                        context = appContext,
                        source = source,
                        command = trimmed,
                        output = timeoutMsg,
                        exitCode = 124,
                        endpoint = endpoint
                    )
                    return@withLock AdbCommandResult(
                        success = false,
                        exitCode = 124,
                        output = timeoutMsg,
                        endpointLabel = endpoint
                    )
                }

                var exitCode: Int? = null
                val cleanLines = ArrayList<String>()
                var truncated = false
                for (line in rawText.lineSequence()) {
                    val cleanLine = line.trimEnd('\r')
                    if (cleanLine.startsWith(EXIT_MARKER)) {
                        exitCode = cleanLine.removePrefix(EXIT_MARKER).trim().toIntOrNull()
                    } else if (cleanLine.contains("__ADB_EXIT_''CODE__:")) {
                        continue
                    } else if (cleanLine == "__TRUNCATED__") {
                        truncated = true
                    } else {
                        cleanLines.add(cleanLine)
                    }
                }
                while (cleanLines.isNotEmpty() && cleanLines.last().isEmpty()) {
                    cleanLines.removeAt(cleanLines.size - 1)
                }
                if (truncated) {
                    cleanLines.add("... [output truncated at ${MAX_OUTPUT_BYTES / 1024} KB]")
                }

                val combinedOutput = cleanLines.joinToString("\n")

                // Missing exit marker means the shell process crashed or the ADB stream died mid-command
                if (exitCode == null) {
                    val reason = "ADB shell terminated unexpectedly before command finished (missing exit marker)."
                    AdbLogStore.logShellCrash(
                        context = appContext,
                        source = source,
                        command = trimmed,
                        reason = reason,
                        partialOutput = combinedOutput,
                        exitCode = -2,
                        endpoint = endpoint
                    )
                    val displayOut = if (combinedOutput.isNotBlank()) {
                        "$combinedOutput\n[SHELL CRASHED: $reason]"
                    } else {
                        "[SHELL CRASHED: $reason]"
                    }
                    return@withLock AdbCommandResult(
                        success = false,
                        exitCode = -2,
                        output = displayOut,
                        endpointLabel = endpoint,
                        shellCrashed = true
                    )
                }

                // Exit codes 129..255 indicate termination by signal (SIGSEGV, SIGABRT, SIGKILL, SIGPIPE, etc.)
                val signalName = AdbLogStore.signalNameForExitCode(exitCode)
                if (signalName != null) {
                    val reason = "Shell/command terminated by signal $signalName (exit code $exitCode)."
                    AdbLogStore.logShellCrash(
                        context = appContext,
                        source = source,
                        command = trimmed,
                        reason = reason,
                        partialOutput = combinedOutput,
                        exitCode = exitCode,
                        endpoint = endpoint
                    )
                    val displayOut = if (combinedOutput.isNotBlank()) {
                        "$combinedOutput\n[SHELL CRASHED: $reason]"
                    } else {
                        "[SHELL CRASHED: $reason]"
                    }
                    return@withLock AdbCommandResult(
                        success = false,
                        exitCode = exitCode,
                        output = displayOut,
                        endpointLabel = endpoint,
                        shellCrashed = true
                    )
                }

                if (exitCode == 0) {
                    AdbLogStore.logInfo(
                        context = appContext,
                        source = source,
                        command = trimmed,
                        output = combinedOutput.ifBlank { "(no output)" },
                        exitCode = 0,
                        endpoint = endpoint
                    )
                } else {
                    AdbLogStore.logError(
                        context = appContext,
                        source = source,
                        command = trimmed,
                        output = combinedOutput.ifBlank { "(no output)" },
                        exitCode = exitCode,
                        endpoint = endpoint
                    )
                }

                AdbCommandResult(
                    success = exitCode == 0,
                    exitCode = exitCode,
                    output = combinedOutput,
                    endpointLabel = endpoint
                )
            } catch (e: CancellationException) {
                runCatching { stream?.close() }
                AdbLogStore.logWarn(
                    context = appContext,
                    source = source,
                    command = trimmed,
                    output = "Command cancelled by user.",
                    exitCode = 130,
                    endpoint = activeEndpoint
                )
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "ADB command failed: ${e.message}")
                val reason = "${e.javaClass.simpleName}: ${e.message ?: "ADB shell stream error"}"
                AdbLogStore.logShellCrash(
                    context = appContext,
                    source = source,
                    command = trimmed,
                    reason = reason,
                    exitCode = -1,
                    endpoint = activeEndpoint,
                    throwable = e
                )
                AdbCommandResult(
                    success = false,
                    exitCode = -1,
                    output = reason,
                    endpointLabel = activeEndpoint,
                    shellCrashed = true
                )
            } finally {
                runCatching { stream?.close() }
                runCatching { manager.disconnect() }
            }
        }
    }

    suspend fun setPackageEnabled(
        context: Context,
        packageName: String,
        enable: Boolean
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        return if (enable) {
            val res = runShellCommand(context, "pm enable --user 0 $pkg", 15_000L, source = "AppManager")
            if (!res.success && !res.adbUnavailable &&
                res.output.contains("unknown option", ignoreCase = true)
            ) {
                runShellCommand(context, "pm enable $pkg", 15_000L, source = "AppManager")
            } else {
                res
            }
        } else {
            runShellCommand(context, "pm disable-user --user 0 $pkg", 15_000L, source = "AppManager")
        }
    }

    suspend fun setRuntimePermission(
        context: Context,
        packageName: String,
        permission: String,
        grant: Boolean
    ): AdbCommandResult {
        val pkg = packageName.trim()
        val perm = permission.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg) || !SAFE_TOKEN_REGEX.matches(perm)) {
            return AdbCommandResult(false, -1, "Invalid package or permission name.")
        }
        val action = if (grant) "grant" else "revoke"
        val res = runShellCommand(context, "pm $action --user 0 $pkg $perm", 15_000L, source = "Permissions")
        return if (!res.success && !res.adbUnavailable &&
            res.output.contains("unknown option", ignoreCase = true)
        ) {
            runShellCommand(context, "pm $action $pkg $perm", 15_000L, source = "Permissions")
        } else {
            res
        }
    }

    suspend fun getAppOps(
        context: Context,
        packageName: String
    ): Pair<AdbCommandResult, Map<String, String>> {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg") to emptyMap()
        }
        var res = runShellCommand(context, "cmd appops get --user 0 $pkg", 15_000L, source = "AppOps")
        if (!res.success && !res.adbUnavailable) {
            res = runShellCommand(context, "cmd appops get $pkg", 15_000L, source = "AppOps")
        }
        if (!res.success && !res.adbUnavailable) {
            res = runShellCommand(context, "appops get $pkg", 15_000L, source = "AppOps")
        }
        val parsed = if (res.success) parseAppOpsOutput(res.output) else emptyMap()
        return res to parsed
    }

    suspend fun setAppOpMode(
        context: Context,
        packageName: String,
        opName: String,
        mode: String
    ): AdbCommandResult {
        val pkg = packageName.trim()
        val op = opName.trim()
        val cleanMode = mode.trim().lowercase()
        if (!SAFE_TOKEN_REGEX.matches(pkg) || !SAFE_TOKEN_REGEX.matches(op)) {
            return AdbCommandResult(false, -1, "Invalid package or AppOp name.")
        }
        if (!SAFE_MODE_REGEX.matches(cleanMode)) {
            return AdbCommandResult(false, -1, "Invalid AppOp mode: $mode")
        }
        var res = runShellCommand(context, "cmd appops set --user 0 $pkg $op $cleanMode", 15_000L, source = "AppOps")
        if (!res.success && !res.adbUnavailable &&
            res.output.contains("unknown", ignoreCase = true)
        ) {
            res = runShellCommand(context, "appops set $pkg $op $cleanMode", 15_000L, source = "AppOps")
        }
        return res
    }

    suspend fun resetAppOps(
        context: Context,
        packageName: String
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        var res = runShellCommand(context, "cmd appops reset --user 0 $pkg", 15_000L, source = "AppOps")
        if (!res.success && !res.adbUnavailable) {
            res = runShellCommand(context, "appops reset $pkg", 15_000L, source = "AppOps")
        }
        return res
    }

    fun parseAppOpsOutput(output: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("No operations", ignoreCase = true)) continue
            val m = APPOPS_LINE_REGEX.matchEntire(line) ?: continue
            val opName = m.groupValues[1].trim()
            val mode = m.groupValues[2].trim().lowercase()
            val isUidMode = line.startsWith("Uid mode:")
            if (!isUidMode || !result.containsKey(opName)) {
                result[opName] = mode
            }
        }
        return result
    }

    private fun readBoundedStream(stream: AdbStream, maxBytes: Int): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        val input = stream.openInputStream()
        var total = 0
        var truncated = false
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
                if (total < maxBytes) {
                    val toWrite = minOf(read, maxBytes - total)
                    baos.write(buf, 0, toWrite)
                    total += toWrite
                    if (toWrite < read) truncated = true
                } else {
                    truncated = true
                }
            }
        }
        val text = baos.toString(Charsets.UTF_8.name())
        return if (truncated) "$text\n__TRUNCATED__" else text
    }

    private suspend fun connectLocalAdb(
        context: Context,
        manager: AbsAdbConnectionManager
    ): String? {
        if (AdbConnectionManager.isTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
            runCatching { manager.disconnect() }
            val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                runCatching {
                    manager.connect("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
                }.getOrDefault(false) || manager.isConnected()
            } ?: false
            if (ok) return "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
            runCatching { manager.disconnect() }
        }

        if (!AdbConnectionManager.isPaired(context) ||
            !AdbConnectionManager.isWifiConnected(context) ||
            !AdbConnectionManager.hasLocalNetworkPermission(context)
        ) {
            return null
        }

        if (AdbConnectionManager.hasWriteSecureSettings(context)) {
            val wirelessOn = runCatching {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
            }.getOrDefault(false)
            if (!wirelessOn) {
                runCatching {
                    Settings.Global.putLong(context.contentResolver, "adb_allowed_connection_time", 0L)
                    Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                }
                delay(3_000L)
            }
        }

        runCatching { manager.disconnect() }
        val mdnsOk = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            runCatching { manager.autoConnect(context, 9_000L) }.getOrDefault(false) || manager.isConnected()
        } ?: false
        if (!mdnsOk) {
            runCatching { manager.disconnect() }
            return null
        }

        sendTcpipSafely(context, manager, AdbConnectionManager.DEFAULT_TCPIP_PORT)
        runCatching { manager.disconnect() }
        if (AdbConnectionManager.waitForTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT, 6_000L)) {
            val tcpOk = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                runCatching {
                    manager.connect("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
                }.getOrDefault(false) || manager.isConnected()
            } ?: false
            if (tcpOk) return "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
        }

        val retryMdns = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            runCatching { manager.autoConnect(context, 8_000L) }.getOrDefault(false) || manager.isConnected()
        } ?: false
        return if (retryMdns) "Wireless ADB (mDNS)" else null
    }

    private suspend fun sendTcpipSafely(
        context: Context,
        manager: AbsAdbConnectionManager,
        port: Int
    ) = coroutineScope {
        var streamRef: AdbStream? = null
        val job = async(Dispatchers.IO) {
            runCatching {
                val s = manager.openStream("tcpip:$port")
                streamRef = s
                s.use { AdbConnectionManager.readStreamText(it) }
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 3_000L
        while (job.isActive && SystemClock.elapsedRealtime() < deadline) {
            delay(250L)
            if (AdbConnectionManager.isTcpipPortOpen(context, port, timeoutMs = 200)) break
        }
        if (job.isActive) {
            runCatching { streamRef?.close() }
            runCatching { manager.disconnect() }
            job.cancel()
        }
    }

    val COMMON_APPOPS: List<String> = listOf(
        "RUN_IN_BACKGROUND",
        "RUN_ANY_IN_BACKGROUND",
        "WAKE_LOCK",
        "START_FOREGROUND",
        "POST_NOTIFICATION",
        "SYSTEM_ALERT_WINDOW",
        "WRITE_SETTINGS",
        "REQUEST_INSTALL_PACKAGES",
        "MANAGE_EXTERNAL_STORAGE",
        "ACCESS_RESTRICTED_SETTINGS",
        "GET_USAGE_STATS",
        "READ_CLIPBOARD",
        "WRITE_CLIPBOARD",
        "COARSE_LOCATION",
        "FINE_LOCATION",
        "MONITOR_LOCATION",
        "MONITOR_HIGH_POWER_LOCATION",
        "MOCK_LOCATION",
        "CAMERA",
        "RECORD_AUDIO",
        "READ_CONTACTS",
        "WRITE_CONTACTS",
        "READ_CALL_LOG",
        "READ_SMS",
        "SEND_SMS",
        "READ_EXTERNAL_STORAGE",
        "WRITE_EXTERNAL_STORAGE",
        "READ_MEDIA_IMAGES",
        "READ_MEDIA_VIDEO",
        "READ_MEDIA_AUDIO",
        "PROJECT_MEDIA",
        "PICTURE_IN_PICTURE",
        "SCHEDULE_EXACT_ALARM",
        "TURN_SCREEN_ON",
        "VIBRATE",
        "TAKE_AUDIO_FOCUS",
        "TAKE_MEDIA_BUTTONS",
        "BLUETOOTH_SCAN",
        "BLUETOOTH_CONNECT",
        "NEARBY_WIFI_DEVICES",
        "BODY_SENSORS",
        "ACTIVITY_RECOGNITION",
        "AUTO_REVOKE_PERMISSIONS_IF_UNUSED",
        "LEGACY_STORAGE",
        "NO_ISOLATED_STORAGE",
        "LOADER_USAGE_STATS",
        "QUERY_ALL_PACKAGES"
    )
}
