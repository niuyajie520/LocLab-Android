package com.loclab.freelocation.ui.route

import com.loclab.freelocation.ui.markSelected
import com.loclab.freelocation.ui.dialogs.DialogField
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.databinding.DialogAddRouteBinding
import com.loclab.freelocation.databinding.FragmentMockRouteBinding
import com.loclab.freelocation.databinding.ItemHistoryCardBinding
import com.loclab.freelocation.engine.NoRootMockEngine
import com.loclab.freelocation.engine.RouteRecordingService
import com.loclab.freelocation.ui.MainFabHandler
import com.loclab.freelocation.ui.map.MapPickerActivity
import com.loclab.freelocation.ui.run.CampusRunActivity
import com.loclab.freelocation.ui.settings.SetupGuideActivity
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.GeoMath
import com.loclab.freelocation.util.GpxCodec
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MockRouteFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentMockRouteBinding? = null
    private val binding get() = _binding!!
    private lateinit var app: LocLabApp
    private lateinit var adapter: RouteHistoryAdapter
    private var searchJob: Job? = null

    private var startLat: Double? = null
    private var startLng: Double? = null
    private var startName: String = ""
    private var endLat: Double? = null
    private var endLng: Double? = null
    private var endName: String = ""
    private var pickingStart = true
    private var selectedRoute: MockRouteItem? = null

    private val mapLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val lat = data.getDoubleExtra(MapPickerActivity.EXTRA_LAT, Double.NaN)
            val lng = data.getDoubleExtra(MapPickerActivity.EXTRA_LNG, Double.NaN)
            val name = data.getStringExtra(MapPickerActivity.EXTRA_NAME).orEmpty()
            if (!CoordinateParser.isValid(lat, lng)) return@registerForActivityResult
            val label = name.ifBlank { String.format(Locale.US, "%.5f, %.5f", lat, lng) }
            if (pickingStart) {
                startLat = lat; startLng = lng; startName = label
                binding.tvStartPoint.text = label
            } else {
                endLat = lat; endLng = lng; endName = label
                binding.tvEndPoint.text = label
            }
            maybeSaveDraftRoute()
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMockRouteBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        _binding?.cardCampusRun?.setOnClickListener {
            startActivity(Intent(requireContext(), CampusRunActivity::class.java))
        }
        // 录制服务存好一条轨迹后刷新列表（drop(1) 跳过订阅时的当前值）
        viewLifecycleOwner.lifecycleScope.launch {
            RouteRecordingService.saved.drop(1).collect {
                _binding?.let { b -> reloadRoutes(b.etSearch.text?.toString().orEmpty()) }
            }
        }
        app = LocLabApp.from(requireContext())
        restoreHalfPick(savedInstanceState)
        adapter = RouteHistoryAdapter(
            onClick = { selectRoute(it) },
            onLongClick = { anchor, r -> showRouteMenu(anchor, r) }
        )
        binding.recyclerRoutes.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerRoutes.setHasFixedSize(true)
        binding.recyclerRoutes.adapter = adapter

        binding.rowStartPoint.setOnClickListener { showPointChooser(isStart = true) }
        binding.rowEndPoint.setOnClickListener { showPointChooser(isStart = false) }
        binding.btnSpeed.setOnClickListener { showSpeedDialog() }
        binding.switchRepeat.isChecked = app.prefs.routeRepeat
        binding.switchRepeat.setOnCheckedChangeListener { _, isChecked -> app.prefs.routeRepeat = isChecked }

        binding.btnRouteStartStop.setOnClickListener {
            if (app.controller.snapshot.value.isMockingRoute) app.controller.stopMock()
            else startCurrentRoute()
        }
        binding.btnRoutePause.setOnClickListener {
            app.controller.toggleRoutePause()
        }

        binding.btnSearchToggle.setOnClickListener {
            val show = binding.etSearch.visibility != View.VISIBLE
            binding.etSearch.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) {
                binding.etSearch.setText("")
                reloadRoutes("")
            }
        }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchJob?.cancel()
                val q = s?.toString().orEmpty()
                searchJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(150L)
                    reloadRoutes(q)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect { snap ->
                val b = _binding ?: return@collect
                b.btnRouteStartStop.setText(if (snap.isMockingRoute) R.string.action_stop_mock else R.string.action_start_mock)
                b.btnRoutePause.visibility = if (snap.isMockingRoute) View.VISIBLE else View.GONE
                b.btnRoutePause.setText(if (snap.isRoutePaused) R.string.action_resume else R.string.action_pause)
                b.layoutRouteProgress.visibility = if (snap.isMockingRoute) View.VISIBLE else View.GONE
                if (snap.isMockingRoute) {
                    b.progressRoute.progress = (snap.routeProgress * 1000).toInt()
                    b.tvRouteProgress.text = if (snap.isRoutePaused) {
                        String.format(Locale.US, getString(R.string.route_progress_paused_fmt), snap.routeDistanceMeters / 1000.0, snap.routeTotalMeters / 1000.0)
                    } else {
                        String.format(Locale.US, getString(R.string.route_progress_fmt), snap.routeDistanceMeters / 1000.0, snap.routeTotalMeters / 1000.0, snap.routeSpeedMps)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val q = binding.etSearch.text?.toString().orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            val (list, saved) = withContext(AppDispatchers.io) {
                val all = app.repo.routes(q)
                val sel = app.repo.route(app.prefs.selectedRouteId) ?: all.firstOrNull()
                all to sel
            }
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.emptyRoutes.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            // 只选了起点或终点就离开过：回来继续选，别被已存的路线盖掉
            if (saved != null && !hasHalfPick()) selectRoute(saved)
        }
    }

    private fun hasHalfPick(): Boolean = selectedRoute == null && (startLat != null || endLat != null)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!hasHalfPick()) return
        startLat?.let { la -> startLng?.let { ln -> outState.putDoubleArray(STATE_START, doubleArrayOf(la, ln)) } }
        endLat?.let { la -> endLng?.let { ln -> outState.putDoubleArray(STATE_END, doubleArrayOf(la, ln)) } }
        outState.putString(STATE_START_NAME, startName)
        outState.putString(STATE_END_NAME, endName)
    }

    private fun restoreHalfPick(state: Bundle?) {
        state?.getDoubleArray(STATE_START)?.takeIf { it.size == 2 }?.let {
            startLat = it[0]; startLng = it[1]; startName = state.getString(STATE_START_NAME).orEmpty()
            binding.tvStartPoint.text = startName
        }
        state?.getDoubleArray(STATE_END)?.takeIf { it.size == 2 }?.let {
            endLat = it[0]; endLng = it[1]; endName = state.getString(STATE_END_NAME).orEmpty()
            binding.tvEndPoint.text = endName
        }
    }

    override fun onMainFabClick() {
        val rec = RouteRecordingService.state.value
        val recordLabel = if (rec.recording) {
            getString(R.string.route_record_stop, rec.points, RouteRecordingService.formatDistance(rec.distanceM))
        } else {
            getString(R.string.route_record_start)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_add_route_title)
            .setItems(arrayOf(getString(R.string.route_add_manual), recordLabel)) { _, which ->
                if (which == 0) showManualRouteDialog() else toggleRecording()
            }
            .show()
    }

    private fun toggleRecording() {
        if (RouteRecordingService.state.value.recording) {
            RouteRecordingService.stop(requireContext())
            return
        }
        val snap = app.controller.snapshot.value
        if (snap.isMockingLocation || snap.isMockingRoute) {
            Toast.makeText(requireContext(), R.string.record_stop_mock_first, Toast.LENGTH_LONG).show()
            return
        }
        val perms = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(requireContext(), it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            recordPermLauncher.launch(missing.toTypedArray())
            return
        }
        RouteRecordingService.start(requireContext())
        Toast.makeText(requireContext(), R.string.record_started, Toast.LENGTH_LONG).show()
    }

    private val recordPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true) toggleRecording()
    }

    private var pendingGpx: Pair<String, String>? = null

    private val gpxExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml")) { uri ->
        val (_, gpx) = pendingGpx ?: return@registerForActivityResult
        pendingGpx = null
        if (uri == null) return@registerForActivityResult
        val appCtx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val ok = withContext(AppDispatchers.io) {
                runCatching {
                    appCtx.contentResolver.openOutputStream(uri)?.use { it.write(gpx.toByteArray(Charsets.UTF_8)) } != null
                }.getOrDefault(false)
            }
            Toast.makeText(appCtx, if (ok) R.string.msg_gpx_exported else R.string.msg_gpx_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showManualRouteDialog() {
        val dbBinding = DialogAddRouteBinding.inflate(layoutInflater)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_add_route_title)
            .setView(dbBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val s = CoordinateParser.parse(dbBinding.etStartCoords.text?.toString().orEmpty())
                val e = CoordinateParser.parse(dbBinding.etEndCoords.text?.toString().orEmpty())
                if (s == null || e == null) {
                    Toast.makeText(requireContext(), R.string.msg_invalid_coords, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val speed = dbBinding.etRouteSpeed.text?.toString()?.toFloatOrNull() ?: app.prefs.routeSpeedMps
                val name = dbBinding.etRouteName.text?.toString()?.trim().orEmpty()
                    .ifBlank { "${s.formatLatLng()} → ${e.formatLatLng()}" }
                val route = MockRouteItem(
                    name = name,
                    startName = s.name,
                    startLat = s.latitude,
                    startLng = s.longitude,
                    endName = e.name,
                    endLat = e.latitude,
                    endLng = e.longitude,
                    speedMps = speed.coerceIn(0.5f, 100f),
                    repeat = app.prefs.routeRepeat
                )
                saveAndSelectRoute(route)
            }
            .show()
    }

    private fun saveAndSelectRoute(route: MockRouteItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            val id = app.repo.addRoute(route)
            if (!isAdded) return@launch
            selectRoute(route.copy(id = id))
            reloadRoutes(binding.etSearch.text?.toString().orEmpty())
        }
    }

    private fun showPointChooser(isStart: Boolean) {
        pickingStart = isStart
        val titleRes = if (isStart) R.string.title_select_start else R.string.title_select_end
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(titleRes)
            .setItems(arrayOf(getString(R.string.action_pick_map), getString(R.string.action_enter_coords))) { _, which ->
                if (which == 0) {
                    mapLauncher.launch(
                        Intent(requireContext(), MapPickerActivity::class.java)
                            .putExtra(MapPickerActivity.EXTRA_TITLE, getString(titleRes))
                    )
                } else {
                    val field = DialogField(requireContext(), getString(R.string.hint_lat_lng))
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(titleRes)
                        .setView(field.view)
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.action_confirm) { _, _ ->
                            val parsed = CoordinateParser.parse(field.input.text?.toString().orEmpty())
                            if (parsed == null) {
                                Toast.makeText(requireContext(), R.string.msg_invalid_coords, Toast.LENGTH_SHORT).show()
                                return@setPositiveButton
                            }
                            if (isStart) {
                                startLat = parsed.latitude; startLng = parsed.longitude; startName = parsed.formatLatLng()
                                binding.tvStartPoint.text = startName
                            } else {
                                endLat = parsed.latitude; endLng = parsed.longitude; endName = parsed.formatLatLng()
                                binding.tvEndPoint.text = endName
                            }
                            maybeSaveDraftRoute()
                        }
                        .show()
                }
            }
            .show()
    }

    private fun maybeSaveDraftRoute() {
        val sl = startLat ?: return
        val sg = startLng ?: return
        val el = endLat ?: return
        val eg = endLng ?: return
        saveAndSelectRoute(
            MockRouteItem(
                name = "$startName → $endName",
                startName = startName,
                startLat = sl,
                startLng = sg,
                endName = endName,
                endLat = el,
                endLng = eg,
                speedMps = app.prefs.routeSpeedMps,
                repeat = app.prefs.routeRepeat
            )
        )
    }

    private fun selectRoute(r: MockRouteItem) {
        selectedRoute = r
        app.prefs.selectedRouteId = r.id
        adapter.selectedId = r.id
        startLat = r.startLat; startLng = r.startLng; startName = r.startName
        endLat = r.endLat; endLng = r.endLng; endName = r.endName
        binding.tvStartPoint.text = r.startName
        binding.tvEndPoint.text = r.endName
        binding.tvSpeedLabel.text = String.format(Locale.US, "%.1f m/s", r.speedMps)
    }

    private fun showSpeedDialog() {
        val items = arrayOf(
            getString(R.string.speed_walk),
            getString(R.string.speed_bike),
            getString(R.string.speed_drive),
            getString(R.string.speed_custom)
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_route_speed_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> setSpeed(1.5f)
                    1 -> setSpeed(5.0f)
                    2 -> setSpeed(15.0f)
                    3 -> {
                        val field = DialogField(
                            requireContext(), getString(R.string.field_speed), app.prefs.routeSpeedMps.toString(),
                            android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                        )
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle(R.string.speed_custom)
                            .setView(field.view)
                            .setNegativeButton(R.string.action_cancel, null)
                            .setPositiveButton(R.string.action_confirm) { _, _ ->
                                field.input.text?.toString()?.toFloatOrNull()?.let { setSpeed(it) }
                            }
                            .show()
                    }
                }
            }
            .show()
    }

    private fun setSpeed(mps: Float) {
        val clamped = mps.coerceIn(0.5f, 100f)
        app.prefs.routeSpeedMps = clamped
        binding.tvSpeedLabel.text = String.format(Locale.US, "%.1f m/s", clamped)
        selectedRoute = selectedRoute?.copy(speedMps = clamped)
    }

    private fun startCurrentRoute(hookChecked: Boolean = false) {
        val sl = startLat; val sg = startLng; val el = endLat; val eg = endLng
        if (sl == null || sg == null || el == null || eg == null) {
            // 缺哪个点就直接打开哪个点的选择面板
            showPointChooser(isStart = sl == null || sg == null)
            return
        }
        if (!hookChecked &&
            SetupGuideActivity.warnIfSystemHookMissing(requireActivity()) { startCurrentRoute(hookChecked = true) }
        ) return
        val mode = app.prefs.runMode ?: RunMode.NOROOT
        if (mode == RunMode.NOROOT && !NoRootMockEngine.isMockLocationPermitted(requireContext())) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.dialog_mock_perm_title)
                .setMessage(R.string.dialog_mock_perm_msg)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                }
                .show()
            return
        }
        val route = (selectedRoute ?: MockRouteItem(
            name = "$startName → $endName",
            startName = startName,
            startLat = sl,
            startLng = sg,
            endName = endName,
            endLat = el,
            endLng = eg
        )).copy(
            speedMps = selectedRoute?.speedMps ?: app.prefs.routeSpeedMps,
            repeat = app.prefs.routeRepeat
        )
        app.controller.startRoute(route)
    }

    private fun showRouteMenu(anchor: View, item: MockRouteItem) {
        val popup = PopupMenu(requireContext(), anchor, android.view.Gravity.END)
        popup.menu.add(0, 1, 0, if (item.pinned) R.string.action_unpin else R.string.action_pin_to_top)
        popup.menu.add(0, 2, 1, R.string.action_edit)
        popup.menu.add(0, 3, 2, R.string.action_share)
        popup.menu.add(0, 5, 3, R.string.action_export_gpx)
        popup.menu.add(0, 4, 4, R.string.action_delete)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> viewLifecycleOwner.lifecycleScope.launch {
                    app.repo.setRoutePinned(item.id, !item.pinned)
                    reloadRoutes(binding.etSearch.text?.toString().orEmpty())
                }
                2 -> startActivity(
                    Intent(requireContext(), EditRouteActivity::class.java)
                        .putExtra(EditRouteActivity.EXTRA_ROUTE_ID, item.id)
                )
                5 -> {
                    pendingGpx = item.name to GpxCodec.write(item.name, item.allPoints())
                    gpxExportLauncher.launch(item.name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".gpx")
                }
                3 -> {
                    val gpx = GpxCodec.write(item.name, item.allPoints())
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, gpx)
                    }, getString(R.string.action_share)))
                }
                4 -> viewLifecycleOwner.lifecycleScope.launch {
                    app.repo.deleteRoute(item.id)
                    if (!isAdded) return@launch
                    if (selectedRoute?.id == item.id) selectedRoute = null
                    reloadRoutes(binding.etSearch.text?.toString().orEmpty())
                    Toast.makeText(requireContext(), getString(R.string.msg_moved_to_trash, item.name), Toast.LENGTH_SHORT).show()
                }
            }
            true
        }
        popup.show()
    }

    private fun reloadRoutes(query: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = app.repo.routes(query)
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.emptyRoutes.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        super.onDestroyView()
        _binding = null
    }
}

