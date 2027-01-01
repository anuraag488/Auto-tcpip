package anu.autotcpip

import android.content.Context
import android.os.Build
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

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

    /** Coroutine-scoped reentrancy marker so nested calls on the same coroutine never deadlock on adbMutex. */
    private object AdbLockHeld : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<AdbLockHeld>
    }

    private val adbMutex = Mutex()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedShell: AdbShellSession? = null

    @Volatile
    private var cachedEndpoint: String? = null

    @Volatile
    private var idleCloseJob: Job? = null

    fun isConnectedToTcpip5555(): Boolean {
        val shell = cachedShell ?: return false
        val ep = cachedEndpoint ?: return false
        return shell.isAlive() && ep == "127.0.0.1:${AdbConnectionManager.DEFAULT_TCPIP_PORT}"
    }

    fun invalidateCachedSessionAsync(context: Context) {
        if (cachedShell == null) return
        val appContext = context.applicationContext
        sessionScope.launch {
            if (adbMutex.tryLock()) {
                try {
                    if (cachedShell != null) {
                        tearDownSessionLocked(AdbConnectionManager.getInstance(appContext))
                    }
                } finally {
                    adbMutex.unlock()
                }
            }
        }
    }

    private suspend fun <T> withAdbLock(block: suspend () -> T): T {
        if (coroutineContext[AdbLockHeld.Key] != null) {
            return block()
        }
        return adbMutex.withLock {
            withContext(AdbLockHeld) {
                block()
            }
        }
    }

    /**
     * Serializes exclusive access to the singleton AdbConnectionManager across
     * AdbPackageInstaller, EnableTcpipWorker, PairingSettingsActivity, and LocalAdbCommandRunner.
     * Tears down any cached persistent shell before yielding, preventing concurrent disconnects.
     */
    suspend fun <T> withExclusiveAdbAccess(
        context: Context,
        block: suspend () -> T
    ): T {
        val appContext = context.applicationContext
        return withAdbLock {
            tearDownSessionLocked(
                manager = if (cachedShell != null) AdbConnectionManager.getInstance(appContext) else null
            )
            block()
        }
    }

    private fun tearDownSessionLocked(manager: AbsAdbConnectionManager?) {
        idleCloseJob?.cancel()
        idleCloseJob = null
        val prev = cachedShell
        cachedShell = null
        cachedEndpoint = null
        runCatching { prev?.close() }
        if (manager != null) {
            runCatching { manager.disconnect() }
        }
    }

    private fun scheduleIdleClose(appContext: Context) {
        idleCloseJob?.cancel()
        idleCloseJob = sessionScope.launch {
            delay(IDLE_CLOSE_MS)
            if (adbMutex.tryLock()) {
                try {
                    val ep = cachedEndpoint
                    if (cachedShell != null) {
                        tearDownSessionLocked(AdbConnectionManager.getInstance(appContext))
                        AdbLogStore.logDebug(
                            appContext,
                            "Shell",
                            "idle-close",
                            "Closed idle persistent ADB shell (${ep ?: "ADB"})."
                        )
                    }
                } finally {
                    adbMutex.unlock()
                }
            }
        }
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

        withAdbLock {
            idleCloseJob?.cancel()
            val manager = AdbConnectionManager.getInstance(appContext)
            var activeEndpoint: String? = cachedEndpoint

            try {
                var attempt = 0
                while (attempt < 2) {
                    attempt++
                    val existingShell = cachedShell
                    val reused = existingShell != null && existingShell.isAlive() && manager.isConnected()
                    val shell = if (reused) {
                        existingShell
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
                                return@withAdbLock AdbCommandResult(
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
                        shell.executeWithExitCode(trimmed, timeoutMs, MAX_OUTPUT_CHARS)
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
                        return@withAdbLock AdbCommandResult(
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
                            return@withAdbLock AdbCommandResult(
                                success = false,
                                exitCode = 124,
                                output = timeoutMsg,
                                endpointLabel = activeEndpoint
                            )
                        }
                        is ShellExecOutcome.ShellDied -> {
                            tearDownSessionLocked(manager)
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
                            return@withAdbLock AdbCommandResult(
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
                                return@withAdbLock AdbCommandResult(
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

                            return@withAdbLock AdbCommandResult(
                                success = exitCode == 0,
                                exitCode = exitCode,
                                output = combinedOutput,
                                endpointLabel = activeEndpoint
                            )
                        }
                    }
                }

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

    private suspend fun openFreshShellLocked(
        appContext: Context,
        manager: AbsAdbConnectionManager,
        source: String
    ): AdbShellSession? {
        val endpointObj = AdbConnectionManager.connectLocalAdb(
            context = appContext,
            manager = manager,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            mdnsTimeoutMs = 9_000L,
            wifiEnableDelayMs = 250L,
            tcpipWaitTimeoutMs = 6_000L,
            onStep = { step -> AdbLogStore.logDebug(appContext, source, "connectLocalAdb", step) }
        ) ?: return null
        val endpoint = endpointObj.describe()

        val adbStream = AdbConnectionManager.openStreamWithTimeout(
            manager = manager,
            service = "exec:sh -s",
            timeoutMs = OPEN_STREAM_TIMEOUT_MS
        )
        if (adbStream == null) {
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
        return AdbShellSession(adbStream, endpoint)
    }

    private fun checkPackageCommandOutput(res: AdbCommandResult): AdbCommandResult {
        if (!res.success) return res
        val trimmed = res.output.trim()
        val failed = trimmed.equals("Failed", ignoreCase = true) ||
            trimmed.startsWith("Failure", ignoreCase = true) ||
            trimmed.lineSequence().any { it.trim().startsWith("Failure", ignoreCase = true) }
        return if (failed) {
            res.copy(success = false, exitCode = if (res.exitCode == 0) 1 else res.exitCode)
        } else {
            res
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
        val cmd = if (enable) "pm enable --user 0 $pkg" else "pm disable-user --user 0 $pkg"
        return runShellCommand(context, cmd, 15_000L, source = "AppManager")
    }

    suspend fun forceStopPackage(
        context: Context,
        packageName: String
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        return runShellCommand(context, "am force-stop $pkg", 15_000L, source = "AppManager")
    }

    suspend fun clearPackageCache(
        context: Context,
        packageName: String
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return AdbCommandResult(
                success = false,
                exitCode = -1,
                output = "Cache-only clear via ADB requires Android 14 (API 34) or higher."
            )
        }
        val res = runShellCommand(context, "pm clear --cache-only --user 0 $pkg", 15_000L, source = "AppManager")
        return checkPackageCommandOutput(res)
    }

    suspend fun clearPackageData(
        context: Context,
        packageName: String
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        val res = runShellCommand(context, "pm clear --user 0 $pkg", 20_000L, source = "AppManager")
        return checkPackageCommandOutput(res)
    }

    suspend fun uninstallPackageForUser0(
        context: Context,
        packageName: String,
        keepData: Boolean = false
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        val flags = if (keepData) "-k --user 0" else "--user 0"
        val res = runShellCommand(context, "pm uninstall $flags $pkg", 25_000L, source = "AppManager")
        return checkPackageCommandOutput(res)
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
        return runShellCommand(context, "pm $action --user 0 $pkg $perm", 15_000L, source = "Permissions")
    }

    suspend fun getAppOps(
        context: Context,
        packageName: String
    ): Pair<AdbCommandResult, Map<String, String>> {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg") to emptyMap()
        }
        val res = runShellCommand(context, "cmd appops get --user 0 $pkg", 15_000L, source = "AppOps")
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
        return runShellCommand(context, "cmd appops set --user 0 $pkg $op $cleanMode", 15_000L, source = "AppOps")
    }

    suspend fun resetAppOps(
        context: Context,
        packageName: String
    ): AdbCommandResult {
        val pkg = packageName.trim()
        if (!SAFE_TOKEN_REGEX.matches(pkg)) {
            return AdbCommandResult(false, -1, "Invalid package name: $pkg")
        }
        return runShellCommand(context, "cmd appops reset --user 0 $pkg", 15_000L, source = "AppOps")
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
