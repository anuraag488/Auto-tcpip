package anu.autotcpip

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

object SessionPackageInstaller {

    private const val TAG = "SessionPackageInstaller"
    private const val BUFFER_SIZE = 32 * 1024
    private const val COMMIT_WAIT_TIMEOUT_MS = 180_000L
    private const val META_PREFS_NAME = "session_installer_meta_prefs"
    private const val META_TTL_MS = 24L * 60L * 60L * 1000L

    data class SessionMeta(
        val packageName: String?,
        val displayLabel: String,
        val isUpdate: Boolean,
        val previousVersionName: String?,
        val previousVersionCode: Long?,
        val targetVersionName: String?,
        val targetVersionCode: Long?,
        val confirmNotificationId: Int,
        val showResultNotification: Boolean = true,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private data class ActiveWaiter(
        val deferred: CompletableDeferred<InstallResult>,
        val onUserConfirmation: ((Intent) -> Unit)?
    )

    private val waiters = ConcurrentHashMap<String, ActiveWaiter>()
    private val sessionMetas = ConcurrentHashMap<String, SessionMeta>()
    private val confirmIdSeq = AtomicInteger(3400)

    private fun metaPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(META_PREFS_NAME, Context.MODE_PRIVATE)

    private fun saveMeta(context: Context, token: String, meta: SessionMeta) {
        val now = System.currentTimeMillis()
        sessionMetas.entries.removeIf { now - it.value.createdAtMs > META_TTL_MS }
        sessionMetas[token] = meta
        runCatching {
            val sp = metaPrefs(context)
            val editor = sp.edit()
            // Prune stale entries older than 24 hours
            for ((k, v) in sp.all) {
                val raw = v as? String ?: continue
                val ts = runCatching { JSONObject(raw).optLong("ts", 0L) }.getOrDefault(0L)
                if (ts <= 0L || now - ts > META_TTL_MS) {
                    editor.remove(k)
                }
            }
            val json = JSONObject().apply {
                put("pkg", meta.packageName ?: JSONObject.NULL)
                put("label", meta.displayLabel)
                put("upd", meta.isUpdate)
                put("pvn", meta.previousVersionName ?: JSONObject.NULL)
                put("pvc", meta.previousVersionCode ?: JSONObject.NULL)
                put("tvn", meta.targetVersionName ?: JSONObject.NULL)
                put("tvc", meta.targetVersionCode ?: JSONObject.NULL)
                put("cid", meta.confirmNotificationId)
                put("notify", meta.showResultNotification)
                put("ts", meta.createdAtMs)
            }
            editor.putString(token, json.toString()).apply()
        }
    }

    private fun loadPersistedMeta(context: Context, token: String): SessionMeta? {
        if (token.isBlank()) return null
        val raw = metaPrefs(context).getString(token, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            SessionMeta(
                packageName = if (o.isNull("pkg")) null else o.optString("pkg").takeIf { it.isNotBlank() },
                displayLabel = o.optString("label", "Package"),
                isUpdate = o.optBoolean("upd", false),
                previousVersionName = if (o.isNull("pvn")) null else o.optString("pvn").takeIf { it.isNotBlank() },
                previousVersionCode = if (o.isNull("pvc")) null else o.optLong("pvc"),
                targetVersionName = if (o.isNull("tvn")) null else o.optString("tvn").takeIf { it.isNotBlank() },
                targetVersionCode = if (o.isNull("tvc")) null else o.optLong("tvc"),
                confirmNotificationId = o.optInt("cid", confirmIdSeq.getAndIncrement()),
                showResultNotification = o.optBoolean("notify", true),
                createdAtMs = o.optLong("ts", System.currentTimeMillis())
            )
        }.getOrNull()
    }

    internal fun getSessionMeta(context: Context, token: String): SessionMeta? {
        return sessionMetas[token] ?: loadPersistedMeta(context, token)?.also { sessionMetas[token] = it }
    }

    internal fun removeSessionMeta(context: Context, token: String): SessionMeta? {
        val mem = sessionMetas.remove(token)
        val persisted = if (mem == null) loadPersistedMeta(context, token) else null
        runCatching { metaPrefs(context).edit().remove(token).apply() }
        return mem ?: persisted
    }

    internal fun dispatchUserConfirmation(token: String, confirmIntent: Intent): Boolean {
        val waiter = waiters[token] ?: return false
        val handler = waiter.onUserConfirmation ?: return false
        return runCatching {
            handler(confirmIntent)
            true
        }.onFailure { err ->
            Log.w(TAG, "Interactive confirmation handler failed: ${err.message}")
        }.getOrDefault(false)
    }

    internal fun deliverFinalResult(
        context: Context,
        token: String,
        result: InstallResult,
        keepMetaForLaterCompletion: Boolean = false
    ): Boolean {
        if (!keepMetaForLaterCompletion) {
            removeSessionMeta(context, token)
        }
        val waiter = waiters.remove(token) ?: return false
        return waiter.deferred.complete(result)
    }

    suspend fun installBundle(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit,
        onUserConfirmation: ((Intent) -> Unit)?,
        existingSnapshot: InstalledPackageSnapshot? = null,
        showResultNotification: Boolean = true
    ): InstallResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val apksToInstall = if (options.installAllSplits) bundle.allApks else bundle.filteredApks
        if (apksToInstall.isEmpty()) {
            return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "No APK files selected for installation.",
                usedFallbackSession = true
            )
        }