private class RouteHistoryAdapter(
    private val onClick: (MockRouteItem) -> Unit,
    private val onLongClick: (View, MockRouteItem) -> Unit
) : ListAdapter<MockRouteItem, RouteHistoryAdapter.VH>(DIFF) {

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
        val r = getItem(position)
        val distKm = GeoMath.totalDistanceMeters(r.allPoints()) / 1000.0
        holder.binding.ivBadge.setImageResource(R.drawable.ic_route)
        holder.binding.tvTitle.text = r.name
        holder.binding.tvSubLabel.setText(R.string.label_route_distance)
        holder.binding.tvSubValue.text = String.format(Locale.US, "%.2f km • %.1f m/s", distKm, r.speedMps)
        holder.binding.tvPinned.visibility = if (r.pinned) View.VISIBLE else View.GONE
        holder.binding.markSelected(r.id == selectedId)
        holder.binding.root.setOnClickListener { onClick(r) }
        holder.binding.root.setOnLongClickListener { onLongClick(it, r); true }
        holder.binding.btnMore.setOnClickListener { onLongClick(it, r) }
    }

    class VH(val binding: ItemHistoryCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MockRouteItem>() {
            override fun areItemsTheSame(a: MockRouteItem, b: MockRouteItem): Boolean = a.id == b.id
            override fun areContentsTheSame(a: MockRouteItem, b: MockRouteItem): Boolean = a == b
        }
    }
}

private const val STATE_START = "half_start"
private const val STATE_END = "half_end"
private const val STATE_START_NAME = "half_start_name"
private const val STATE_END_NAME = "half_end_name"
