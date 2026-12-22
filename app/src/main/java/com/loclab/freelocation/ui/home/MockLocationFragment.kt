package com.loclab.freelocation.ui.home

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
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
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.ui.settings.SetupGuideActivity
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.databinding.DialogAuthConfirmBinding
import com.loclab.freelocation.databinding.DialogFabChooserBinding
import com.loclab.freelocation.databinding.FragmentMockLocationBinding
import com.loclab.freelocation.databinding.ItemHistoryCardBinding
import com.loclab.freelocation.engine.NoRootMockEngine
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.ui.MainFabHandler
import com.loclab.freelocation.ui.dialogs.CaptureLocationDialog
import com.loclab.freelocation.ui.dialogs.ImportLocationDialog
import com.loclab.freelocation.ui.map.EditLocationActivity
import com.loclab.freelocation.ui.map.MapPickerActivity
import com.loclab.freelocation.ui.settings.RootDiagnosticsActivity
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MockLocationFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentMockLocationBinding? = null
    private val binding get() = _binding!!
    private lateinit var app: LocLabApp
    private lateinit var adapter: LocationHistoryAdapter
    private var selectedTarget: MockLocationItem? = null
    private var mapPreview: MapPreview? = null
    private var pendingStartAfterPerm = false
    private var searchJob: Job? = null

    private val mapPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data ?: return@registerForActivityResult
            if (result.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
            val lat = data.getDoubleExtra(MapPickerActivity.EXTRA_LAT, Double.NaN)
            val lng = data.getDoubleExtra(MapPickerActivity.EXTRA_LNG, Double.NaN)
            val name = data.getStringExtra(MapPickerActivity.EXTRA_NAME).orEmpty()
            val addr = data.getStringExtra(MapPickerActivity.EXTRA_ADDRESS).orEmpty()
            if (CoordinateParser.isValid(lat, lng)) {
                saveAndSelect(
                    MockLocationItem(
                        name = name.ifBlank { String.format(Locale.US, "%.6f, %.6f", lat, lng) },
                        address = addr,
                        latitude = lat,
                        longitude = lng
                    )
                )
            }
        }

    private val importFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            viewLifecycleOwner.lifecycleScope.launch {
                val parsed = withContext(AppDispatchers.io) {
                    runCatching {
                        val text = requireContext().contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.readText().orEmpty()
                        CoordinateParser.parse(text)
                    }.getOrNull()
                }
                if (!isAdded) return@launch
                if (parsed != null) {
                    ImportLocationDialog.showConfirm(requireContext(), parsed) { saveAndSelect(it) }
                } else {
                    Toast.makeText(requireContext(), R.string.msg_import_parse_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val fine = result[Manifest.permission.ACCESS_FINE_LOCATION] == true
            val coarse = result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if ((fine || coarse) && pendingStartAfterPerm) {
                pendingStartAfterPerm = false
                continueStartFlow()
            }
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMockLocationBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        app = LocLabApp.from(requireContext())
        mapPreview = MapPreview(binding.mapPreviewHost).also { it.attach() }
        binding.mapPreviewTouch.setOnClickListener { openMapPicker() }
        adapter = LocationHistoryAdapter(
            onClick = { selectTarget(it) },
            onLongClick = { anchor, item -> showItemMenu(anchor, item) }
        )
        binding.recyclerHistory.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerHistory.setHasFixedSize(true)
        binding.recyclerHistory.adapter = adapter

        binding.btnStartStop.setOnClickListener {
            if (app.controller.snapshot.value.isAnyMocking) app.controller.stopMock()
            else beginStartFlow()
        }

        binding.btnCellsToggle.setOnClickListener {
            val next = !app.prefs.cellsEnabled
            app.controller.setCellsEnabled(next)
            updateCellsTint(next)
            if (next && (app.prefs.runMode ?: RunMode.NOROOT) != RunMode.ROOT) {
                Toast.makeText(requireContext(), R.string.msg_cells_require_root, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnQuickCampusRun.setOnClickListener {
            startActivity(Intent(requireContext(), com.loclab.freelocation.ui.run.CampusRunActivity::class.java))
        }

        binding.switchJoystick.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !Settings.canDrawOverlays(requireContext())) {
                binding.switchJoystick.isChecked = false
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.dialog_overlay_title)
                    .setMessage(R.string.dialog_overlay_msg)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${requireContext().packageName}")
                            )
                        )
                    }
                    .show()
                return@setOnCheckedChangeListener
            }
            app.controller.setJoystickActive(isChecked)
        }

        binding.btnSearchToggle.setOnClickListener {
            val visible = binding.etSearch.visibility == View.VISIBLE
            binding.etSearch.visibility = if (visible) View.GONE else View.VISIBLE
            if (visible) {
                binding.etSearch.setText("")
                reloadHistory("")
            }
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchJob?.cancel()
                val q = s?.toString().orEmpty()
                searchJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(150L)
                    reloadHistory(q)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect { snap ->
                val b = _binding ?: return@collect
                val active = snap.isAnyMocking
                b.btnStartStop.setText(if (active) R.string.action_stop_mock else R.string.action_start_mock)
                val ctx = requireContext()
                val btnBg = if (active) {
                    ContextCompat.getColor(ctx, R.color.errorText)
                } else {
                    com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabPrimary, R.color.colorPrimary)
                }
                val btnFg = if (active) {
                    ContextCompat.getColor(ctx, R.color.onErrorText)
                } else {
                    com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabOnPrimary, R.color.monetOnPrimary)
                }
                b.btnStartStop.backgroundTintList = ColorStateList.valueOf(btnBg)
                b.btnStartStop.setTextColor(btnFg)
                b.btnStartStop.iconTint = ColorStateList.valueOf(btnFg)
                val dotColor = if (active) {
                    ContextCompat.getColor(ctx, R.color.successText)
                } else {
                    com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabPrimary, R.color.colorPrimary)
                }
                (b.dotHeroBadge.background?.mutate() as? GradientDrawable)?.setColor(dotColor)
                b.tvHeroBadge.setText(if (active) R.string.status_mocking_loc else R.string.label_target_location)
                updateCellsTint(snap.cellsMockEnabled)
                updateJoystickTile(snap.joystickActive)
                if (b.switchJoystick.isChecked != snap.joystickActive) b.switchJoystick.isChecked = snap.joystickActive
                if (snap.lastError != null && !snap.isAnyMocking) {
                    Toast.makeText(requireContext(), snap.lastError, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        mapPreview?.onResume()
        val q = binding.etSearch.text?.toString().orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            val (list, target) = withContext(AppDispatchers.io) {
                val all = app.repo.locations(q)
                val sel = app.repo.location(app.prefs.selectedLocationId) ?: all.firstOrNull()
                all to sel
            }
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.emptyState.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            selectedTarget = target
            renderTarget(target)
            if (arguments?.getBoolean(ARG_AUTO_START) == true) {
                arguments?.remove(ARG_AUTO_START)
                if (target != null && !app.controller.snapshot.value.isMockingLocation) beginStartFlow()
            }
        }
    }

    override fun onMainFabClick() {
        val sheet = BottomSheetDialog(requireContext())
        val sheetBinding = DialogFabChooserBinding.inflate(layoutInflater)
        sheetBinding.optSelectMap.setOnClickListener {
            sheet.dismiss()
            openMapPicker()
        }
        sheetBinding.optCapture.setOnClickListener {
            sheet.dismiss()
            if (!hasLocationPermission()) {
                permissionLauncher.launch(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                )
                return@setOnClickListener
            }
            CaptureLocationDialog.show(requireContext(), viewLifecycleOwner.lifecycleScope) { saveAndSelect(it) }
        }
        sheetBinding.optImport.setOnClickListener {
            sheet.dismiss()
            ImportLocationDialog.show(
                requireContext(),
                onImportFromFile = { importFileLauncher.launch(arrayOf("*/*")) },
                onConfirmed = { item ->
                    saveAndSelect(item)
                    Toast.makeText(requireContext(), R.string.msg_import_success, Toast.LENGTH_SHORT).show()
                }
            )
        }
        sheet.setContentView(sheetBinding.root)
        sheet.show()
    }

    private fun openMapPicker() {
        val intent = Intent(requireContext(), MapPickerActivity::class.java).apply {
            selectedTarget?.let {
                putExtra(MapPickerActivity.EXTRA_LAT, it.latitude)
                putExtra(MapPickerActivity.EXTRA_LNG, it.longitude)
            }
        }
        mapPickerLauncher.launch(intent)
    }

    private fun saveAndSelect(item: MockLocationItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = withContext(AppDispatchers.io) {
                val id = app.repo.addLocation(item)
                item.copy(id = id)
            }
            if (!isAdded) return@launch
            selectTarget(saved)
            reloadHistory(binding.etSearch.text?.toString().orEmpty())
        }
    }

    private fun selectTarget(item: MockLocationItem) {
        selectedTarget = item
        app.prefs.selectedLocationId = item.id
        renderTarget(item)
        // 正在模拟单点时换地点：直接热切换过去，不用先停止再开始（停掉的空档里高德等会先拿到真实位置）
        val snap = app.controller.snapshot.value
        if (snap.isMockingLocation && !snap.isMockingRoute) {
            app.controller.startSingleLocation(item)
            Toast.makeText(requireContext(), getString(R.string.msg_switched_to, item.name), Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderTarget(item: MockLocationItem?) {
        val b = _binding ?: return
        mapPreview?.show(item?.latitude, item?.longitude)
        if (item == null) {
            b.tvTargetTitle.setText(R.string.hint_no_target_selected)
            b.tvTargetSubtitle.visibility = View.GONE
            b.layoutCoordsRow.visibility = View.GONE
            return
        }
        b.tvTargetTitle.text = item.name
        val sub = item.subtitle()
        if (sub.isNotBlank() && sub != item.name) {
            b.tvTargetSubtitle.text = sub
            b.tvTargetSubtitle.visibility = View.VISIBLE
        } else {
            b.tvTargetSubtitle.visibility = View.GONE
        }
        b.layoutCoordsRow.visibility = View.VISIBLE
        b.tvTargetCoords.text = item.formatLatLng()
    }

    private fun updateCellsTint(enabled: Boolean) {
        val ctx = context ?: return
        val b = _binding ?: return
        val bg = if (enabled) {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabSecondaryContainer, R.color.monetSecondaryContainer)
        } else {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabCardBg, R.color.cardBackground)
        }
        val iconColor = if (enabled) {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabOnSecondaryContainer, R.color.monetOnSecondaryContainer)
        } else {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabTextMuted, R.color.textMuted)
        }
        val subColor = if (enabled) iconColor else com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabTextMuted, R.color.textMuted)
        b.btnCellsToggle.setCardBackgroundColor(bg)
        b.btnCellsToggle.strokeWidth = if (enabled) 0 else (resources.displayMetrics.density).toInt().coerceAtLeast(1)
        b.ivCellsIcon.setColorFilter(iconColor)
        b.tvCellsStatus.setText(if (enabled) R.string.status_on else R.string.status_off)
        b.tvCellsStatus.setTextColor(subColor)
    }

    private fun updateJoystickTile(enabled: Boolean) {
        val ctx = context ?: return
        val b = _binding ?: return
        val bg = if (enabled) {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabSecondaryContainer, R.color.monetSecondaryContainer)
        } else {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabCardBg, R.color.cardBackground)
        }
        val subColor = if (enabled) {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabOnSecondaryContainer, R.color.monetOnSecondaryContainer)
        } else {
            com.loclab.freelocation.ui.SkinManager.resolveColor(ctx, R.attr.loclabTextMuted, R.color.textMuted)
        }
        b.cardJoystickTile.setCardBackgroundColor(bg)
        b.cardJoystickTile.strokeWidth = if (enabled) 0 else (resources.displayMetrics.density).toInt().coerceAtLeast(1)
        b.tvJoystickStatus.setText(if (enabled) R.string.status_on else R.string.status_off)
        b.tvJoystickStatus.setTextColor(subColor)
    }

    private fun reloadHistory(query: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = app.repo.locations(query)
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.emptyState.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showItemMenu(anchor: View, item: MockLocationItem) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, if (item.pinned) R.string.action_unpin else R.string.action_pin_to_top)
        popup.menu.add(0, 2, 1, R.string.action_edit)
        popup.menu.add(0, 3, 2, R.string.action_delete)
        popup.menu.add(0, 4, 3, R.string.action_share)
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> viewLifecycleOwner.lifecycleScope.launch {
                    app.repo.setLocationPinned(item.id, !item.pinned)
                    reloadHistory(binding.etSearch.text?.toString().orEmpty())
                }
                2 -> startActivity(
                    Intent(requireContext(), EditLocationActivity::class.java)
                        .putExtra(EditLocationActivity.EXTRA_LOCATION_ID, item.id)
                )
                3 -> viewLifecycleOwner.lifecycleScope.launch {
                    val next = withContext(AppDispatchers.io) {
                        app.repo.deleteLocation(item.id)
                        if (selectedTarget?.id == item.id) app.repo.locations().firstOrNull() else selectedTarget
                    }
                    if (!isAdded) return@launch
                    if (selectedTarget?.id == item.id) {
                        selectedTarget = next
                        app.prefs.selectedLocationId = next?.id ?: -1L
                        renderTarget(next)
                    }
                    reloadHistory(binding.etSearch.text?.toString().orEmpty())
                    Toast.makeText(requireContext(), getString(R.string.msg_moved_to_trash, item.name), Toast.LENGTH_SHORT).show()
                }
                4 -> {
                    val scode = CoordinateParser.encodeSCode(item)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, "${item.name}\n${item.formatLatLng()}\n$scode")
                    }
                    startActivity(Intent.createChooser(send, getString(R.string.action_share)))
                }
            }
            true
        }
        popup.show()
    }

    private fun beginStartFlow() {
        if (selectedTarget == null) {
            Toast.makeText(requireContext(), R.string.msg_select_target_first, Toast.LENGTH_SHORT).show()
            return
        }
        if (app.prefs.runMode == null) {
            (activity as? MainActivity)?.showRunModeDialog { continueStartFlow() }
            return
        }
        continueStartFlow()
    }

    private fun continueStartFlow(hookChecked: Boolean = false) {
        val target = selectedTarget ?: return
        val mode = app.prefs.runMode ?: RunMode.NOROOT

        // LSPosed/Vector 认到了模块但系统框架没注入（作用域被清空等）：高德这类 App 会继续显示真实位置，先提醒
        if (!hookChecked &&
            SetupGuideActivity.warnIfSystemHookMissing(requireActivity()) { continueStartFlow(hookChecked = true) }
        ) return

        if (!hasLocationPermission()) {
            pendingStartAfterPerm = true
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms += Manifest.permission.POST_NOTIFICATIONS
            permissionLauncher.launch(perms.toTypedArray())
            return
        }

        if (mode == RunMode.ROOT) {
            viewLifecycleOwner.lifecycleScope.launch {
                val env = withContext(AppDispatchers.io) { RootShell.detectEnvironment() }
                if (!isAdded) return@launch
                app.controller.updateRootStatus(env.summaryLine())
                if (!env.hasRootAccess) {
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.dialog_root_unavailable_title)
                        .setMessage(R.string.dialog_root_unavailable_msg)
                        .setNegativeButton(R.string.action_open_diagnostics) { _, _ ->
                            startActivity(Intent(requireContext(), RootDiagnosticsActivity::class.java))
                        }
                        .setPositiveButton(R.string.action_switch_noroot) { _, _ ->
                            app.controller.setRunMode(RunMode.NOROOT)
                            continueStartFlow()
                        }
                        .show()
                } else {
                    app.controller.startSingleLocation(target)
                }
            }
            return
        }

        if (!NoRootMockEngine.isMockLocationPermitted(requireContext())) {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.dialog_mock_perm_title)
                .setMessage(R.string.dialog_mock_perm_msg)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                }
                .show()
            return
        }

        if (!NoRootMockEngine.hasUsageAccess(requireContext()) && !app.prefs.usageAccessAsked) {
            app.prefs.usageAccessAsked = true
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.dialog_usage_access_title)
                .setMessage(R.string.dialog_usage_access_msg)
                .setNegativeButton(R.string.action_skip) { _, _ -> showAuthorizationOrStart(target) }
                .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                }
                .show()
            return
        }

        showAuthorizationOrStart(target)
    }

    private fun showAuthorizationOrStart(target: MockLocationItem) {
        if (app.prefs.authRememberedNoRoot) {
            app.controller.startSingleLocation(target)
            maybeShowBatteryTip()
            return
        }
        val authBinding = DialogAuthConfirmBinding.inflate(layoutInflater)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.dialog_auth_title)
            .setView(authBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm_allowed) { _, _ ->
                app.prefs.authRememberedNoRoot = authBinding.cbRememberAuth.isChecked
                app.controller.startSingleLocation(target)
                maybeShowBatteryTip()
            }
            .show()
    }

    private fun maybeShowBatteryTip() {
        if (app.prefs.batteryTipShown) return
        val pm = requireContext().getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(requireContext().packageName)) return
        app.prefs.batteryTipShown = true
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.dialog_battery_title)
            .setMessage(R.string.dialog_battery_msg)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
            .show()
    }

    private fun hasLocationPermission(): Boolean {
        val ctx = requireContext()
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val ARG_AUTO_START = "auto_start"

        /** [autoStart]：显示出来后立刻开始模拟当前选中的位置（环境快照「一键套用」用）。 */
        fun newInstance(autoStart: Boolean = false) = MockLocationFragment().apply {
            if (autoStart) arguments = Bundle().apply { putBoolean(ARG_AUTO_START, true) }
        }
    }

    override fun onPause() {
        mapPreview?.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        mapPreview?.onDestroyView()
        mapPreview = null
        searchJob?.cancel()
        super.onDestroyView()
        _binding = null
    }
}

private class LocationHistoryAdapter(
    private val onClick: (MockLocationItem) -> Unit,
    private val onLongClick: (View, MockLocationItem) -> Unit
) : ListAdapter<MockLocationItem, LocationHistoryAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHistoryCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.binding.tvTitle.text = item.name
        holder.binding.tvSubValue.text = item.formatLatLng()
        holder.binding.tvPinned.visibility = if (item.pinned) View.VISIBLE else View.GONE
        holder.binding.root.setOnClickListener { onClick(item) }
        holder.binding.root.setOnLongClickListener { onLongClick(it, item); true }
    }

    class VH(val binding: ItemHistoryCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MockLocationItem>() {
            override fun areItemsTheSame(a: MockLocationItem, b: MockLocationItem): Boolean = a.id == b.id
            override fun areContentsTheSame(a: MockLocationItem, b: MockLocationItem): Boolean = a == b
        }
    }
}
