package anu.autotcpip.installer

import android.content.Context
import android.os.Build
import android.util.Log
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AdbLogStore
import anu.autotcpip.AdbPackageInstaller
import anu.autotcpip.AdbShellSession
import anu.autotcpip.AppPrefs
import anu.autotcpip.DebuggingGuardManager
import anu.autotcpip.InstallOptions
import anu.autotcpip.InstallResult
import anu.autotcpip.LocalAdbEndpoint
import anu.autotcpip.PreparedPackageBundle
import anu.autotcpip.readSelfVersionLabel
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.coroutines.coroutineContext

internal object AdbInstallSessionCoordinator {

    private const val TAG = "AdbInstallSession"
    private const val CONNECT_TIMEOUT_MS = 12_000L
    private const val STEP_TIMEOUT_MS = 30_000L
    private const val STREAM_INACTIVITY_TIMEOUT_MS = 45_000L
    private const val COMMIT_TIMEOUT_MS = 120_000L

    private val SESSION_ID_REGEX = Regex("""\[(\d+)]""")

    suspend fun installBundleInternal(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit,
        isBackgroundInstall: Boolean = false,
        restoreUsbDebugIfOriginallyOff: Boolean = true
    ): InstallResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val apksToInstall = if (options.installAllSplits) bundle.allApks else bundle.filteredApks
        if (apksToInstall.isEmpty()) {
            return@withContext InstallResult(false, bundle.packageName, "No APK files selected for installation.")
        }

        val usbDebugWasEnabled = AdbConnectionManager.isAdbEnabled(appContext)
        val shouldRestoreUsbDebug = restoreUsbDebugIfOriginallyOff && !usbDebugWasEnabled

