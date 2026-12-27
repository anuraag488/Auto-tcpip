package anu.autotcpip

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

data class PostPairingResult(
    val connected: Boolean,
    val writeSecureGranted: Boolean,
    val timeoutDisabled: Boolean,
    val detail: String
)

data class SelfUpdateInfo(
    val previousVersion: String?
)

sealed class LocalAdbEndpoint {
    data class Tcp(val host: String, val port: Int) : LocalAdbEndpoint()
    data object AutoMdns : LocalAdbEndpoint()

    fun describe(): String = when (this) {
        is Tcp -> "$host:$port"
        AutoMdns -> "Wireless ADB (mDNS)"
    }
}

sealed class CurrentWifiSsidResult {
    data class Found(val ssid: String) : CurrentWifiSsidResult()
    data object NotOnWifi : CurrentWifiSsidResult()
    data object PermissionRequired : CurrentWifiSsidResult()
    data object LocationDisabled : CurrentWifiSsidResult()
    data class Unavailable(val reason: String) : CurrentWifiSsidResult()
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
            keyPair = java.security.KeyPair(publicKey, privateKey),
            commonName = "AutoTcpipApp"
        )
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "AutoTcpipApp"

    companion object {
        private const val TAG = "AdbConnectionManager"
        private const val PREFS_NAME = "adb_prefs"
        private const val KEY_IS_PAIRED = "is_paired"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_START_ON_UI_OPEN = "start_on_ui_open"
        private const val KEY_NOTIFY_WHEN_DONE = "notify_when_done"
        private const val KEY_AUTO_DISABLE_WIRELESS_AFTER_TCPIP = "auto_disable_wireless_after_tcpip"
        private const val KEY_AUTO_ALLOW_DIALOG = "auto_allow_dialog"
        private const val KEY_ALLOW_ANY_WIFI = "allow_any_wifi"
        private const val KEY_TRUSTED_WIFI_LIST = "trusted_wifi_list"
        private const val KEY_LAST_A11Y_ACTION = "last_a11y_action"
        private const val KEY_ADB_SHELL_HISTORY = "adb_shell_history"
        private const val KEY_VERBOSE_LOGGING = "adb_verbose_logging"
        private const val KEY_AUTO_PAIRING_DEADLINE_MS = "auto_pairing_deadline_ms"
        private const val KEY_INSTALLER_SKIP_UI = "installer_skip_ui"
        private const val KEY_INSTALLER_SKIP_UI_ALL_PACKAGES = "installer_skip_ui_all_packages"
        private const val KEY_INSTALLER_SKIP_UI_PACKAGES = "installer_skip_ui_packages"
        private const val KEY_INSTALLER_SKIP_UI_SHOW_NOTIFICATIONS = "installer_skip_ui_show_notifications"
        private const val KEY_INSTALLER_IPC_ENABLED = "installer_ipc_bridge_enabled"
        private const val KEY_INSTALLER_SESSION_FALLBACK = "installer_session_fallback"
        private const val KEY_INSTALLER_USE_PLAY_STORE = "installer_use_play_store"
        private const val KEY_INSTALLER_ALLOW_DOWNGRADE = "installer_allow_downgrade"
        private const val KEY_INSTALLER_ALLOW_TEST = "installer_allow_test"
        private const val KEY_INSTALLER_GRANT_PERMS = "installer_grant_perms"
        private const val KEY_INSTALLER_BYPASS_LOW_SDK = "installer_bypass_low_sdk"
        private const val KEY_SELF_UPDATE_PENDING_AT_MS = "self_update_pending_at_ms"
        private const val KEY_SELF_UPDATE_PREV_VERSION = "self_update_prev_version"

        private const val STATUS_CHANNEL_ID = "adb_tcpip_status_channel"
        private const val PROGRESS_CHANNEL_ID = "adb_background_work_channel"
        private const val AUTO_PAIRING_CHANNEL_ID = "adb_auto_pairing_channel"
        const val INSTALLER_RESULT_CHANNEL_ID = "adb_pkg_install_result_channel"
        private const val STATUS_NOTIFICATION_ID = 2001
        private const val PROGRESS_NOTIFICATION_ID = 2002
        private const val PROGRESS_STOP_REQ_CODE = 2003
        private const val AUTO_PAIRING_NOTIFICATION_ID = 2004
        private const val AUTO_PAIRING_STOP_REQ_CODE = 2005
        private const val INSTALLER_PROGRESS_NOTIFICATION_ID = 3001
        private const val SELF_UPDATE_NOTIFICATION_ID = 3099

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
            AdbLogStore.installCrashHandler(context.applicationContext)
            return instance ?: synchronized(this) {
                instance ?: AdbConnectionManager(context.applicationContext).also { instance = it }
            }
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

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun hasSavedKeys(context: Context): Boolean {
            return File(context.filesDir, KEY_FILE_NAME).exists() &&
                File(context.filesDir, CERT_FILE_NAME).exists()
        }

        fun isPaired(context: Context): Boolean {
            if (prefs(context).getBoolean(KEY_IS_PAIRED, false)) {
                return true
            }
            return hasSavedKeys(context) && hasWriteSecureSettings(context)
        }

        fun setPaired(context: Context, paired: Boolean) {
            prefs(context).edit().putBoolean(KEY_IS_PAIRED, paired).apply()
        }

        fun isStartOnBootEnabled(context: Context): Boolean {
            return prefs(context).getBoolean(KEY_START_ON_BOOT, true)
        }

        fun setStartOnBootEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()
        }

        fun isStartOnUiOpenEnabled(context: Context): Boolean {
            return prefs(context).getBoolean(KEY_START_ON_UI_OPEN, false)
        }

        fun setStartOnUiOpenEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_START_ON_UI_OPEN, enabled).apply()
        }

        fun isNotifyWhenDoneEnabled(context: Context): Boolean {
            return prefs(context).getBoolean(KEY_NOTIFY_WHEN_DONE, true)
        }

        fun setNotifyWhenDoneEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_NOTIFY_WHEN_DONE, enabled).apply()
        }

        fun isAutoDisableWirelessAfterTcpipEnabled(context: Context): Boolean {
            return prefs(context).getBoolean(KEY_AUTO_DISABLE_WIRELESS_AFTER_TCPIP, false)
        }

        fun setAutoDisableWirelessAfterTcpipEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_AUTO_DISABLE_WIRELESS_AFTER_TCPIP, enabled).apply()
        }

        fun isAutoAllowDialogEnabled(context: Context): Boolean {
            return prefs(context).getBoolean(KEY_AUTO_ALLOW_DIALOG, true)
        }

        fun setAutoAllowDialogEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_AUTO_ALLOW_DIALOG, enabled).apply()
        }

        fun isAllowAnyWifi(context: Context): Boolean {
            return prefs(context).getBoolean(KEY_ALLOW_ANY_WIFI, false)
        }

        fun setAllowAnyWifi(context: Context, allowAny: Boolean) {
            prefs(context).edit().putBoolean(KEY_ALLOW_ANY_WIFI, allowAny).apply()
        }

        fun getTrustedWifiRaw(context: Context): String {
            return prefs(context).getString(KEY_TRUSTED_WIFI_LIST, "") ?: ""
        }

        fun getTrustedWifiEntries(context: Context): List<String> {
            return getTrustedWifiRaw(context)
                .lineSequence()
                .map { it.trim().trim('"') }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()
        }

        fun setTrustedWifiRaw(context: Context, rawText: String) {
            val normalized = rawText
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            prefs(context).edit().putString(KEY_TRUSTED_WIFI_LIST, normalized).apply()
        }

        fun isVerboseLoggingEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_VERBOSE_LOGGING, false)

        fun setVerboseLoggingEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_VERBOSE_LOGGING, enabled).apply()
        }

        fun getShellCommandHistory(context: Context): List<String> {
            val raw = prefs(context).getString(KEY_ADB_SHELL_HISTORY, "") ?: ""
            if (raw.isBlank()) return emptyList()
            return raw.split("\u001F").map { it.trim() }.filter { it.isNotEmpty() }
        }

        fun addShellCommandHistory(context: Context, command: String, maxItems: Int = 20) {
            val clean = command.trim()
            if (clean.isEmpty()) return
            val updated = buildList {
                add(clean)
                for (item in getShellCommandHistory(context)) {
                    if (item != clean) add(item)
                    if (size >= maxItems) break
                }
            }
            prefs(context).edit().putString(KEY_ADB_SHELL_HISTORY, updated.joinToString("\u001F")).apply()
        }

        fun clearShellCommandHistory(context: Context) {
            prefs(context).edit().remove(KEY_ADB_SHELL_HISTORY).apply()
        }

        fun getLastAccessibilityAction(context: Context): String {
            return prefs(context).getString(KEY_LAST_A11Y_ACTION, "None") ?: "None"
        }

        fun setLastAccessibilityAction(context: Context, message: String) {
            AdbLogStore.logDebug(context, "Accessibility", "a11y action", message)
            prefs(context).edit().putString(KEY_LAST_A11Y_ACTION, message).apply()
        }

        fun isPackageInstallerEnabled(context: Context): Boolean {
            val component = ComponentName(context.applicationContext, PackageInstallerActivity::class.java)
            val state = context.applicationContext.packageManager.getComponentEnabledSetting(component)
            return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }

        fun setPackageInstallerEnabled(context: Context, enabled: Boolean): Boolean {
            return runCatching {
                val component = ComponentName(context.applicationContext, PackageInstallerActivity::class.java)
                val newState = if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                context.applicationContext.packageManager.setComponentEnabledSetting(
                    component,
                    newState,
                    PackageManager.DONT_KILL_APP
                )
                true
            }.onFailure { err ->
                Log.w(TAG, "Failed toggling PackageInstallerActivity: ${err.message}")
            }.getOrDefault(false)
        }

        fun isInstallerSkipUi(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_SKIP_UI, false)

        fun setInstallerSkipUi(context: Context, value: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_SKIP_UI, value).apply()
        }

        fun isInstallerSkipUiAllPackages(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_SKIP_UI_ALL_PACKAGES, true)

        fun setInstallerSkipUiAllPackages(context: Context, allPackages: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_SKIP_UI_ALL_PACKAGES, allPackages).apply()
        }

        fun getInstallerSkipUiPackages(context: Context): Set<String> {
            val stored = prefs(context).getStringSet(KEY_INSTALLER_SKIP_UI_PACKAGES, null)
                ?: return emptySet()
            return stored.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }

        fun setInstallerSkipUiPackages(context: Context, packages: Set<String>) {
            val clean = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            prefs(context).edit().putStringSet(KEY_INSTALLER_SKIP_UI_PACKAGES, clean).apply()
        }

        fun isInstallerSkipUiShowNotifications(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_SKIP_UI_SHOW_NOTIFICATIONS, true)

        fun setInstallerSkipUiShowNotifications(context: Context, show: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_SKIP_UI_SHOW_NOTIFICATIONS, show).apply()
        }

        fun getDefaultInstallOptions(context: Context): InstallOptions = InstallOptions(
            setPlayStoreInstaller = isInstallerUsePlayStore(context),
            allowDowngrade = isInstallerAllowDowngrade(context),
            allowTestOnly = isInstallerAllowTest(context),
            grantRuntimePermissions = isInstallerGrantPerms(context),
            bypassLowTargetSdk = isInstallerBypassLowSdk(context),
            installAllSplits = false
        )

        fun isInstallerIpcBridgeEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_IPC_ENABLED, false)

        fun setInstallerIpcBridgeEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_IPC_ENABLED, enabled).apply()
        }

        fun isIpcBridgeCallerAllowed(
            context: Context,
            callerPackages: Collection<String>,
            targetPackageName: String? = null
        ): Boolean {
            if (!isInstallerIpcBridgeEnabled(context)) return false
            if (callerPackages.any { it.equals(context.packageName, ignoreCase = true) }) return true
            if (isInstallerSkipUi(context) && !isInstallerSkipUiAllPackages(context)) {
                val allowed = getInstallerSkipUiPackages(context)
                if (callerPackages.any { pkg -> allowed.any { it.equals(pkg, ignoreCase = true) } }) return true
                val target = targetPackageName?.trim()
                if (!target.isNullOrEmpty() && allowed.any { it.equals(target, ignoreCase = true) }) return true
                return false
            }
            return true
        }

        fun shouldSkipUiForPackage(context: Context, packageName: String?): Boolean {
            if (!isInstallerSkipUi(context)) return false
            if (isInstallerSkipUiAllPackages(context)) return true
            val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return getInstallerSkipUiPackages(context).any { it.equals(pkg, ignoreCase = true) }
        }

        fun isInstallerSessionFallbackEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_SESSION_FALLBACK, true)

        fun setInstallerSessionFallbackEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_SESSION_FALLBACK, enabled).apply()
        }

        fun isInstallerUsePlayStore(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_USE_PLAY_STORE, true)

        fun setInstallerUsePlayStore(context: Context, value: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_USE_PLAY_STORE, value).apply()
        }

        fun isInstallerAllowDowngrade(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_ALLOW_DOWNGRADE, false)

        fun setInstallerAllowDowngrade(context: Context, value: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_ALLOW_DOWNGRADE, value).apply()
        }

        fun isInstallerAllowTest(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_ALLOW_TEST, true)

        fun setInstallerAllowTest(context: Context, value: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_ALLOW_TEST, value).apply()
        }

        fun isInstallerGrantPerms(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_GRANT_PERMS, false)

        fun setInstallerGrantPerms(context: Context, value: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_GRANT_PERMS, value).apply()
        }

        fun isInstallerBypassLowSdk(context: Context): Boolean =
            prefs(context).getBoolean(KEY_INSTALLER_BYPASS_LOW_SDK, false)

        fun setInstallerBypassLowSdk(context: Context, value: Boolean) {
            prefs(context).edit().putBoolean(KEY_INSTALLER_BYPASS_LOW_SDK, value).apply()
        }

        @SuppressLint("ApplySharedPref")
        fun markSelfUpdatePending(
            context: Context,
            previousVersion: String?
        ) {
            prefs(context).edit()
                .putLong(KEY_SELF_UPDATE_PENDING_AT_MS, System.currentTimeMillis())
                .putString(KEY_SELF_UPDATE_PREV_VERSION, previousVersion)
                .commit()
        }

        fun clearSelfUpdatePending(context: Context) {
            prefs(context).edit()
                .remove(KEY_SELF_UPDATE_PENDING_AT_MS)
                .remove(KEY_SELF_UPDATE_PREV_VERSION)
                .apply()
        }

        fun consumeSelfUpdateInfo(
            context: Context,
            maxAgeMs: Long = 10L * 60L * 1000L
        ): SelfUpdateInfo? {
            val sp = prefs(context)
            val ts = sp.getLong(KEY_SELF_UPDATE_PENDING_AT_MS, 0L)
            val prev = sp.getString(KEY_SELF_UPDATE_PREV_VERSION, null)
            clearSelfUpdatePending(context)

            if (ts <= 0L) return null
            val age = System.currentTimeMillis() - ts
            if (age < 0L || age > maxAgeMs) return null
            return SelfUpdateInfo(previousVersion = prev)
        }

        fun postSelfUpdateNotification(context: Context, title: String, text: String) {
            val appContext = context.applicationContext
            runCatching {
                val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
                nm.cancel(INSTALLER_PROGRESS_NOTIFICATION_ID)

                if (!hasNotificationPermission(appContext)) return

                val resultChannel = NotificationChannel(
                    INSTALLER_RESULT_CHANNEL_ID,
                    "ADB Package Installer Results",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifies when background package installation or self-update succeeds or fails."
                }
                nm.createNotificationChannel(resultChannel)

                val openIntent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val contentPendingIntent = PendingIntent.getActivity(
                    appContext,
                    SELF_UPDATE_NOTIFICATION_ID,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val openActionPendingIntent = PendingIntent.getActivity(
                    appContext,
                    SELF_UPDATE_NOTIFICATION_ID + 10_000,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val notification = NotificationCompat.Builder(appContext, INSTALLER_RESULT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_adb)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(contentPendingIntent)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .addAction(
                        android.R.drawable.ic_media_play,
                        "Open",
                        openActionPendingIntent
                    )
                    .build()

                nm.notify(SELF_UPDATE_NOTIFICATION_ID, notification)
            }.onFailure { err ->
                Log.w(TAG, "Failed posting self-update notification: ${err.message}")
            }
        }

        fun isAdbEnabled(context: Context): Boolean {
            return runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
            }.getOrDefault(false)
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
                runCatching {
                    connectedManager.openStream("exec:settings put global adb_enabled 1").use { stream ->
                        readStreamText(stream)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Failed setting adb_enabled=1 over connected ADB: ${err.message}")
                }
                if (isAdbEnabled(appContext)) {
                    if (notifyGuardExternalReenable) {
                        DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
                    }
                    Log.i(TAG, "Enabled adb_enabled=1 over connected ADB.")
                    return@withContext true
                }
            }

            if (connectedManager == null && isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) {
                runLocalTcpipExec(appContext, "settings put global adb_enabled 1")
            }

            val enabledNow = isAdbEnabled(appContext)
            if (enabledNow && notifyGuardExternalReenable) {
                DebuggingGuardManager.onUsbDebuggingReenabledExternally(appContext)
            }
            enabledNow
        }

        /**
         * Offline fast-path to reopen TCP/IP port 5555 without Wi-Fi or Wireless Debugging.
         * When `adbd` was already switched to TCP/IP mode in this boot session, `service.adb.tcp.port`
         * remains set across restarts, so simply turning USB debugging (`adb_enabled=1`) back on
         * via WRITE_SECURE_SETTINGS reopens port 5555 immediately.
         */
        suspend fun tryReopenTcpipViaUsbDebugging(
            context: Context,
            port: Int = DEFAULT_TCPIP_PORT,
            waitTimeoutMs: Long = 3_500L,
            notifyGuardExternalReenable: Boolean = true
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (isTcpipPortOpen(appContext, port)) return@withContext true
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
            waitForTcpipPortOpen(
                context = appContext,
                port = port,
                timeoutMs = waitTimeoutMs,
                pollIntervalMs = 200L
            )
        }

        /**
         * Restores USB debugging back OFF after a temporary enablement for an install,
         * without overwriting App Guard's disabled-by-guard state.
         */
        fun restoreUsbDebuggingOffAfterTemporaryEnable(
            context: Context
        ): Boolean {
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
            if (!isAutoDisableWirelessAfterTcpipEnabled(appContext)) return@withContext false
            if (isAutoPairingActive(appContext)) return@withContext false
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
                runCatching {
                    connectedManager.openStream("exec:settings put global adb_wifi_enabled 0").use { stream ->
                        readStreamText(stream)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Failed disabling adb_wifi_enabled over connected ADB: ${err.message}")
                }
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

            if (connectedManager == null && isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) {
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

        fun startAutoPairingSession(context: Context, durationMs: Long = 90_000L) {
            val deadline = System.currentTimeMillis() + durationMs
            prefs(context).edit().putLong(KEY_AUTO_PAIRING_DEADLINE_MS, deadline).apply()
            DebuggingGuardManager.syncAccessibilityServiceStateAsync(context, "auto-pairing-started")
        }

        fun stopAutoPairingSession(context: Context) {
            prefs(context).edit().putLong(KEY_AUTO_PAIRING_DEADLINE_MS, 0L).apply()
            DebuggingGuardManager.syncAccessibilityServiceStateAsync(context, "auto-pairing-stopped")
        }

        fun getAutoPairingDeadlineMs(context: Context): Long {
            return prefs(context).getLong(KEY_AUTO_PAIRING_DEADLINE_MS, 0L)
        }

        fun isAutoPairingActive(context: Context): Boolean {
            val deadline = getAutoPairingDeadlineMs(context)
            if (deadline <= 0L) return false
            if (System.currentTimeMillis() > deadline) {
                stopAutoPairingSession(context)
                cancelAutoPairingNotification(context)
                return false
            }
            return true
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

        fun showAutoPairingNotification(context: Context, text: String) {
            val appContext = context.applicationContext
            if (!hasNotificationPermission(appContext)) return

            runCatching {
                val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(
                    AUTO_PAIRING_CHANNEL_ID,
                    "ADB Auto-Pairing Control",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Shows active Accessibility auto-pairing progress with a Stop button."
                    setSound(null, null)
                    enableVibration(false)
                }
                nm.createNotificationChannel(channel)

                val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val contentIntent = PendingIntent.getActivity(
                    appContext,
                    AUTO_PAIRING_NOTIFICATION_ID,
                    openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val stopIntent = Intent(appContext, StopWorkReceiver::class.java).apply {
                    action = StopWorkReceiver.ACTION_STOP_WORK
                }
                val stopPendingIntent = PendingIntent.getBroadcast(
                    appContext,
                    AUTO_PAIRING_STOP_REQ_CODE,
                    stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val notification = NotificationCompat.Builder(appContext, AUTO_PAIRING_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_adb)
                    .setContentTitle("Auto-pairing via Accessibility")
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(contentIntent)
                    .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .setProgress(0, 0, true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop",
                        stopPendingIntent
                    )
                    .build()

                nm.notify(AUTO_PAIRING_NOTIFICATION_ID, notification)
            }.onFailure { err ->
                Log.w(TAG, "Failed posting auto-pairing notification: ${err.message}")
            }
        }

        fun cancelAutoPairingNotification(context: Context) {
            runCatching {
                val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
                nm?.cancel(AUTO_PAIRING_NOTIFICATION_ID)
            }
        }

        fun showProgressNotification(context: Context, title: String, text: String) {
            val appContext = context.applicationContext
            if (!hasNotificationPermission(appContext)) return

            runCatching {
                val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    "ADB Background Work",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows ongoing status when background ADB automation is running, with a Stop button."
                }
                nm.createNotificationChannel(channel)

                val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val contentIntent = PendingIntent.getActivity(
                    appContext,
                    PROGRESS_NOTIFICATION_ID,
                    openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val stopIntent = Intent(appContext, StopWorkReceiver::class.java).apply {
                    action = StopWorkReceiver.ACTION_STOP_WORK
                }
                val stopPendingIntent = PendingIntent.getBroadcast(
                    appContext,
                    PROGRESS_STOP_REQ_CODE,
                    stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val notification = NotificationCompat.Builder(appContext, PROGRESS_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_adb)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(contentIntent)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setProgress(0, 0, true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop",
                        stopPendingIntent
                    )
                    .build()

                nm.notify(PROGRESS_NOTIFICATION_ID, notification)
            }.onFailure { err ->
                Log.w(TAG, "Failed posting background progress notification: ${err.message}")
            }
        }

        fun cancelProgressNotification(context: Context) {
            runCatching {
                val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
                nm?.cancel(PROGRESS_NOTIFICATION_ID)
            }
        }

        fun postStatusNotification(context: Context, title: String, text: String) {
            val appContext = context.applicationContext
            if (!hasNotificationPermission(appContext)) return

            runCatching {
                val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(
                    STATUS_CHANNEL_ID,
                    "ADB TCP/IP 5555 Status",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifies when ADB TCP/IP port 5555 or auto-pairing finishes."
                }
                nm.createNotificationChannel(channel)

                val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val contentIntent = PendingIntent.getActivity(
                    appContext,
                    STATUS_NOTIFICATION_ID,
                    openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val notification = NotificationCompat.Builder(appContext, STATUS_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_adb)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(contentIntent)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .build()

                nm.notify(STATUS_NOTIFICATION_ID, notification)
            }.onFailure { err ->
                Log.w(TAG, "Failed posting status notification: ${err.message}")
            }
        }

        fun notifyTcpipDoneIfUiClosed(context: Context, alreadyOpen: Boolean = false) {
            val appContext = context.applicationContext
            if (!isNotifyWhenDoneEnabled(appContext)) return
            if (MainActivity.isUiOpen) return

            val ip = getLocalWifiIpv4(appContext)
            val endpoint = if (ip != null) "$ip:$DEFAULT_TCPIP_PORT" else "port $DEFAULT_TCPIP_PORT"
            val contentText = if (alreadyOpen) {
                "ADB TCP/IP is already active on $endpoint."
            } else {
                "ADB is now listening on $endpoint."
            }
            postStatusNotification(appContext, "ADB TCP/IP 5555 ready", contentText)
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

                    val current = Settings.Secure.getString(
                        appContext.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    ).orEmpty()

                    val services = current.split(':')
                        .map { it.trim() }
                        .filter {
                            it.isNotEmpty() &&
                                !it.equals(full, ignoreCase = true) &&
                                !it.equals(short, ignoreCase = true)
                        }
                        .toMutableList()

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

        fun isWifiConnected(context: Context): Boolean {
            return runCatching {
                val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }.getOrDefault(false)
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
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Int = 400
        ): Boolean = withContext(Dispatchers.IO) {
            if (port == DEFAULT_TCPIP_PORT && LocalAdbCommandRunner.isConnectedToTcpip5555()) {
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

        suspend fun sendTcpipSafely(
            context: Context,
            manager: AbsAdbConnectionManager,
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Long = 3_500L
        ): String {
            val appContext = context.applicationContext
            val streamRef = AtomicReference<AdbStream?>(null)
            val sendJob = ioWatchdogScope.async {
                runCatching {
                    val stream = manager.openStream("tcpip:$port")
                    streamRef.set(stream)
                    stream.use { s -> readStreamText(s) }
                }.getOrDefault("")
            }

            return try {
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (sendJob.isActive && SystemClock.elapsedRealtime() < deadline) {
                    delay(250L)
                    if (isTcpipPortOpen(appContext, port, timeoutMs = 200)) break
                }

                if (sendJob.isActive) {
                    runCatching { streamRef.get()?.close() }
                    runCatching { manager.disconnect() }
                    sendJob.cancel()
                    ""
                } else {
                    runCatching { sendJob.await() }.getOrDefault("")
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
                        openStreamWithTimeout(manager, "exec:$command", timeoutMs = 3_000L)?.use { stream ->
                            readStreamText(stream)
                        }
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

        /**
         * Shared local ADB connection sequence used by both LocalAdbCommandRunner and AdbPackageInstaller:
         * 1. Offline USB-debugging reopen when port 5555 is closed and USB debugging is off.
         * 2. Direct connect to 127.0.0.1:5555.
         * 3. Fallback via Wireless Debugging (mDNS) -> switch to tcpip:5555 -> reconnect 127.0.0.1:5555.
         */
        suspend fun connectLocalAdb(
            context: Context,
            manager: AbsAdbConnectionManager,
            connectTimeoutMs: Long = 10_000L,
            mdnsTimeoutMs: Long = 9_000L,
            wifiEnableDelayMs: Long = 3_000L,
            tcpipWaitTimeoutMs: Long = 6_000L,
            notifyGuardExternalReenable: Boolean = true,
            onStep: ((String) -> Unit)? = null
        ): LocalAdbEndpoint? {
            val appContext = context.applicationContext
            var portOpen = isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)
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

            if (!isPaired(appContext)) {
                onStep?.invoke("Port 5555 is closed and Wireless ADB is not paired.")
                return null
            }
            if (!isWifiConnected(appContext)) {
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

            if (waitForTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT, tcpipWaitTimeoutMs)) {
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

        suspend fun waitForTcpipPortOpen(
            context: Context,
            port: Int = DEFAULT_TCPIP_PORT,
            timeoutMs: Long = 10_000L,
            pollIntervalMs: Long = 400L
        ): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                if (isTcpipPortOpen(context, port)) {
                    return true
                }
                delay(pollIntervalMs)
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

                    val callback = object : ConnectivityManager.NetworkCallback(
                        FLAG_INCLUDE_LOCATION_INFO
                    ) {
                        override fun onCapabilitiesChanged(
                            network: Network,
                            networkCapabilities: NetworkCapabilities
                        ) {
                            val wifiInfo = networkCapabilities.transportInfo as? WifiInfo
                            val ssid = cleanSsid(wifiInfo?.ssid)
                            if (cont.isActive) {
                                runCatching { cm.unregisterNetworkCallback(this) }
                                cont.resume(ssid)
                            }
                        }
                    }

                    runCatching {
                        cm.registerNetworkCallback(request, callback)
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }

                    cont.invokeOnCancellation {
                        runCatching { cm.unregisterNetworkCallback(callback) }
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

        private val WIFI_STATUS_SSID_REGEX = Regex("""Wifi is connected to "(.+)"""")

        private suspend fun readSsidViaLocalAdb5555(context: Context): String? =
            withContext(Dispatchers.IO) {
                val appContext = context.applicationContext
                if (!isTcpipPortOpen(appContext, DEFAULT_TCPIP_PORT)) return@withContext null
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
    }
}