        if (!appContext.packageManager.canRequestPackageInstalls()) {
            return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "Enable 'Install unknown apps' permission for ${appContext.packageName} to install without ADB.",
                usedFallbackSession = true
            )
        }

        val totalBytes = apksToInstall.sumOf { it.sizeBytes }
        var writtenSoFar = 0L

        if (options.allowDowngrade || options.grantRuntimePermissions || options.bypassLowTargetSdk || options.setPlayStoreInstaller) {
            onLog("Note: Android PackageInstaller ignores ADB-only flags (-i/-d/-g/--bypass-low-target-sdk-block).")
        }
        if (bundle.obbFiles.isNotEmpty()) {
            onLog("Note: ${bundle.obbFiles.size} OBB expansion file(s) cannot be copied without ADB.")
        }

        val preExisting = existingSnapshot
            ?: AdbPackageInstaller.getInstalledPackageSnapshot(appContext, bundle.packageName)
        val isUpdate = preExisting != null

        val packageInstaller = appContext.packageManager.packageInstaller
        val token = UUID.randomUUID().toString()
        val displayLabel = bundle.appLabel
            ?: AdbPackageInstaller.resolveInstalledAppLabel(appContext, bundle.packageName)
            ?: bundle.packageName
            ?: bundle.displayTitle

        val deferred = CompletableDeferred<InstallResult>()
        waiters[token] = ActiveWaiter(deferred, onUserConfirmation)
        saveMeta(
            appContext,
            token,
            SessionMeta(
                packageName = bundle.packageName,
                displayLabel = displayLabel,
                isUpdate = isUpdate,
                previousVersionName = preExisting?.versionName,
                previousVersionCode = preExisting?.versionCode,
                targetVersionName = bundle.versionName,
                targetVersionCode = bundle.versionCode,
                confirmNotificationId = confirmIdSeq.getAndIncrement(),
                showResultNotification = showResultNotification
            )
        )

        var sessionId = -1
        var session: PackageInstaller.Session? = null
        var committed = false
        var markedSelfUpdate = false

        try {
            onProgress(5, "Creating Android PackageInstaller session...")
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                if (totalBytes > 0L) setSize(totalBytes)
                bundle.packageName?.takeIf { it.isNotBlank() }?.let { setAppPackageName(it) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)
                }
            }

            sessionId = packageInstaller.createSession(params)
            onLog("Created Android PackageInstaller session [$sessionId] (no ADB/root/Shizuku).")
            AdbLogStore.logDebug(
                appContext,
                "Installer",
                "PackageInstaller.createSession ($displayLabel)",
                "Created session [$sessionId] (${apksToInstall.size} APK(s))",
                exitCode = 0
            )
            session = packageInstaller.openSession(sessionId)

            val buf = ByteArray(BUFFER_SIZE)
            for ((idx, item) in apksToInstall.withIndex()) {
                coroutineContext.ensureActive()
                val label = "${item.sourceLabel} (${AdbPackageInstaller.formatBytes(item.sizeBytes)})"
                onLog("Writing [${idx + 1}/${apksToInstall.size}] $label...")

                val sizeHint = if (item.sizeBytes > 0L) item.sizeBytes else -1L
                session.openWrite(item.splitName, 0L, sizeHint).use { out ->
                    val inputStream: InputStream = when {
                        item.localFile != null -> FileInputStream(item.localFile)
                        item.sourceUri != null -> {
                            appContext.contentResolver.openInputStream(item.sourceUri)
                                ?: error("Unable to open stream for ${item.sourceLabel}")
                        }
                        item.zipEntry != null && bundle.zipArchive != null -> {
                            bundle.zipArchive.openEntry(item.zipEntry)
                        }
                        else -> error("Invalid APK source for ${item.sourceLabel}")
                    }
                    inputStream.use { input ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read == 0) continue
                            out.write(buf, 0, read)
                            writtenSoFar += read
                            val pct = if (totalBytes > 0L) {
                                (5 + ((writtenSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                            } else {
                                50
                            }
                            onProgress(pct, "Writing [${idx + 1}/${apksToInstall.size}] ${item.sourceLabel} ($pct%)...")
                        }
                    }
                    session.fsync(out)
                }
            }

            val isSelfUpdate = !bundle.packageName.isNullOrBlank() &&
                bundle.packageName.equals(appContext.packageName, ignoreCase = true)
            if (isSelfUpdate) {
                AdbConnectionManager.markSelfUpdatePending(appContext, appContext.readSelfVersionLabel())
                markedSelfUpdate = true
            }

            onProgress(94, "Committing session (confirm system prompt if shown)...")
            onLog("Committing Android PackageInstaller session [$sessionId]...")

            val callbackIntent = Intent(appContext, SessionInstallResultReceiver::class.java).apply {
                action = SessionInstallResultReceiver.ACTION_INSTALL_RESULT
                putExtra(SessionInstallResultReceiver.EXTRA_TOKEN, token)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                sessionId,
                callbackIntent,
                piFlags
            )

            session.commit(pendingIntent.intentSender)
            committed = true
            runCatching { session.close() }
            session = null

            val result = withTimeoutOrNull(COMMIT_WAIT_TIMEOUT_MS) {
                deferred.await()
            }

            if (result == null) {
                if (markedSelfUpdate) AdbConnectionManager.clearSelfUpdatePending(appContext)
                waiters.remove(token)
                removeSessionMeta(appContext, token)
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = "Timed out waiting for Android PackageInstaller confirmation.",
                    usedFallbackSession = true
                ).also {
                    AdbLogStore.logError(
                        appContext,
                        "Installer",
                        "PackageInstaller.commit ($displayLabel)",
                        it.message,
                        exitCode = 124
                    )
                }
            }

            if (result.success) {
                val doneStep = when {
                    result.awaitingUserConfirmation -> "Awaiting confirmation..."
                    isUpdate -> "Updated successfully."
                    else -> "Installed successfully."
                }
                onProgress(100, doneStep)
                onLog(result.message)
            } else {
                if (markedSelfUpdate) AdbConnectionManager.clearSelfUpdatePending(appContext)
                onLog("FAILED: ${result.message}")
            }
            result
        } catch (e: CancellationException) {
            if (markedSelfUpdate) AdbConnectionManager.clearSelfUpdatePending(appContext)
            waiters.remove(token)
            removeSessionMeta(appContext, token)
            if (!committed && sessionId >= 0) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Android PackageInstaller session error", e)
            AdbLogStore.logError(
                appContext,
                "Installer",
                "PackageInstaller ($displayLabel)",
                e.message ?: e.javaClass.simpleName,
                exitCode = -1
            )
            if (markedSelfUpdate) AdbConnectionManager.clearSelfUpdatePending(appContext)
            waiters.remove(token)
            removeSessionMeta(appContext, token)
            if (!committed && sessionId >= 0) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = e.message ?: "Unknown PackageInstaller error",
                usedFallbackSession = true
            )
        } finally {
            runCatching { session?.close() }
        }
    }
}

