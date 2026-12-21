package com.loclab.freelocation.ui.view

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellIdentityNr
import android.telephony.TelephonyManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.FragmentViewListBinding
import com.loclab.freelocation.databinding.ItemInfoCardBinding
import com.loclab.freelocation.ui.MainFabHandler
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.CellTowerSynthesizer
import kotlinx.coroutines.launch

class ViewCellFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentViewListBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: SimpleInfoAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentViewListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = SimpleInfoAdapter(R.drawable.ic_cell)
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.setHasFixedSize(true)
        binding.recyclerView.adapter = adapter
        val app = LocLabApp.from(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect {
                if (_binding != null) refreshCells()
            }
        }
        refreshCells()
    }

    override fun onMainFabClick() {
        refreshCells()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun refreshCells() {
        val ctx = context ?: return
        val app = LocLabApp.from(ctx)
        val snap = app.controller.snapshot.value
        val loc = snap.currentLocation
        if (snap.isAnyMocking && app.prefs.cellsEnabled && loc != null) {
            val cluster = CellTowerSynthesizer.synthesizeCluster(
                loc.latitude,
                loc.longitude,
                app.prefs.chinaCellCarrier
            )
            val rows = cluster.map { c ->
                val role = if (c.registered) getString(R.string.cell_simulated_badge, c.regionLabel) else "${c.operatorName} • Neighbor"
                "LTE - ${c.ci} (${c.operatorName})" to
                    "$role\nTAC:${c.tac}, PCI:${c.pci}, MCC:${c.mcc}, MNC:${c.mncString}, B${c.band}/${c.earfcn}, ${c.rsrpDbm} dBm"
            }
            adapter.submitList(rows)
            binding.tvEmpty.visibility = View.GONE
            return
        }

        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val list = runCatching { tm?.allCellInfo.orEmpty() }.getOrDefault(emptyList())
        val rows = list.map { info ->
            when (info) {
                is CellInfoGsm -> {
                    val id = info.cellIdentity
                    "GSM - ${id.cid}" to "LAC:${id.lac}, MNC:${id.mnc}, MCC:${id.mcc}, Signal:${info.cellSignalStrength.dbm} dBm"
                }
                is CellInfoLte -> {
                    val id = info.cellIdentity
                    "LTE - ${id.ci}" to "TAC:${id.tac}, MNC:${id.mnc}, MCC:${id.mcc}, Signal:${info.cellSignalStrength.dbm} dBm"
                }
                is CellInfoWcdma -> {
                    val id = info.cellIdentity
                    "WCDMA - ${id.cid}" to "LAC:${id.lac}, MNC:${id.mnc}, MCC:${id.mcc}, Signal:${info.cellSignalStrength.dbm} dBm"
                }
                is CellInfoCdma -> {
                    val id = info.cellIdentity
                    "CDMA - ${id.basestationId}" to "NID:${id.networkId}, SID:${id.systemId}, Signal:${info.cellSignalStrength.dbm} dBm"
                }
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info is CellInfoNr) {
                        val id = info.cellIdentity as? CellIdentityNr
                        "NR - ${id?.nci}" to "TAC:${id?.tac}, Signal:${info.cellSignalStrength.dbm} dBm"
                    } else {
                        "Cell" to info.toString().take(80)
                    }
                }
            }
        }
        adapter.submitList(rows)
        binding.tvEmpty.setText(R.string.msg_no_cells)
        binding.tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

internal class SimpleInfoAdapter(
    private val iconRes: Int
) : androidx.recyclerview.widget.ListAdapter<Pair<String, String>, SimpleInfoAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        return VH(ItemInfoCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val (title, sub) = getItem(position)
        holder.binding.ivIcon.setImageResource(iconRes)
        holder.binding.ivIcon.setColorFilter(
            SkinManager.resolveColor(holder.itemView.context, R.attr.loclabPrimary, R.color.colorPrimary)
        )
        holder.binding.tvTitle.text = title
        holder.binding.tvSubtitle.text = sub
        holder.binding.btnAction.visibility = View.GONE
    }

    class VH(val binding: ItemInfoCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : androidx.recyclerview.widget.DiffUtil.ItemCallback<Pair<String, String>>() {
            override fun areItemsTheSame(a: Pair<String, String>, b: Pair<String, String>): Boolean = a.first == b.first && a.second == b.second
            override fun areContentsTheSame(a: Pair<String, String>, b: Pair<String, String>): Boolean = a == b
        }
    }
}