        if (isBackgroundInstall && !usbDebugWasEnabled) {
            val activeGuardedPkg = DebuggingGuardManager.getActiveGuardedForegroundPackage(appContext)
            if (activeGuardedPkg != null) {
                val msg = "Skipped ADB install: USB debugging is off while guarded app '$activeGuardedPkg' is in the foreground."
                onLog(msg)
                AdbLogStore.logInfo(
                    appContext,
                    "Installer",
                    "skip ADB (${bundle.packageName ?: bundle.displayTitle})",
                    msg,
                    exitCode = 0
                )
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = msg,
                    adbUnavailable = true
                )
            }
        }

        val totalBytes = apksToInstall.sumOf { it.sizeBytes } + bundle.obbFiles.sumOf { it.sizeBytes }
        var streamedSoFar = 0L

        val manager = AdbConnectionManager.getInstance(appContext)
        var endpoint: LocalAdbEndpoint? = null
        var shell: AdbShellSession? = null
        var sessionId: String? = null
        var selfUpdateDetached = false

        suspend fun openPersistentShell(targetEndpoint: LocalAdbEndpoint): AdbShellSession {
            val adbStream = AdbConnectionManager.openStreamWithTimeout(
                manager = manager,
                service = "exec:sh -s",
                timeoutMs = STEP_TIMEOUT_MS
            ) ?: throw IOException("Timed out opening exec:sh -s on ${targetEndpoint.describe()}.")
            return AdbShellSession(adbStream, targetEndpoint.describe())
        }

        return@withContext try {
            onProgress(2, "Connecting to local ADB...")
            val readyEndpoint = AdbConnectionManager.connectLocalAdb(
                context = appContext,
                manager = manager,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                mdnsTimeoutMs = 10_000L,
                wifiEnableDelayMs = 900L,
                tcpipWaitTimeoutMs = 8_000L,
                notifyGuardExternalReenable = !shouldRestoreUsbDebug,
                onStep = onLog
            ) ?: return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "Could not connect to local ADB (port 5555 or Wireless Debugging). Open the app and enable tcpip 5555 first.",
                adbUnavailable = true
            ).also {
                AdbLogStore.logError(
                    appContext,
                    "Installer",
                    "connect ADB (${bundle.packageName ?: bundle.displayTitle})",
                    it.message
                )
            }
            endpoint = readyEndpoint
            onProgress(5, "Creating install session...")
            val createCmd = buildInstallCreateCommand(options, apksToInstall.sumOf { it.sizeBytes })
            onLog("> $createCmd")

            var activeEndpoint = readyEndpoint
            val createOutput = try {
                val opened = openPersistentShell(activeEndpoint)
                shell = opened
                opened.runCommand(createCmd, STEP_TIMEOUT_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (firstErr: Exception) {
                if (activeEndpoint is LocalAdbEndpoint.Tcp) {
                    onLog("Failed on ${activeEndpoint.describe()} (${firstErr.message}); retrying via Wireless ADB (mDNS)...")
                    runCatching { shell?.close() }
                    shell = null
                    runCatching { manager.disconnect() }
                    if (!AdbConnectionManager.connectToEndpoint(appContext, manager, LocalAdbEndpoint.AutoMdns, CONNECT_TIMEOUT_MS, 10_000L)) {
                        throw firstErr
                    }
                    activeEndpoint = LocalAdbEndpoint.AutoMdns
                    endpoint = activeEndpoint
                    val opened = openPersistentShell(activeEndpoint)
                    shell = opened
                    opened.runCommand(createCmd, STEP_TIMEOUT_MS)
                } else {
                    throw firstErr
                }
            }

            onLog(createOutput.ifEmpty { "(no output)" })

            val match = SESSION_ID_REGEX.find(createOutput)
            val parsedSessionId = match?.groupValues?.getOrNull(1)
            sessionId = parsedSessionId
            if (parsedSessionId.isNullOrEmpty() || !createOutput.contains("Success", ignoreCase = true)) {
                AdbLogStore.logError(
                    appContext,
                    "Installer",
                    createCmd,
                    createOutput.ifEmpty { "empty response" },
                    exitCode = 1,
                    endpoint = activeEndpoint.describe()
                )
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = "Failed to create install session: ${createOutput.ifEmpty { "empty response" }}"
                )
            }

            AdbLogStore.logDebug(appContext, "Installer", createCmd, createOutput, exitCode = 0, endpoint = activeEndpoint.describe())
            val activeShell = shell ?: error("ADB shell unavailable")

            for ((idx, item) in apksToInstall.withIndex()) {
                coroutineContext.ensureActive()
                if (item.sizeBytes <= 0L) {
                    abandonSessionQuietly(activeShell, parsedSessionId)
                    sessionId = null
                    return@withContext InstallResult(
                        success = false,
                        packageName = bundle.packageName,
                        message = "APK entry ${item.sourceLabel} is empty (0 bytes)."
                    )
                }
                val label = "${item.sourceLabel} (${AdbPackageInstaller.formatBytes(item.sizeBytes)})"
                onLog("Streaming [${idx + 1}/${apksToInstall.size}] $label...")
                var lastReportedPct = -1

                val writeCmd = "cmd package install-write -S ${item.sizeBytes} $parsedSessionId ${item.splitName} -"
                val writeResponse = activeShell.runStreamCommand(
                    command = writeCmd,
                    expectedSize = item.sizeBytes,
                    openInputStream = { item.openInputStream(appContext, bundle.zipArchive) },
                    inactivityTimeoutMs = STREAM_INACTIVITY_TIMEOUT_MS
                ) { delta ->
                    streamedSoFar += delta
                    val pct = if (totalBytes > 0L) {
                        (5 + ((streamedSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                    } else {
                        50
                    }
                    if (pct != lastReportedPct) {
                        lastReportedPct = pct
                        onProgress(pct, "Streaming [${idx + 1}/${apksToInstall.size}] ${item.sourceLabel} ($pct%)...")
                    }
                }
                onLog(writeResponse.ifEmpty { "(no output)" })

                if (!writeResponse.contains("Success", ignoreCase = true)) {
                    AdbLogStore.logError(
                        appContext,
                        "Installer",
                        writeCmd,
                        writeResponse.ifEmpty { "empty response" },
                        exitCode = 1,
                        endpoint = activeEndpoint.describe()
                    )
                    abandonSessionQuietly(activeShell, parsedSessionId)
                    sessionId = null
                    return@withContext InstallResult(
                        success = false,
                        packageName = bundle.packageName,
                        message = "Failed streaming ${item.sourceLabel}: ${writeResponse.ifEmpty { "empty response" }}"
                    )
                }
            }

            if (bundle.obbFiles.isNotEmpty() && bundle.zipArchive != null) {
                for ((idx, obb) in bundle.obbFiles.withIndex()) {
                    coroutineContext.ensureActive()
                    val expectedPkg = bundle.packageName?.takeIf { it.isNotBlank() }
                    if (expectedPkg != null && !obb.packageName.equals(expectedPkg, ignoreCase = true)) {
                        val skipMsg = "Skipped OBB ${obb.fileName}: target '${obb.packageName}' does not match APK package '$expectedPkg'."
                        onLog(skipMsg)
                        AdbLogStore.logWarn(appContext, "Installer", "skip OBB ${obb.fileName}", skipMsg, endpoint = activeEndpoint.describe())
                        continue
                    }
                    if (!PackageBundlePreparer.SAFE_PKG_REGEX.matches(obb.packageName) ||
                        !PackageBundlePreparer.SAFE_OBB_NAME_REGEX.matches(obb.fileName)
                    ) {
                        val skipMsg = "Skipped OBB with unsafe path component: ${obb.packageName}/${obb.fileName}"
                        onLog(skipMsg)
                        AdbLogStore.logWarn(appContext, "Installer", "skip unsafe OBB", skipMsg, endpoint = activeEndpoint.describe())
                        continue
                    }
                    onLog("Copying OBB [${idx + 1}/${bundle.obbFiles.size}] ${obb.fileName} (${AdbPackageInstaller.formatBytes(obb.sizeBytes)})...")
                    val dirPath = "/sdcard/Android/obb/${obb.packageName}"
                    val destPath = "$dirPath/${obb.fileName}"
                    activeShell.runCommand("mkdir -p '$dirPath'", STEP_TIMEOUT_MS)
                    var lastObbPct = -1
                    val obbCmd = "head -c ${obb.sizeBytes} > '$destPath' && echo OK"
                    val obbResponse = activeShell.runStreamCommand(
                        command = obbCmd,
                        expectedSize = obb.sizeBytes,
                        openInputStream = { bundle.zipArchive.openEntry(obb.zipEntry) },
                        inactivityTimeoutMs = STREAM_INACTIVITY_TIMEOUT_MS
                    ) { delta ->
                        streamedSoFar += delta
                        val pct = if (totalBytes > 0L) {
                            (5 + ((streamedSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                        } else {
                            88
                        }
                        if (pct != lastObbPct) {
                            lastObbPct = pct
                            onProgress(pct, "Copying OBB ${obb.fileName} ($pct%)...")
                        }
                    }
                    onLog("OBB result: ${obbResponse.ifEmpty { "(no output)" }}")
                    if (obbResponse.contains("OK")) {
                        AdbLogStore.logDebug(appContext, "Installer", "copy OBB ${obb.fileName}", obbResponse, endpoint = activeEndpoint.describe())
                    } else {
                        AdbLogStore.logWarn(appContext, "Installer", "copy OBB ${obb.fileName}", obbResponse.ifEmpty { "(no output)" }, endpoint = activeEndpoint.describe())
                    }
                }
            }

            val isSelfUpdate = !bundle.packageName.isNullOrBlank() &&
                bundle.packageName.equals(appContext.packageName, ignoreCase = true)

            if (isSelfUpdate) {
                onProgress(95, "Detaching self-update commit...")
                val prevVer = appContext.readSelfVersionLabel()
                AppPrefs.markSelfUpdatePending(appContext, prevVer)

                val postCommitRestore = if (shouldRestoreUsbDebug) {
                    "; settings put global adb_enabled 0"
                } else {
                    ""
                }
                val detachedCommitCmd =
                    "if command -v setsid >/dev/null 2>&1; then " +
                        "setsid sh -c 'trap \"\" HUP PIPE; sleep 1; cmd package install-commit $parsedSessionId$postCommitRestore' </dev/null >/dev/null 2>&1 & " +
                        "else (trap '' HUP PIPE; sleep 1; cmd package install-commit $parsedSessionId$postCommitRestore) </dev/null >/dev/null 2>&1 & fi; " +
                        "echo DETACHED"

                onLog("Self-update detected (${appContext.packageName}); detaching install-commit $parsedSessionId...")
                val detachOut = activeShell.runCommand(detachedCommitCmd, STEP_TIMEOUT_MS)
                onLog(detachOut.ifEmpty { "(no output)" })

                val detached = detachOut.contains("DETACHED", ignoreCase = true)
                AdbLogStore.append(
                    appContext,
                    if (detached) AdbLogStore.LEVEL_INFO else AdbLogStore.LEVEL_ERROR,
                    "Installer",
                    "detached install-commit $parsedSessionId (${bundle.packageName})",
                    if (detached) 0 else 1,
                    activeEndpoint.describe(),
                    detachOut.ifEmpty { "(no output)" }
                )
                if (detached) {
                    sessionId = null
                    selfUpdateDetached = true
                    onProgress(100, "Finalizing self-update...")
                    return@withContext InstallResult(
                        success = true,
                        packageName = bundle.packageName,
                        message = "Self-update commit detached. App will close momentarily and notify once updated.",
                        selfUpdateDetached = true
                    )
                } else {
                    AppPrefs.clearSelfUpdatePending(appContext)
                    abandonSessionQuietly(activeShell, parsedSessionId)
                    sessionId = null
                    return@withContext InstallResult(
                        success = false,
                        packageName = bundle.packageName,
                        message = "Failed to detach self-update commit: ${detachOut.ifEmpty { "empty response" }}"
                    )
                }
            }

            onProgress(94, "Committing installation (${apksToInstall.size} APK(s))...")
            val commitCmd = "cmd package install-commit $parsedSessionId"
            onLog("> $commitCmd")
            val commitOutput = activeShell.runCommand(commitCmd, COMMIT_TIMEOUT_MS)
            val commitOk = commitOutput.contains("Success", ignoreCase = true)
            AdbLogStore.append(
                appContext,
                if (commitOk) AdbLogStore.LEVEL_INFO else AdbLogStore.LEVEL_ERROR,
                "Installer",
                "$commitCmd (${bundle.packageName ?: bundle.displayTitle})",
                if (commitOk) 0 else 1,
                activeEndpoint.describe(),
                commitOutput.ifEmpty { "(no output)" }
            )
            onLog(commitOutput.ifEmpty { "(no output)" })

            if (commitOk) {
                sessionId = null
                onProgress(100, "Installed successfully.")
                InstallResult(
                    success = true,
                    packageName = bundle.packageName,
                    message = if (options.setPlayStoreInstaller) {
                        "Installed successfully (installer: ${AdbPackageInstaller.PLAY_STORE_PACKAGE})."
                    } else {
                        "Installed successfully."
                    }
                )
            } else {
                abandonSessionQuietly(activeShell, parsedSessionId)
                sessionId = null
                InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = commitOutput.ifEmpty { "Installation failed (empty response)." }
                )
            }
        } catch (e: CancellationException) {
            runCatching { shell?.close() }
            shell = null
            val ep = endpoint
            if (ep != null) {
                sessionId?.let { id ->
                    withContext(NonCancellable) {
                        withTimeoutOrNull(5_000L) {
                            abandonSessionFresh(appContext, manager, ep, id)
                        }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Install error", e)
            val errMsg = e.message.orEmpty()
            val epLabel = endpoint?.describe()
            if (errMsg.contains("ADB shell closed", ignoreCase = true) ||
                errMsg.contains("Stream closed", ignoreCase = true) ||
                errMsg.contains("Broken pipe", ignoreCase = true)
            ) {
                AdbLogStore.logShellCrash(
                    appContext,
                    "Installer",
                    "install ${bundle.packageName ?: bundle.displayTitle}",
                    errMsg.ifBlank { "ADB shell closed unexpectedly during install" },
                    endpoint = epLabel,
                    throwable = e
                )
            } else {
                AdbLogStore.logError(
                    appContext,
                    "Installer",
                    "install ${bundle.packageName ?: bundle.displayTitle}",
                    errMsg.ifBlank { e.javaClass.simpleName },
                    exitCode = -1,
                    endpoint = epLabel
                )
            }
            runCatching { shell?.close() }
            shell = null
            val ep = endpoint
            if (ep != null) {
                sessionId?.let { id ->
                    withTimeoutOrNull(5_000L) {
                        abandonSessionFresh(appContext, manager, ep, id)
                    }
                }
            }
            InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = e.message ?: "Unknown installation error"
            )
        } finally {
            var restoredUsbOff = false
            if (shouldRestoreUsbDebug && !selfUpdateDetached &&
                !AdbConnectionManager.hasWriteSecureSettings(appContext) &&
                AdbConnectionManager.isAdbEnabled(appContext)
            ) {
                val activeShell = shell
                if (activeShell != null) {
                    withContext(NonCancellable) {
                        runCatching {
                            activeShell.runCommand("settings put global adb_enabled 0", 5_000L)
                        }
                        restoredUsbOff = !AdbConnectionManager.isAdbEnabled(appContext)
                    }
                }
            }
            runCatching { shell?.close() }
            runCatching { manager.disconnect() }
            if (shouldRestoreUsbDebug && !selfUpdateDetached) {
                if (!restoredUsbOff && AdbConnectionManager.isAdbEnabled(appContext)) {
                    withContext(NonCancellable) {
                        restoredUsbOff = AdbConnectionManager.restoreUsbDebuggingOffAfterTemporaryEnable(
                            context = appContext
                        )
                    }
                }
                if (restoredUsbOff) {
                    onLog("Restored USB debugging back OFF (was off before install).")
                    AdbLogStore.logInfo(
                        appContext,
                        "Installer",
                        "adb_enabled=0 (restore)",
                        "Restored USB debugging back OFF after install.",
                        exitCode = 0
                    )
                }
            }
        }
    }

    private fun buildInstallCreateCommand(options: InstallOptions, totalApkBytes: Long): String {
        val args = ArrayList<String>()
        args.add("cmd package install-create")
        args.add("-r")
        if (options.setPlayStoreInstaller) {
            args.add("-i")
            args.add(AdbPackageInstaller.PLAY_STORE_PACKAGE)
        }
        if (options.allowDowngrade) args.add("-d")
        if (options.allowTestOnly) args.add("-t")
        if (options.grantRuntimePermissions) args.add("-g")
        if (options.bypassLowTargetSdk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            args.add("--bypass-low-target-sdk-block")
        }
        if (totalApkBytes > 0L) {
            args.add("-S")
            args.add(totalApkBytes.toString())
        }
        return args.joinToString(" ")
    }

    private suspend fun abandonSessionQuietly(shell: AdbShellSession, sessionId: String) {
        try {
            shell.runCommand("cmd package install-abandon $sessionId", 5_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cleanup
        }
    }

    private suspend fun abandonSessionFresh(
        context: Context,
        manager: AbsAdbConnectionManager,
        endpoint: LocalAdbEndpoint,
        sessionId: String
    ) {
        try {
            if (AdbConnectionManager.connectToEndpoint(context, manager, endpoint, 4_000L, 4_000L)) {
                AdbConnectionManager.execOverConnectedManagerWithTimeout(
                    manager = manager,
                    command = "cmd package install-abandon $sessionId",
                    timeoutMs = 3_000L
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cleanup
        }
    }
}
