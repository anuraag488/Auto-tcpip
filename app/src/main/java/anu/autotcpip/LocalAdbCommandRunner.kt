package anu.autotcpip

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private const val OPEN_STREAM_TIMEOUT_MS = 8_000L
    private const val DEFAULT_CMD_TIMEOUT_MS = 25_000L
    private const val IDLE_CLOSE_MS = 45_000L
    private const val MAX_OUTPUT_CHARS = 512 * 1024

    private val SAFE_TOKEN_REGEX = Regex("""^[A-Za-z0-9._:+-]+$""")
    private val SAFE_MODE_REGEX = Regex("""^(allow|ignore|deny|default|foreground)$""", RegexOption.IGNORE_CASE)
    private val APPOPS_LINE_REGEX = Regex("""^(?:Uid mode:\s*)?([A-Za-z0-9_:.-]+):\s*([A-Za-z]+)(?:;.*)?$""")

    private val adbMutex = Mutex()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedShell: PersistentRunnerShell? = null

    @Volatile
    private var cachedEndpoint: String? = null

    @Volatile
    private var idleCloseJob: Job? = null

    private val cmdSeq = AtomicInteger(0)

    fun isConnectedToTcpip5555(): Boolean {
        val shell = cachedShell ?: return false
        val ep = cachedEndpoint ?: return false
        return shell.isAlive() && ep == "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
    }

    /**
     * Releases the cached persistent shell cleanly before another component
     * (such as AdbPackageInstaller or EnableTcpipWorker) uses the shared AdbConnectionManager.
     */
    fun releaseSession(context: Context? = null) {
        idleCloseJob?.cancel()
        idleCloseJob = null
        val prev = cachedShell
        cachedShell = null
        cachedEndpoint = null
        if (prev != null) {
            runCatching { prev.close() }
            if (context != null) {
                runCatching { AdbConnectionManager.getInstance(context.applicationContext).disconnect() }
            }
        }
    }

    private fun scheduleIdleClose(appContext: Context) {
        idleCloseJob?.cancel()
        idleCloseJob = sessionScope.launch {
            delay(IDLE_CLOSE_MS)
            if (adbMutex.tryLock()) {
                try {
                    if (cachedShell != null) {
                        AdbLogStore.logDebug(
                            appContext,
                            "Shell",
                            "idle-close",
                            "Closed idle persistent ADB shell (${cachedEndpoint ?: "ADB"})."
                        )
                        releaseSession(appContext)
                    }
                } finally {
                    adbMutex.unlock()
                }
            }
        }
    }

    private class PersistentRunnerShell(
        private val stream: AdbStream,
        val endpoint: String
    ) : Closeable {
        private val out = stream.openOutputStream()
        private val linesChannel = Channel<String>(capacity = Channel.UNLIMITED)
        private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val alive = AtomicBoolean(true)

        init {
            readerScope.launch {
                val input = stream.openInputStream()
                val lineBuf = ByteArrayOutputStream()
                val buf = ByteArray(4096)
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
                                val line = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                                lineBuf.reset()
                                linesChannel.trySend(line)
                            } else {
                                lineBuf.write(b)
                            }
                        }
                    }
                    if (lineBuf.size() > 0) {
                        linesChannel.trySend(lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r'))
                    }
                } catch (_: Throwable) {
                    // Closing linesChannel unblocks active receiver immediately
                } finally {
                    alive.set(false)
                    linesChannel.close()
                }
            }
        }

        fun isAlive(): Boolean = alive.get() && !stream.isClosed

        suspend fun execute(
            command: String,
            timeoutMs: Long
        ): ShellExecOutcome {
            val id = cmdSeq.getAndIncrement()
            val nonce = UUID.randomUUID().toString().substring(0, 6)
            val eofTag = "__ADB_EOF_${id}_${nonce}__"
            val donePrefix = "__ADB_DONE_${id}__:"

            // Drain any stray buffered lines from an earlier interrupted step
            while (linesChannel.tryReceive().getOrNull() != null) {
                // discard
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

            // Write on IO dispatcher; if pipe is broken, throw immediately so caller can reconnect & retry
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
                    if (totalChars < MAX_OUTPUT_CHARS) {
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
                collected.add("... [output truncated at ${MAX_OUTPUT_CHARS / 1024} KB]")
            }
            val output = collected.joinToString("\n")

            return when {
                exitCode != null -> ShellExecOutcome.Completed(exitCode, output)
                shellClosedEarly -> ShellExecOutcome.ShellDied(output)
                else -> ShellExecOutcome.TimedOut(output)
            }
        }

        override fun close() {
            alive.set(false)
            runCatching {
                if (!stream.isClosed) {
                    out.write("exit\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
            runCatching { stream.close() }
            readerScope.cancel()
            linesChannel.close()
        }
    }

    private sealed class ShellExecOutcome {
        data class Completed(val exitCode: Int, val output: String) : ShellExecOutcome()
        data class ShellDied(val partialOutput: String) : ShellExecOutcome()
        data class TimedOut(val partialOutput: String) : ShellExecOutcome()
    }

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
        AdbLogStore.installCrashHandler(appContext)

        adbMutex.withLock {
            idleCloseJob?.cancel()
            val manager = AdbConnectionManager.getInstance(appContext)
            var activeEndpoint: String? = cachedEndpoint

            try {
                var attempt = 0
                while (attempt < 2) {
                    attempt++
                    val reused = cachedShell?.isAlive() == true && manager.isConnected()
                    val shell = if (reused) {
                        cachedShell!!
                    } else {
                        tearDownSessionLocked(manager)
                        val opened = openFreshShellLocked(appContext, manager, source)
                            ?: run {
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
                        cachedShell = opened
                        cachedEndpoint = opened.endpoint
                        opened
                    }
                    activeEndpoint = shell.endpoint

                    val outcome = try {
                        shell.execute(trimmed, timeoutMs)
                    } catch (ioe: IOException) {
                        tearDownSessionLocked(manager)
                        if (reused && attempt == 1) {
                            AdbLogStore.logDebug(
                                appContext,
                                source,
                                trimmed,
                                "Stale cached ADB shell (${ioe.message}); reconnecting and retrying once...",
                                endpoint = activeEndpoint
                            )
                            continue
                        }
                        val reason = "${ioe.javaClass.simpleName}: ${ioe.message ?: "ADB shell write failed"}"
                        AdbLogStore.logShellCrash(
                            context = appContext,
                            source = source,
                            command = trimmed,
                            reason = reason,
                            exitCode = -1,
                            endpoint = activeEndpoint,
                            throwable = ioe
                        )
                        return@withLock AdbCommandResult(
                            success = false,
                            exitCode = -1,
                            output = reason,
                            endpointLabel = activeEndpoint,
                            shellCrashed = true
                        )
                    }

                    when (outcome) {
                        is ShellExecOutcome.TimedOut -> {
                            tearDownSessionLocked(manager)
                            val timeoutMsg = buildString {
                                if (outcome.partialOutput.isNotBlank()) {
                                    appendLine(outcome.partialOutput)
                                }
                                append("Command timed out after ${timeoutMs / 1000}s.")
                            }
                            AdbLogStore.logError(
                                context = appContext,
                                source = source,
                                command = trimmed,
                                output = timeoutMsg,
                                exitCode = 124,
                                endpoint = activeEndpoint
                            )
                            return@withLock AdbCommandResult(
                                success = false,
                                exitCode = 124,
                                output = timeoutMsg,
                                endpointLabel = activeEndpoint
                            )
                        }
                        is ShellExecOutcome.ShellDied -> {
                            tearDownSessionLocked(manager)
                            // If a previously cached idle shell closed before emitting anything, retry once cleanly
                            if (reused && attempt == 1 && outcome.partialOutput.isBlank()) {
                                AdbLogStore.logDebug(
                                    appContext,
                                    source,
                                    trimmed,
                                    "Cached ADB shell closed before output; reconnecting and retrying once...",
                                    endpoint = activeEndpoint
                                )
                                continue
                            }
                            val reason = "ADB shell terminated unexpectedly before command finished."
                            AdbLogStore.logShellCrash(
                                context = appContext,
                                source = source,
                                command = trimmed,
                                reason = reason,
                                partialOutput = outcome.partialOutput,
                                exitCode = -2,
                                endpoint = activeEndpoint
                            )
                            val displayOut = if (outcome.partialOutput.isNotBlank()) {
                                "${outcome.partialOutput}\n[SHELL CRASHED: $reason]"
                            } else {
                                "[SHELL CRASHED: $reason]"
                            }
                            return@withLock AdbCommandResult(
                                success = false,
                                exitCode = -2,
                                output = displayOut,
                                endpointLabel = activeEndpoint,
                                shellCrashed = true
                            )
                        }
                        is ShellExecOutcome.Completed -> {
                            scheduleIdleClose(appContext)
                            val exitCode = outcome.exitCode
                            val combinedOutput = outcome.output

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
                                    endpoint = activeEndpoint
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
                                    endpointLabel = activeEndpoint,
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
                                    endpoint = activeEndpoint
                                )
                            } else {
                                AdbLogStore.logError(
                                    context = appContext,
                                    source = source,
                                    command = trimmed,
                                    output = combinedOutput.ifBlank { "(no output)" },
                                    exitCode = exitCode,
                                    endpoint = activeEndpoint
                                )
                            }

                            return@withLock AdbCommandResult(
                                success = exitCode == 0,
                                exitCode = exitCode,
                                output = combinedOutput,
                                endpointLabel = activeEndpoint
                            )
                        }
                    }
                }

                // Unreachable fallback
                AdbCommandResult(false, -1, "ADB command failed after retry.", endpointLabel = activeEndpoint)
            } catch (e: CancellationException) {
                tearDownSessionLocked(manager)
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
                tearDownSessionLocked(manager)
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
            }
        }
    }

    private fun tearDownSessionLocked(manager: AbsAdbConnectionManager) {
        idleCloseJob?.cancel()
        idleCloseJob = null
        val prev = cachedShell
        cachedShell = null
        cachedEndpoint = null
        runCatching { prev?.close() }
        runCatching { manager.disconnect() }
    }

    private suspend fun openFreshShellLocked(
        appContext: Context,
        manager: AbsAdbConnectionManager,
        source: String
    ): PersistentRunnerShell? {
        val endpoint = connectLocalAdb(appContext, manager, source) ?: return null

        val openJob = sessionScope.async {
            runCatching { manager.openStream("exec:sh -s") }.getOrNull()
        }
        val adbStream = withTimeoutOrNull(OPEN_STREAM_TIMEOUT_MS) { openJob.await() }
        if (adbStream == null) {
            runCatching { manager.disconnect() }
            openJob.cancel()
            AdbLogStore.logError(
                appContext,
                source,
                "openStream(exec:sh -s)",
                "Timed out opening persistent ADB shell on $endpoint.",
                exitCode = 124,
                endpoint = endpoint
            )
            return null
        }

        AdbLogStore.logDebug(
            appContext,
            source,
            "openStream(exec:sh -s)",
            "Opened persistent ADB shell on $endpoint.",
            exitCode = 0,
            endpoint = endpoint
        )
        return PersistentRunnerShell(adbStream, endpoint)
    }

    private suspend fun connectWithWatchdog(
        manager: AbsAdbConnectionManager,
        timeoutMs: Long,
        block: () -> Boolean
    ): Boolean {
        val job = sessionScope.async {
            runCatching { block() }.getOrDefault(false) || manager.isConnected()
        }
        val ok = withTimeoutOrNull(timeoutMs) { job.await() }
        if (ok == true) return true
        // Unblock any hung socket connect/handshake immediately
        runCatching { manager.disconnect() }
        job.cancel()
        return false
    }

    private suspend fun connectLocalAdb(
        context: Context,
        manager: AbsAdbConnectionManager,
        source: String
    ): String? {
        if (AdbConnectionManager.isTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
            runCatching { manager.disconnect() }
            val ok = connectWithWatchdog(manager, CONNECT_TIMEOUT_MS) {
                manager.connect("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
            }
            if (ok) return "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
            AdbLogStore.logDebug(
                context,
                source,
                "connect 127.0.0.1:5555",
                "TCP 5555 probe open, but ADB handshake failed; checking Wireless ADB fallback."
            )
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
                AdbLogStore.logDebug(context, source, "adb_wifi_enabled=1", "Enabling Wireless Debugging for local ADB...")
                runCatching {
                    Settings.Global.putLong(context.contentResolver, "adb_allowed_connection_time", 0L)
                    Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                }
                delay(3_000L)
            }
        }

        runCatching { manager.disconnect() }
        val mdnsOk = connectWithWatchdog(manager, CONNECT_TIMEOUT_MS) {
            manager.autoConnect(context, 9_000L)
        }
        if (!mdnsOk) return null

        sendTcpipSafely(context, manager, AdbConnectionManager.DEFAULT_TCPIP_PORT)
        runCatching { manager.disconnect() }
        if (AdbConnectionManager.waitForTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT, 6_000L)) {
            val tcpOk = connectWithWatchdog(manager, CONNECT_TIMEOUT_MS) {
                manager.connect("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
            }
            if (tcpOk) return "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
        }

        val retryMdns = connectWithWatchdog(manager, CONNECT_TIMEOUT_MS) {
            manager.autoConnect(context, 8_000L)
        }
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
        if (!res.success && !res.adbUnavailable && !res.shellCrashed) {
            res = runShellCommand(context, "cmd appops get $pkg", 15_000L, source = "AppOps")
        }
        if (!res.success && !res.adbUnavailable && !res.shellCrashed) {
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
        if (!res.success && !res.adbUnavailable && !res.shellCrashed &&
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
        if (!res.success && !res.adbUnavailable && !res.shellCrashed) {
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
