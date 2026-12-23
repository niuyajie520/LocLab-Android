package com.loclab.freelocation.ui.wifi

import com.loclab.freelocation.ui.markSelected
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.DialogAddWifiBinding
import com.loclab.freelocation.databinding.FragmentMockWifiBinding
import com.loclab.freelocation.databinding.ItemHistoryCardBinding
import com.loclab.freelocation.engine.EngineResult
import com.loclab.freelocation.ui.MainFabHandler
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MockWifiFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentMockWifiBinding? = null
    private val binding get() = _binding!!
    private lateinit var app: LocLabApp
    private lateinit var adapter: WifiHistoryAdapter
    private var selectedWifi: MockWifiItem? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMockWifiBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        app = LocLabApp.from(requireContext())
        adapter = WifiHistoryAdapter(
            onClick = { selectWifi(it) },
            onLongClick = { anchor, w -> showWifiMenu(anchor, w) }
        )
        binding.recyclerWifis.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerWifis.setHasFixedSize(true)
        binding.recyclerWifis.adapter = adapter

        binding.btnWifiStartStop.setOnClickListener {
            if (app.controller.snapshot.value.isMockingWifi) {
                app.controller.stopWifiMock()
                return@setOnClickListener
            }
            val wifi = selectedWifi ?: run {
                onMainFabClick()
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val res = withContext(AppDispatchers.io) { app.controller.startWifiMock(wifi) }
                if (!isAdded) return@launch
                if (res is EngineResult.Error) {
                    Toast.makeText(requireContext(), res.message, Toast.LENGTH_LONG).show()
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect { snap ->
                val b = _binding ?: return@collect
                renderStartButton(snap.isMockingWifi)
                b.tvWifiNotice.visibility = if (snap.activeMode == RunMode.ROOT) View.GONE else View.VISIBLE
            }
        }
    }

    override fun onResume() {
        super.onResume()
        binding.tvWifiNotice.visibility = if (app.prefs.runMode == RunMode.ROOT) View.GONE else View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val (list, sel) = withContext(AppDispatchers.io) {
                val all = app.repo.wifis()
                val cur = app.repo.wifi(app.prefs.selectedWifiId) ?: all.firstOrNull()
                all to cur
            }
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.tvEmptyWifi.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            selectWifi(sel)
            b.btnWifiStartStop.isEnabled = true
        }
    }

    override fun onMainFabClick() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_add_wifi_title)
            .setItems(arrayOf(getString(R.string.wifi_scan_nearby), getString(R.string.wifi_manual_entry))) { _, which ->
                if (which == 0) showScanPicker() else showManualDialog(null)
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun showScanPicker() {
        val wm = requireContext().applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val scanned = mutableListOf<MockWifiItem>()
        runCatching {
            val info = wm?.connectionInfo
            if (info != null && !info.ssid.isNullOrBlank() && info.ssid != "<unknown ssid>") {
                scanned += MockWifiItem(
                    ssid = info.ssid.trim('"'),
                    bssid = info.bssid ?: "02:00:00:00:00:00",
                    frequency = info.frequency,
                    level = info.rssi
                )
            }
        }
        runCatching {
            wm?.scanResults.orEmpty().sortedByDescending { it.level }.forEach { sr ->
                val ssid = sr.SSID.orEmpty()
                if (ssid.isNotBlank()) {
                    scanned += MockWifiItem(
                        ssid = ssid,
                        bssid = sr.BSSID,
                        frequency = sr.frequency,
                        level = sr.level,
                        capabilities = sr.capabilities.orEmpty()
                    )
                }
            }
        }
        if (scanned.isEmpty()) {
            Toast.makeText(requireContext(), R.string.msg_no_wifi, Toast.LENGTH_SHORT).show()
            showManualDialog(null)
            return
        }
        val labels = scanned.map { "${it.ssid} (${it.bssid} • ${it.level} dBm)" }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.wifi_scan_nearby)
            .setItems(labels) { _, i -> saveWifi(scanned[i], null) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showManualDialog(editing: MockWifiItem?) {
        val dbBinding = DialogAddWifiBinding.inflate(layoutInflater)
        if (editing != null) {
            dbBinding.etSsid.setText(editing.ssid)
            dbBinding.etBssid.setText(editing.bssid)
            dbBinding.etFrequency.setText(editing.frequency.toString())
            dbBinding.etLevel.setText(editing.level.toString())
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (editing == null) R.string.dialog_add_wifi_title else R.string.action_edit)
            .setView(dbBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val ssid = dbBinding.etSsid.text?.toString()?.trim().orEmpty()
                val bssid = dbBinding.etBssid.text?.toString()?.trim().orEmpty()
                if (ssid.isEmpty() || bssid.isEmpty()) {
                    Toast.makeText(requireContext(), "SSID / BSSID required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val freq = dbBinding.etFrequency.text?.toString()?.toIntOrNull() ?: 2437
                val level = dbBinding.etLevel.text?.toString()?.toIntOrNull() ?: -55
                saveWifi(
                    MockWifiItem(
                        id = editing?.id ?: 0L,
                        ssid = ssid,
                        bssid = bssid,
                        frequency = freq,
                        level = level,
                        pinned = editing?.pinned ?: false
                    ),
                    editing
                )
            }
            .show()
    }

    private fun saveWifi(item: MockWifiItem, editing: MockWifiItem?) {
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = withContext(AppDispatchers.io) {
                if (editing == null) {
                    val id = app.repo.addWifi(item)
                    item.copy(id = id)
                } else {
                    app.repo.updateWifi(item)
                    item
                }
            }
            if (!isAdded) return@launch
            selectWifi(saved)
            reload()
        }
    }

    private fun renderStartButton(active: Boolean) {
        _binding?.btnWifiStartStop?.setText(
            when {
                active -> R.string.action_stop_mock
                selectedWifi == null -> R.string.action_add_wifi_short
                else -> R.string.action_start_mock
            }
        )
    }

    private fun selectWifi(w: MockWifiItem?) {
        selectedWifi = w
        adapter.selectedId = w?.id
        val b = _binding ?: return
        renderStartButton(app.controller.snapshot.value.isMockingWifi)
        b.tvWifiDetails.visibility = if (w == null) View.GONE else View.VISIBLE
        if (w == null) {
            b.tvWifiTitle.setText(R.string.hint_no_wifi_selected)
            b.tvWifiDetails.text = ""
            return
        }
        app.prefs.selectedWifiId = w.id
        b.tvWifiTitle.text = w.ssid
        b.tvWifiDetails.text = "${w.bssid} • ${w.frequency} MHz • ${w.level} dBm"
    }

    private fun showWifiMenu(anchor: View, w: MockWifiItem) {
        val popup = PopupMenu(requireContext(), anchor, android.view.Gravity.END)
        popup.menu.add(0, 1, 0, if (w.pinned) R.string.action_unpin else R.string.action_pin_to_top)
        popup.menu.add(0, 2, 1, R.string.action_edit)
        popup.menu.add(0, 3, 2, R.string.action_delete)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> viewLifecycleOwner.lifecycleScope.launch {
                    app.repo.setWifiPinned(w.id, !w.pinned)
                    reload()
                }
                2 -> showManualDialog(w)
                3 -> viewLifecycleOwner.lifecycleScope.launch {
                    app.repo.deleteWifi(w.id)
                    if (!isAdded) return@launch
                    reload()
                    Toast.makeText(requireContext(), getString(R.string.msg_moved_to_trash, w.ssid.ifBlank { w.bssid }), Toast.LENGTH_SHORT).show()
                }
            }
            true
        }
        popup.show()
    }

    private fun reload() {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = app.repo.wifis()
            if (isAdded) adapter.submitList(list)
            _binding?.tvEmptyWifi?.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

private class WifiHistoryAdapter(
    private val onClick: (MockWifiItem) -> Unit,
    private val onLongClick: (View, MockWifiItem) -> Unit
) : ListAdapter<MockWifiItem, WifiHistoryAdapter.VH>(DIFF) {

    /** 当前目标，在列表里用描边标出来。 */
    var selectedId: Long? = null
        set(value) {
            if (field == value) return
            val changed = setOf(field, value)
            field = value
            currentList.forEachIndexed { i, item -> if (item.id in changed) notifyItemChanged(i) }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHistoryCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val w = getItem(position)
        holder.binding.ivBadge.setImageResource(R.drawable.ic_wifi)
        holder.binding.tvTitle.text = w.ssid
        holder.binding.tvSubLabel.text = "BSSID:"
        holder.binding.tvSubValue.text = "${w.bssid} (${w.level} dBm)"
        holder.binding.tvPinned.visibility = if (w.pinned) View.VISIBLE else View.GONE
        holder.binding.markSelected(w.id == selectedId)
        holder.binding.root.setOnClickListener { onClick(w) }
        holder.binding.root.setOnLongClickListener { onLongClick(it, w); true }
        holder.binding.btnMore.setOnClickListener { onLongClick(it, w) }
    }

    class VH(val binding: ItemHistoryCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MockWifiItem>() {
            override fun areItemsTheSame(a: MockWifiItem, b: MockWifiItem): Boolean = a.id == b.id
            override fun areContentsTheSame(a: MockWifiItem, b: MockWifiItem): Boolean = a == b
        }
    }
}
