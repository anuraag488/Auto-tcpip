package anu.autotcpip.ui

import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import anu.autotcpip.createOutlinedTextInput
import anu.autotcpip.showLifecycleAware
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import java.util.Locale

internal object AppDetailDialogs {

    fun showLastOutput(activity: AppCompatActivity, statusText: String) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Last ADB Output")
            .setMessage(statusText)
            .setPositiveButton("Close", null)
            .showLifecycleAware(activity)
    }

    fun confirmDisableSelf(activity: AppCompatActivity, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Disable Auto TCP/IP 5555?")
            .setMessage("Disabling this app will stop it immediately.")
            .setPositiveButton("Disable Anyway") { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun confirmDisableSystemApp(
        activity: AppCompatActivity,
        appLabel: String,
        targetPackageName: String,
        onConfirm: () -> Unit
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Disable system app?")
            .setMessage("Disable \"$appLabel\" ($targetPackageName) for user 0?")
            .setPositiveButton("Disable") { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun confirmForceStopSelf(activity: AppCompatActivity, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Force stop Auto TCP/IP 5555?")
            .setMessage("Force stopping this app will immediately terminate its process and any active tasks.")
            .setPositiveButton("Force Stop") { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun showClearDialog(
        activity: AppCompatActivity,
        appLabel: String,
        targetPackageName: String,
        onClearCache: () -> Unit,
        onClearData: () -> Unit
    ) {
        val label = appLabel.ifBlank { targetPackageName }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Clear \"$label\"?")
                .setMessage(
                    "Choose whether to clear only cached files or wipe all app data, accounts, and settings for $targetPackageName."
                )
                .setPositiveButton("Clear Cache Only") { _, _ -> onClearCache() }
                .setNeutralButton("Clear All Data") { _, _ ->
                    confirmClearAllData(activity, label, targetPackageName, onClearData)
                }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(activity)
        } else {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Clear all data for \"$label\"?")
                .setMessage(
                    "Cache-only clearing via ADB requires Android 14+. Clearing all data (pm clear) will permanently delete accounts, databases, and settings for $targetPackageName."
                )
                .setPositiveButton("Clear All Data") { _, _ -> onClearData() }
                .setNegativeButton("Cancel", null)
                .showLifecycleAware(activity)
        }
    }

    private fun confirmClearAllData(
        activity: AppCompatActivity,
        label: String,
        targetPackageName: String,
        onClearData: () -> Unit
    ) {
        val selfNote = if (targetPackageName == activity.packageName) {
            "\n\nWarning: Clearing this app's data will delete your saved ADB keys and preferences and stop the app."
        } else {
            ""
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Wipe all data for \"$label\"?")
            .setMessage("This runs 'pm clear --user 0 $targetPackageName' and permanently deletes all app data, accounts, and settings.$selfNote")
            .setPositiveButton("Wipe Data") { _, _ -> onClearData() }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun showUninstallDialog(
        activity: AppCompatActivity,
        appLabel: String,
        targetPackageName: String,
        isSystemApp: Boolean,
        onConfirmUninstall: (keepData: Boolean) -> Unit
    ) {
        val label = appLabel.ifBlank { targetPackageName }
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, 0)
        }
        val tvMsg = TextView(activity).apply {
            textSize = 14f
            setLineSpacing(2f * dp, 1f)
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    currentTextColor
                )
            )
            text = when {
                targetPackageName == activity.packageName ->
                    "Uninstall Auto TCP/IP 5555 ($targetPackageName) for user 0? The app will close immediately."
                isSystemApp ->
                    "Uninstall system app \"$label\" ($targetPackageName) for user 0?\n\n" +
                        "Removing core Android system packages can cause crashes or boot loops. " +
                        "You can restore a system package later via 'cmd package install-existing $targetPackageName'."
                else ->
                    "Uninstall \"$label\" ($targetPackageName) for user 0?"
            }
        }
        val cbKeepData = MaterialCheckBox(activity).apply {
            text = "Keep app data and cache (-k)"
            isChecked = false
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        container.addView(tvMsg)
        container.addView(cbKeepData)

        MaterialAlertDialogBuilder(activity)
            .setTitle(if (isSystemApp) "Uninstall system app?" else "Uninstall app?")
            .setView(container)
            .setPositiveButton("Uninstall") { _, _ ->
                onConfirmUninstall(cbKeepData.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun showAppOpModeDialog(
        activity: AppCompatActivity,
        opItem: AppOpItem,
        onApplyMode: (opName: String, mode: String) -> Unit
    ) {
        val modes = arrayOf("allow", "ignore", "deny", "default", "foreground")
        val currentIdx = modes.indexOf(opItem.mode.lowercase(Locale.ROOT)).coerceAtLeast(0)
        var selectedIdx = currentIdx

        MaterialAlertDialogBuilder(activity)
            .setTitle(opItem.opName)
            .setSingleChoiceItems(modes, currentIdx) { _, which ->
                selectedIdx = which
            }
            .setPositiveButton("Apply") { _, _ ->
                onApplyMode(opItem.opName, modes[selectedIdx])
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun confirmResetAllAppOps(
        activity: AppCompatActivity,
        targetPackageName: String,
        onConfirm: () -> Unit
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Reset all AppOps?")
            .setMessage("Reset all AppOps modes for $targetPackageName back to system defaults?")
            .setPositiveButton("Reset") { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun showCustomPermissionDialog(
        activity: AppCompatActivity,
        onApply: (permName: String, grant: Boolean) -> Unit
    ) {
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, 0)
        }
        val (permInputLayout, etPerm) = createOutlinedTextInput(
            activity,
            "android.permission.WRITE_SECURE_SETTINGS"
        )
        container.addView(permInputLayout)

        MaterialAlertDialogBuilder(activity)
            .setTitle("Custom Permission")
            .setView(container)
            .setPositiveButton("Grant") { _, _ ->
                val p = etPerm.text?.toString()?.trim().orEmpty()
                if (p.isNotEmpty()) onApply(p, true)
            }
            .setNeutralButton("Revoke") { _, _ ->
                val p = etPerm.text?.toString()?.trim().orEmpty()
                if (p.isNotEmpty()) onApply(p, false)
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }

    fun showCustomAppOpDialog(
        activity: AppCompatActivity,
        onApply: (opName: String, mode: String) -> Unit
    ) {
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, 0)
        }
        val (opInputLayout, etOp) = createOutlinedTextInput(
            activity,
            "AppOp name (e.g. RUN_IN_BACKGROUND)"
        )
        container.addView(opInputLayout)

        val modes = listOf("allow", "ignore", "deny", "default", "foreground")
        val rg = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        modes.forEachIndexed { idx, mode ->
            val rb = MaterialRadioButton(activity).apply {
                id = View.generateViewId()
                text = mode
                tag = mode
                minHeight = (44 * dp).toInt()
                isChecked = idx == 0
            }
            rg.addView(rb)
        }
        container.addView(rg)

        MaterialAlertDialogBuilder(activity)
            .setTitle("Custom AppOp")
            .setView(container)
            .setPositiveButton("Apply") { _, _ ->
                val op = etOp.text?.toString()?.trim().orEmpty()
                val checkedView = rg.findViewById<MaterialRadioButton>(rg.checkedRadioButtonId)
                val mode = checkedView?.tag?.toString() ?: "allow"
                if (op.isNotEmpty()) {
                    onApply(op, mode)
                }
            }
            .setNegativeButton("Cancel", null)
            .showLifecycleAware(activity)
    }
}
