package anu.autotcpip.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import anu.autotcpip.R
import com.google.android.material.card.MaterialCardView
import java.util.Locale

internal class AppDetailListAdapter(
    context: Context,
    private val onAppOpClicked: (AppOpItem) -> Unit,
    private val onPermissionClicked: (PermItem) -> Unit
) : BaseAdapter() {

    private val inflater = LayoutInflater.from(context)
    private val colorOk = ContextCompat.getColor(context, R.color.status_ok_fg)
    private val colorOff = ContextCompat.getColor(context, R.color.status_off_fg)
    private val colorNeutral = ContextCompat.getColor(context, R.color.status_neutral_fg)

    private var showingAppOps: Boolean = false
    private var perms: List<PermItem> = emptyList()
    private var appOps: List<AppOpItem> = emptyList()
    private var busyKeys: Set<String> = emptySet()

    fun submitState(
        showingAppOps: Boolean,
        perms: List<PermItem>,
        appOps: List<AppOpItem>,
        busyKeys: Set<String>
    ) {
        this.showingAppOps = showingAppOps
        this.perms = perms
        this.appOps = appOps
        this.busyKeys = busyKeys
        notifyDataSetChanged()
    }

    override fun getCount(): Int = if (showingAppOps) appOps.size else perms.size

    override fun getItem(position: Int): Any =
        if (showingAppOps) appOps[position] else perms[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: inflater.inflate(R.layout.item_permission_row, parent, false)
        val holder = (view.tag as? RowHolder) ?: RowHolder(
            card = view.findViewById(R.id.cardPermRow),
            tvTitle = view.findViewById(R.id.tvPermTitle),
            tvSubtitle = view.findViewById(R.id.tvPermSubtitle),
            tvState = view.findViewById(R.id.tvPermState),
            btnAction = view.findViewById(R.id.btnPermAction)
        ).also { view.tag = it }

        if (showingAppOps) {
            val item = appOps[position]
            val busy = item.opName in busyKeys
            holder.tvTitle.text = item.opName
            holder.tvSubtitle.text = if (item.isExplicitlySet) "Reported by cmd appops get" else "Standard AppOp"
            holder.tvState.text = "MODE: ${item.mode.uppercase(Locale.ROOT)}"
            holder.tvState.setTextColor(
                when (item.mode.lowercase(Locale.ROOT)) {
                    "allow", "foreground" -> colorOk
                    "ignore", "deny" -> colorOff
                    else -> colorNeutral
                }
            )
            holder.btnAction.isEnabled = !busy
            holder.card.isEnabled = !busy
            holder.btnAction.text = if (busy) "..." else "Mode"
            val opClick = View.OnClickListener {
                if (item.opName !in busyKeys) onAppOpClicked(item)
            }
            holder.btnAction.setOnClickListener(opClick)
            holder.card.setOnClickListener(opClick)
        } else {
            val item = perms[position]
            val busy = item.name in busyKeys
            holder.tvTitle.text = item.shortName
            holder.tvSubtitle.text = item.name
            holder.tvState.text = "${item.protectionLabel} • ${if (item.isGranted) "GRANTED" else "NOT GRANTED"}"
            holder.tvState.setTextColor(if (item.isGranted) colorOk else colorOff)
            holder.btnAction.isEnabled = !busy
            holder.card.isEnabled = !busy
            holder.btnAction.text = when {
                busy -> "..."
                item.isGranted -> "Revoke"
                else -> "Grant"
            }
            val clickAction = View.OnClickListener {
                if (item.name !in busyKeys) onPermissionClicked(item)
            }
            holder.btnAction.setOnClickListener(clickAction)
            holder.card.setOnClickListener(clickAction)
        }
        return view
    }

    private data class RowHolder(
        val card: MaterialCardView,
        val tvTitle: TextView,
        val tvSubtitle: TextView,
        val tvState: TextView,
        val btnAction: Button
    )
}
