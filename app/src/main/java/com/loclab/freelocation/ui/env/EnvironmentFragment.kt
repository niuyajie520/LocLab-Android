package com.loclab.freelocation.ui.env

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.FragmentEnvironmentBinding
import com.loclab.freelocation.databinding.ItemHistoryCardBinding
import com.loclab.freelocation.env.ActiveEnvironment
import com.loclab.freelocation.env.EnvironmentScanner
import com.loclab.freelocation.env.RealLocationFetcher
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.ui.MainFabHandler
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 环境快照：采集当前真实的 Wi‑Fi/基站/蓝牙，保存，之后连同位置一起回放。 */
class EnvironmentFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentEnvironmentBinding? = null
    private val binding get() = _binding!!
    private lateinit var app: LocLabApp
    private lateinit var adapter: SnapshotAdapter
    private var scanning = false

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true || hasFineLocation()) {
            capture()
        } else {
            toast(R.string.env_permission_denied)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentEnvironmentBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        app = LocLabApp.from(requireContext())
        adapter = SnapshotAdapter(onClick = ::showDetail)
        binding.recyclerEnv.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerEnv.adapter = adapter
        binding.btnEnvCapture.setOnClickListener { onMainFabClick() }
        binding.btnEnvClear.setOnClickListener { setActive(null) }

        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect { snap ->
                val b = _binding ?: return@collect
                b.tvEnvNotice.visibility = if (snap.activeMode == RunMode.ROOT) View.GONE else View.VISIBLE
            }
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onMainFabClick() {
        if (scanning) return
        val snap = app.controller.snapshot.value
        if (snap.isMockingLocation || snap.isMockingRoute) {
            toast(R.string.env_stop_mock_first)
            return
        }
        val missing = EnvironmentScanner.requiredPermissions().filter {
            ContextCompat.checkSelfPermission(requireContext(), it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray()) else capture()
    }

    private fun capture() {
        if (scanning || !hasFineLocation()) return
        scanning = true
        setBusy(true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val ctx = requireContext().applicationContext
                val loc = RealLocationFetcher.fetch(ctx)
                if (loc == null) {
                    toast(R.string.env_no_location)
                    return@launch
                }
                val res = EnvironmentScanner.scan(ctx)
                if (res.wifi.isEmpty() && res.cells.isEmpty() && res.bluetooth.isEmpty()) {
                    toast(R.string.env_nothing_found)
                    return@launch
                }
                skipNotes(res).takeIf { it.isNotEmpty() }?.let { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() }
                val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
                askName(getString(R.string.env_default_name, stamp)) { label ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        val snap = EnvironmentSnapshot(
                            label = label,
                            latitude = loc.latitude,
                            longitude = loc.longitude,
                            wifi = res.wifi,
                            cells = res.cells,
                            bluetooth = res.bluetooth
                        )
                        app.repo.addSnapshot(snap)
                        toast(getString(R.string.env_saved, label))
                        reload()
                    }
                }
            } finally {
                scanning = false
                setBusy(false)
            }
        }
    }

    private fun skipNotes(r: EnvironmentScanner.Result): String = buildList {
        if (r.wifiSkip == EnvironmentScanner.Skip.DISABLED) add(getString(R.string.env_skipped_wifi_off))
        when (r.bluetoothSkip) {
            EnvironmentScanner.Skip.DISABLED -> add(getString(R.string.env_skipped_bt_off))
            EnvironmentScanner.Skip.NO_PERMISSION -> add(getString(R.string.env_skipped_bt_permission))
            else -> Unit
        }
    }.joinToString("\n")

    private fun askName(initial: String, onOk: (String) -> Unit) {
        val input = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(initial)
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(requireContext()).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.env_name_title)
            .setView(box)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                onOk(input.text?.toString()?.trim().orEmpty().ifEmpty { initial })
            }
            .show()
    }

    private fun showDetail(s: EnvironmentSnapshot) {
        val msg = buildString {
            // 坐标用 LTR 隔离，阿拉伯语界面下负号和逗号不会被重排
            append('\u2066').append(String.format(Locale.US, "%.6f, %.6f", s.latitude, s.longitude)).append('\u2069').append('\n')
            append(dateText(s.createdAt)).append("\n\n")
            append(getString(R.string.env_detail_wifi, s.wifi.size)).append('\n')
            if (s.wifi.isEmpty()) append("  ").append(getString(R.string.env_detail_none)).append('\n')
            s.wifi.take(12).forEach { w ->
                append("  ").append(w.ssid.ifBlank { "<hidden>" }).append("  ").append(w.rssi).append(" dBm\n")
            }
            if (s.wifi.size > 12) append("  …\n")
            append('\n').append(getString(R.string.env_detail_cells, s.cells.size)).append('\n')
            if (s.cells.isEmpty()) append("  ").append(getString(R.string.env_detail_none)).append('\n')
            s.cells.take(10).forEach { c ->
                append("  ").append(c.type.name).append(' ').append(c.mcc).append('-').append(c.mnc)
                    .append("  ").append(c.area).append('/').append(c.cid)
                    .append("  ").append(c.dbm).append(" dBm")
                if (c.registered) append(" ★")
                append('\n')
            }
            append('\n').append(getString(R.string.env_detail_bt, s.bluetooth.size)).append('\n')
            if (s.bluetooth.isEmpty()) append("  ").append(getString(R.string.env_detail_none)).append('\n')
            s.bluetooth.take(10).forEach { d ->
                append("  ").append(d.name.ifBlank { d.address }).append('\n')
            }
            append('\n').append(getString(R.string.env_far_hint))
        }
        AlertDialog.Builder(requireContext())
            .setTitle(s.label)
            .setMessage(msg)
            .setPositiveButton(R.string.env_apply) { _, _ -> apply(s) }
            .setNeutralButton(R.string.env_rename) { _, _ ->
                askName(s.label) { label ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        app.repo.renameSnapshot(s.id, label)
                        if (ActiveEnvironment.get()?.id == s.id) ActiveEnvironment.set(s.copy(label = label))
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.action_delete) { _, _ -> confirmDelete(s) }
            .show()
    }

    private fun confirmDelete(s: EnvironmentSnapshot) {
        AlertDialog.Builder(requireContext())
            .setMessage(getString(R.string.env_delete_confirm, s.label))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    app.repo.deleteSnapshot(s.id)
                    if (ActiveEnvironment.get()?.id == s.id) setActive(null)
                    if (!isAdded) return@launch
                    reload()
                    Toast.makeText(requireContext(), getString(R.string.msg_moved_to_trash, s.label), Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    /** 一键套用：记住快照 → 把采集点存为（或复用）一个历史位置 → 走正常的开始模拟流程。 */
    private fun apply(s: EnvironmentSnapshot) {
        viewLifecycleOwner.lifecycleScope.launch {
            setActive(s)
            val existing = app.repo.locations("").firstOrNull {
                ActiveEnvironment.isNear(it.latitude, it.longitude, s.latitude, s.longitude, 5.0) && it.name == s.label
            }
            val item = existing ?: MockLocationItem(name = s.label, latitude = s.latitude, longitude = s.longitude).let {
                it.copy(id = app.repo.addLocation(it))
            }
            app.prefs.selectedLocationId = item.id
            val rooted = (app.prefs.runMode ?: RunMode.NOROOT) == RunMode.ROOT
            toast(getString(if (rooted) R.string.env_applied else R.string.env_applied_noroot, s.label))
            if (app.controller.snapshot.value.isMockingLocation) {
                // 已经在模拟：直接换位置，桥接配置随之带上快照
                app.controller.startSingleLocation(item)
            } else {
                (activity as? MainActivity)?.openLocationAndStart()
            }
        }
    }

    private fun setActive(s: EnvironmentSnapshot?) {
        ActiveEnvironment.set(s)
        app.prefs.activeSnapshotId = s?.id ?: -1L
        // 正在模拟时立即把新的环境写进桥接配置
        app.controller.onCellConfigChanged()
        renderActive()
    }

    private fun reload() {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = app.repo.snapshots()
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.tvEnvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            renderActive()
        }
    }

    private fun renderActive() {
        val b = _binding ?: return
        val s = ActiveEnvironment.get()
        if (s == null) {
            b.tvEnvActiveTitle.setText(R.string.env_none_active)
            b.tvEnvActiveDetails.text = getString(R.string.env_far_hint)
            b.btnEnvClear.visibility = View.GONE
        } else {
            b.tvEnvActiveTitle.text = s.label
            b.tvEnvActiveDetails.text = getString(R.string.env_active_counts, s.wifi.size, s.cells.size, s.bluetooth.size)
            b.btnEnvClear.visibility = View.VISIBLE
        }
    }

    private fun setBusy(busy: Boolean) {
        val b = _binding ?: return
        b.progressEnvScan.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnEnvCapture.isEnabled = !busy
        b.btnEnvCapture.setText(if (busy) R.string.env_scanning else R.string.env_capture)
    }

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun dateText(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun toast(res: Int) = toast(getString(res))

    private fun toast(msg: String) {
        context?.let { Toast.makeText(it, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

private class SnapshotAdapter(
    private val onClick: (EnvironmentSnapshot) -> Unit
) : ListAdapter<EnvironmentSnapshot, SnapshotAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHistoryCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = getItem(position)
        val ctx = holder.binding.root.context
        val active = ActiveEnvironment.get()?.id == s.id
        holder.binding.ivBadge.setImageResource(R.drawable.ic_environment)
        holder.binding.tvTitle.text = s.label
        holder.binding.tvPinned.visibility = if (active) View.VISIBLE else View.GONE
        holder.binding.tvPinned.text = ctx.getString(R.string.env_active_label)
        holder.binding.tvSubLabel.text = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(s.createdAt))
        holder.binding.tvSubValue.text = ctx.getString(R.string.env_active_counts, s.wifi.size, s.cells.size, s.bluetooth.size)
        holder.binding.root.setOnClickListener { onClick(s) }
    }

    class VH(val binding: ItemHistoryCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<EnvironmentSnapshot>() {
            override fun areItemsTheSame(a: EnvironmentSnapshot, b: EnvironmentSnapshot): Boolean = a.id == b.id
            override fun areContentsTheSame(a: EnvironmentSnapshot, b: EnvironmentSnapshot): Boolean = a == b
        }
    }
}
