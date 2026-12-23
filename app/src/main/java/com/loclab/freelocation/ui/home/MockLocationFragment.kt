package com.loclab.freelocation.ui.home

import com.loclab.freelocation.ui.markSelected
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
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
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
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
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.ui.dialogs.CaptureLocationDialog
import com.loclab.freelocation.ui.dialogs.ImportLocationDialog
import com.loclab.freelocation.ui.map.EditLocationActivity
import com.loclab.freelocation.ui.map.MapPicking
import com.loclab.freelocation.databinding.ItemPlaceResultBinding
import com.loclab.freelocation.util.GeocoderService
import com.loclab.freelocation.ui.settings.RootDiagnosticsActivity
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MockLocationFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentMockLocationBinding? = null
    private val binding get() = _binding!!
    private lateinit var app: LocLabApp
    private lateinit var adapter: LocationHistoryAdapter
    private var selectedTarget: MockLocationItem? = null
    private var homeMap: HomeMap? = null
    /** 刚在地图上点的或搜到的位置，还没保存。名字为空表示地址还在查。 */
    private var draft: MockLocationItem? = null
    private var draftResolved = false
    private var addressJob: Job? = null
    private var placeSearchJob: Job? = null
    private var shownTarget: Pair<Double, Double>? = null
    private var restoringCamera = false
    private var pendingStartAfterPerm = false
    private var searchJob: Job? = null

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
        restoreDraft(savedInstanceState)
        homeMap = HomeMap(binding.mapHost, onPick = ::onMapTapped, onTargetPinClick = { clearDraft() }).also {
            it.restoreCamera = savedInstanceState?.getDoubleArray(STATE_CAMERA)?.takeIf { c -> c.size == 3 }
            restoringCamera = it.restoreCamera != null
            it.attach()
        }
        binding.btnMapLayer.setOnClickListener { MapPicking.showLayerDialog(requireContext()) { homeMap?.applySource() } }
        binding.btnRecenter.setOnClickListener { homeMap?.recenter() }
        binding.btnClearPick.setOnClickListener { clearDraft() }
        binding.btnPickSecondary.setOnClickListener {
            if (canMoveToDraft()) app.controller.stopMock() else commitDraft()
        }
        adapter = LocationHistoryAdapter(
            onClick = { selectTarget(it) },
            onLongClick = { anchor, item -> showItemMenu(anchor, item) }
        )
        binding.recyclerHistory.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerHistory.setHasFixedSize(true)
        binding.recyclerHistory.adapter = adapter

        binding.btnStartStop.setOnClickListener {
            when {
                canMoveToDraft() -> commitDraft()
                app.controller.snapshot.value.isAnyMocking -> app.controller.stopMock()
                draft != null -> commitDraft { beginStartFlow() }
                selectedTarget == null -> onMainFabClick()
                else -> beginStartFlow()
            }
        }

        binding.btnCellsToggle.setOnClickListener {
            val next = !app.prefs.cellsEnabled
            app.controller.setCellsEnabled(next)
            renderCellsTile(next)
            if (next && (app.prefs.runMode ?: RunMode.NOROOT) != RunMode.ROOT) {
                Toast.makeText(requireContext(), R.string.msg_cells_require_root, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardJoystickTile.setOnClickListener { toggleJoystick() }
        binding.btnAddLocation.setOnClickListener { onMainFabClick() }
        setUpSheet(firstTime = savedInstanceState == null)

        binding.btnQuickCampusRun.setOnClickListener {
            startActivity(Intent(requireContext(), com.loclab.freelocation.ui.run.CampusRunActivity::class.java))
        }

        binding.btnSearchToggle.setOnClickListener {
            val visible = binding.etSearch.visibility == View.VISIBLE
            binding.etSearch.visibility = if (visible) View.GONE else View.VISIBLE
            if (!visible) {
                sheetBehavior().state = BottomSheetBehavior.STATE_EXPANDED
                binding.etSearch.requestFocus()
            }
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
                if (_binding == null) return@collect
                val active = snap.isAnyMocking
                renderStartButton(active)
                renderCellsTile(snap.cellsMockEnabled)
                renderJoystickTile(snap.joystickActive)
                if (snap.lastError != null && !snap.isAnyMocking) {
                    Toast.makeText(requireContext(), snap.lastError, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        homeMap?.onResume()
        val q = binding.etSearch.text?.toString().orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            val (list, target) = withContext(AppDispatchers.io) {
                val all = app.repo.locations(q)
                val sel = app.repo.location(app.prefs.selectedLocationId) ?: all.firstOrNull()
                all to sel
            }
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.emptyState.setText(if (q.isBlank()) R.string.home_empty_places else R.string.home_no_match)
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
            // 首页就是地图：把面板收起来，直接点
            sheetBehavior().state = BottomSheetBehavior.STATE_COLLAPSED
            // 没有目标时面板上已经写着这句提示
            if (selectedTarget != null) Toast.makeText(requireContext(), R.string.home_tap_map_hint, Toast.LENGTH_SHORT).show()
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

    // ---------- 直接在地图上选点 ----------

    private fun onMapTapped(lat: Double, lng: Double) {
        // 正在搜索时点地图，先当作收起搜索
        if (dismissSearch()) return
        if (!CoordinateParser.isValid(lat, lng)) return
        showDraft(MockLocationItem(name = "", latitude = lat, longitude = lng))
        homeMap?.panToPicked()
    }

    /** 名字留空时自动去查地址。 */
    private fun showDraft(item: MockLocationItem) {
        draft = item
        draftResolved = item.name.isNotBlank()
        addressJob?.cancel()
        if (!draftResolved) addressJob = viewLifecycleOwner.lifecycleScope.launch {
            val address = MapPicking.addressOf(requireContext(), item.latitude, item.longitude)
            if (draft !== item) return@launch
            draftResolved = true
            draft = item.copy(name = address, address = address)
            renderHeadline()
        }
        renderPins()
        renderHeadline()
        val sheet = sheetBehavior()
        if (sheet.state == BottomSheetBehavior.STATE_EXPANDED) sheet.state = BottomSheetBehavior.STATE_HALF_EXPANDED
    }

    private fun clearDraft() {
        if (draft == null) return
        dropDraft()
        renderPins()
        renderHeadline()
        homeMap?.recenter()
    }

    private fun dropDraft() {
        addressJob?.cancel()
        draft = null
        (activity as? MainActivity)?.clearHomeSearch()
    }

    /** 保存点出来的位置并设为目标；正在模拟单点时会直接切过去。 */
    private fun commitDraft(then: () -> Unit = {}) {
        val item = draft ?: return
        val resolved = draftResolved
        dropDraft()
        saveAndSelect(item.copy(name = item.name.ifBlank { item.formatLatLng() })) { saved ->
            then()
            if (!resolved) fillAddressLater(saved)
        }
    }

    /** 地址还没查到就保存了：先用坐标当名字，查到后补上。 */
    private fun fillAddressLater(saved: MockLocationItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            val address = MapPicking.addressOf(requireContext(), saved.latitude, saved.longitude)
            if (address.isBlank()) return@launch
            // 期间用户可能改过名字或删掉了，以数据库里的为准
            val now = app.repo.location(saved.id)?.takeIf { it.name == saved.name } ?: return@launch
            val named = now.copy(name = address, address = address)
            app.repo.updateLocation(named)
            if (_binding == null) return@launch
            if (selectedTarget?.id == named.id) {
                selectedTarget = named
                renderHeadline()
            }
            reloadHistory(binding.etSearch.text?.toString().orEmpty())
        }
    }

    /** 只有单点模拟能热切换；路线模拟中点地图只能保存。 */
    private fun canMoveToDraft(): Boolean {
        val snap = app.controller.snapshot.value
        return draft != null && snap.isMockingLocation && !snap.isMockingRoute
    }

    private fun restoreDraft(state: Bundle?) {
        val c = state?.getDoubleArray(STATE_DRAFT)?.takeIf { it.size == 2 } ?: return
        val name = state.getString(STATE_DRAFT_NAME).orEmpty()
        draft = MockLocationItem(name = name, address = name, latitude = c[0], longitude = c[1])
        draftResolved = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        homeMap?.camera()?.let { outState.putDoubleArray(STATE_CAMERA, it) }
        draft?.let {
            outState.putDoubleArray(STATE_DRAFT, doubleArrayOf(it.latitude, it.longitude))
            outState.putString(STATE_DRAFT_NAME, it.name)
        }
    }

    // ---------- 顶部搜索 ----------

    fun search(query: String) {
        val q = query.trim()
        if (q.isEmpty() || _binding == null) return
        placeSearchJob?.cancel()
        CoordinateParser.parse(q)?.let {
            hideResults()
            openPlace(MockLocationItem(name = "", latitude = it.latitude, longitude = it.longitude))
            return
        }
        showResultMessage(R.string.search_in_progress)
        placeSearchJob = viewLifecycleOwner.lifecycleScope.launch {
            val found = GeocoderService.forwardGeocodeCandidates(requireContext(), q, MAX_RESULTS)
            if (_binding == null) return@launch
            val places = found.map {
                MockLocationItem(
                    name = it.name.ifBlank { it.address }.ifBlank { q },
                    // 有的来源把店名也写进地址开头，列表里就重复了
                    address = it.address.removePrefix(it.name).trimStart(',', '，', ' '),
                    latitude = it.lat,
                    longitude = it.lng
                )
            }
            when (places.size) {
                0 -> showResultMessage(R.string.search_no_result)
                1 -> { hideResults(); openPlace(places[0]) }
                else -> showResults(places)
            }
        }
    }

    private fun openPlace(place: MockLocationItem) {
        showDraft(place)
        homeMap?.recenter(minZoom = PLACE_ZOOM)
    }

    private fun showResults(places: List<MockLocationItem>) {
        val b = _binding ?: return
        b.searchResults.removeAllViews()
        places.forEach { place ->
            val row = ItemPlaceResultBinding.inflate(layoutInflater, b.searchResults, true)
            row.tvPlaceName.text = place.name
            row.tvPlaceAddress.text = place.address.ifBlank { place.formatLatLng() }
            row.root.setOnClickListener { hideResults(); openPlace(place) }
        }
        b.searchResultsCard.visibility = View.VISIBLE
    }

    private fun showResultMessage(textRes: Int) {
        val b = _binding ?: return
        b.searchResults.removeAllViews()
        val row = ItemPlaceResultBinding.inflate(layoutInflater, b.searchResults, true)
        row.tvPlaceName.setText(textRes)
        row.tvPlaceAddress.visibility = View.GONE
        row.root.isClickable = false
        b.searchResultsCard.visibility = View.VISIBLE
    }

    private fun hideResults() {
        placeSearchJob?.cancel()
        _binding?.searchResultsCard?.visibility = View.GONE
    }

    /** 收起键盘和搜索结果；本来就没在搜索时返回 false。 */
    private fun dismissSearch(): Boolean {
        val typing = (activity as? MainActivity)?.stopHomeSearchInput() == true
        val listing = _binding?.searchResultsCard?.visibility == View.VISIBLE
        if (listing) hideResults()
        return typing || listing
    }

    /** 搜索框被清空：结果和还没保存的点一起收掉。 */
    fun onSearchCleared() {
        hideResults()
        clearDraft()
    }

    /** 返回键：搜索 → 点出来的位置 → 面板，逐层收起。 */
    fun handleBack(): Boolean {
        if (_binding == null) return false
        if (dismissSearch()) return true
        if (draft != null) { clearDraft(); return true }
        val sheet = sheetBehavior()
        if (sheet.state == BottomSheetBehavior.STATE_EXPANDED) {
            sheet.state = BottomSheetBehavior.STATE_HALF_EXPANDED
            return true
        }
        return false
    }

    private fun saveAndSelect(item: MockLocationItem, then: (MockLocationItem) -> Unit = {}) {
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = withContext(AppDispatchers.io) {
                val id = app.repo.addLocation(item)
                item.copy(id = id)
            }
            if (!isAdded) return@launch
            selectTarget(saved)
            reloadHistory(binding.etSearch.text?.toString().orEmpty(), toTop = true)
            then(saved)
        }
    }

    private fun selectTarget(item: MockLocationItem) {
        if (draft != null) dropDraft()
        selectedTarget = item
        app.prefs.selectedLocationId = item.id
        renderTarget(item)
        val sheet = sheetBehavior()
        if (sheet.state == BottomSheetBehavior.STATE_EXPANDED) sheet.state = BottomSheetBehavior.STATE_HALF_EXPANDED
        // 正在模拟单点时换地点：直接热切换过去，不用先停止再开始（停掉的空档里高德等会先拿到真实位置）
        val snap = app.controller.snapshot.value
        if (snap.isMockingLocation && !snap.isMockingRoute) {
            app.controller.startSingleLocation(item)
            Toast.makeText(requireContext(), getString(R.string.msg_switched_to, item.name), Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderTarget(item: MockLocationItem?) {
        if (_binding == null) return
        adapter.selectedId = item?.id
        renderPins()
        renderHeadline()
        // 从别的页面回来时目标没变就不动地图，保留用户拖到的地方
        val at = item?.let { it.latitude to it.longitude }
        if (at != shownTarget) {
            shownTarget = at
            // 重建后第一次拿到目标不算变化，视野已经恢复成离开时的样子
            if (at != null && draft == null && !restoringCamera) homeMap?.recenter()
            restoringCamera = false
        }
    }

    private fun renderPins() {
        homeMap?.setPins(
            target = selectedTarget?.let { it.latitude to it.longitude },
            picked = draft?.let { it.latitude to it.longitude }
        )
    }

    /** 面板最上面的地点和按钮：有刚点的位置就显示它，否则显示当前目标。 */
    private fun renderHeadline() {
        val b = _binding ?: return
        renderStartButton(app.controller.snapshot.value.isAnyMocking)
        b.btnClearPick.visibility = if (draft != null) View.VISIBLE else View.GONE
        val item = draft ?: selectedTarget
        if (item == null) {
            b.tvTargetTitle.setText(R.string.hint_no_target_selected)
            b.tvTargetSubtitle.setText(R.string.home_tap_map_hint)
            b.tvTargetSubtitle.visibility = View.VISIBLE
            b.tvTargetCoords.visibility = View.GONE
            return
        }
        b.tvTargetTitle.text = item.name.ifBlank {
            getString(if (draftResolved) R.string.pick_no_address else R.string.pick_locating_address)
        }
        val sub = item.subtitle()
        if (sub.isNotBlank() && sub != item.name) {
            b.tvTargetSubtitle.text = sub
            b.tvTargetSubtitle.visibility = View.VISIBLE
        } else {
            b.tvTargetSubtitle.visibility = View.GONE
        }
        val coords = item.formatLatLng()
        // 未命名地点的名字本身就是坐标，不重复显示
        b.tvTargetCoords.text = coords
        b.tvTargetCoords.visibility = if (coords == item.name || coords == sub) View.GONE else View.VISIBLE
    }

    private fun color(attr: Int, fallback: Int): Int = SkinManager.resolveColor(requireContext(), attr, fallback)

    /** 主按钮：没选位置 → 选择位置；已选 → 开始；模拟中 → 停止；模拟中又点了新位置 → 移到这里。 */
    private fun renderStartButton(mocking: Boolean) {
        val button = _binding?.btnStartStop ?: return
        val moving = canMoveToDraft()
        val active = mocking && !moving
        _binding?.btnPickSecondary?.let {
            it.visibility = if (draft != null) View.VISIBLE else View.GONE
            it.setText(if (moving) R.string.action_stop_short else R.string.action_save)
            it.setTextColor(
                if (moving) ContextCompat.getColor(requireContext(), R.color.errorText)
                else color(R.attr.loclabPrimary, R.color.colorPrimary)
            )
        }
        button.setText(
            when {
                moving -> R.string.action_move_here
                active -> R.string.action_stop_mock
                draft == null && selectedTarget == null -> R.string.action_choose_location
                else -> R.string.action_start_mock
            }
        )
        button.setIconResource(if (active) R.drawable.ic_close else R.drawable.ic_pin)
        val bg = if (active) ContextCompat.getColor(requireContext(), R.color.errorText)
        else color(R.attr.loclabPrimary, R.color.colorPrimary)
        val fg = if (active) ContextCompat.getColor(requireContext(), R.color.onErrorText)
        else color(R.attr.loclabOnPrimary, R.color.monetOnPrimary)
        button.backgroundTintList = ColorStateList.valueOf(bg)
        button.setTextColor(fg)
        button.iconTint = ColorStateList.valueOf(fg)
    }

    private fun renderCellsTile(enabled: Boolean) {
        val b = _binding ?: return
        renderTile(b.btnCellsToggle, b.ivCellsIcon, b.tvCellsLabel, b.tvCellsStatus, enabled)
    }

    private fun renderJoystickTile(enabled: Boolean) {
        val b = _binding ?: return
        renderTile(b.cardJoystickTile, b.ivJoystickIcon, b.tvJoystickLabel, b.tvJoystickStatus, enabled)
    }

    private fun renderTile(card: MaterialCardView, icon: ImageView, label: TextView, status: TextView, enabled: Boolean) {
        val onColor = color(R.attr.loclabOnPrimaryContainer, R.color.monetOnPrimaryContainer)
        card.setCardBackgroundColor(
            if (enabled) color(R.attr.loclabPrimaryContainer, R.color.monetPrimaryContainer)
            else color(R.attr.loclabCardBg, R.color.cardBackground)
        )
        card.strokeWidth = if (enabled) 0 else resources.displayMetrics.density.toInt().coerceAtLeast(1)
        icon.imageTintList = ColorStateList.valueOf(
            if (enabled) onColor else color(R.attr.loclabTextSecondary, R.color.textSecondary)
        )
        label.setTextColor(if (enabled) onColor else color(R.attr.loclabTextStrong, R.color.textStrong))
        status.setTextColor(if (enabled) onColor else color(R.attr.loclabTextMuted, R.color.textMuted))
        status.setText(if (enabled) R.string.status_on else R.string.status_off)
        ViewCompat.setStateDescription(card, status.text)
    }

    private fun toggleJoystick() {
        val next = !app.controller.snapshot.value.joystickActive
        if (next && !Settings.canDrawOverlays(requireContext())) {
            MaterialAlertDialogBuilder(requireContext())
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
            return
        }
        app.controller.setJoystickActive(next)
    }

    // ---------- 底部面板 ----------

    private fun sheetBehavior() = BottomSheetBehavior.from(binding.homeSheet)

    /** 面板三档：收起（地点和开始按钮）、半开（加磁贴和第一条历史）、全开（整个列表）。 */
    private fun setUpSheet(firstTime: Boolean) {
        val behavior = sheetBehavior()
        behavior.isFitToContents = false
        if (firstTime) behavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
        behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) = syncWithSheet()
            override fun onSlide(bottomSheet: View, slideOffset: Float) = syncWithSheet()
        })
        val relayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            _binding?.root?.post { updateSheetSize() }
        }
        binding.root.addOnLayoutChangeListener(relayout)
        binding.recyclerHistory.addOnLayoutChangeListener(relayout)
        binding.historyHeader.addOnLayoutChangeListener(relayout)
        // 必须 post：布局进行中面板的 top 还没归位，直接用会让地图来回重排、停不下来
        binding.homeSheet.addOnLayoutChangeListener(relayout)
    }

    private fun updateSheetSize() {
        val b = _binding ?: return
        val height = b.root.height
        if (height == 0 || b.historyHeader.bottom == 0) return
        val density = resources.displayMetrics.density
        val top = topBarBottom()
        // 拉到顶时停在搜索栏下面
        if (b.homeSheet.layoutParams.height != height - top) {
            b.homeSheet.updateLayoutParams { this.height = height - top }
        }
        b.mapControls.translationY = top + 4 * density
        b.searchResultsCard.translationY = top.toFloat()

        val collapsed = b.actionRow.bottom + (12 * density).toInt()
        // 第一条历史完整露出来，地址占两行时也不切掉
        val firstRow = b.recyclerHistory.getChildAt(0)?.let { it.height + (12 * density).toInt() } ?: 0
        val half = (b.historyHeader.bottom + maxOf((LIST_PEEK_DP * density).toInt(), firstRow))
            .coerceAtMost((height * 0.66f).toInt())
            .coerceAtLeast(collapsed + 1)
        val behavior = sheetBehavior()
        if (behavior.expandedOffset != top) behavior.expandedOffset = top
        if (behavior.peekHeight != collapsed) behavior.peekHeight = collapsed
        val ratio = (half.toFloat() / height).coerceIn(0.01f, 0.99f)
        if (kotlin.math.abs(behavior.halfExpandedRatio - ratio) > 0.0005f) {
            behavior.halfExpandedRatio = ratio
            b.homeSheet.requestLayout()
        }
        syncWithSheet()
    }

    private fun topBarBottom(): Int {
        val statusBar = ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.systemBars())?.top ?: 0
        return statusBar + (TOP_BAR_DP * resources.displayMetrics.density).toInt()
    }

    /** 地图跟着面板一起动：选中的点始终在搜索栏和面板之间居中。 */
    private fun syncWithSheet() {
        val b = _binding ?: return
        val height = b.root.height
        val behavior = sheetBehavior()
        if (height == 0 || behavior.peekHeight <= 0) return
        val halfTop = (height * (1 - behavior.halfExpandedRatio)).toInt()
        val collapsedTop = height - behavior.peekHeight
        val sheetTop = b.homeSheet.top.coerceIn(minOf(halfTop, collapsedTop), collapsedTop)
        homeMap?.setCenterOffset((topBarBottom() + sheetTop) / 2 - height / 2)
    }

    private fun reloadHistory(query: String, toTop: Boolean = false) {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = app.repo.locations(query)
            val b = _binding ?: return@launch
            adapter.submitList(list) { if (toTop) _binding?.recyclerHistory?.scrollToPosition(0) }
            b.emptyState.setText(if (query.isBlank()) R.string.home_empty_places else R.string.home_no_match)
            b.emptyState.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showItemMenu(anchor: View, item: MockLocationItem) {
        val popup = PopupMenu(requireContext(), anchor, android.view.Gravity.END)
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
                    MaterialAlertDialogBuilder(requireContext())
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

        if (!NoRootMockEngine.hasUsageAccess(requireContext()) && !app.prefs.usageAccessAsked) {
            app.prefs.usageAccessAsked = true
            MaterialAlertDialogBuilder(requireContext())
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
        MaterialAlertDialogBuilder(requireContext())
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
        MaterialAlertDialogBuilder(requireContext())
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
        private const val TOP_BAR_DP = 72
        private const val LIST_PEEK_DP = 72
        private const val MAX_RESULTS = 5
        private const val PLACE_ZOOM = 16.0
        private const val STATE_DRAFT = "draft"
        private const val STATE_CAMERA = "camera"
        private const val STATE_DRAFT_NAME = "draft_name"

        /** [autoStart]：显示出来后立刻开始模拟当前选中的位置（环境快照「一键套用」用）。 */
        fun newInstance(autoStart: Boolean = false) = MockLocationFragment().apply {
            if (autoStart) arguments = Bundle().apply { putBoolean(ARG_AUTO_START, true) }
        }
    }

    override fun onPause() {
        homeMap?.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        homeMap?.onDestroyView()
        homeMap = null
        addressJob?.cancel()
        placeSearchJob?.cancel()
        searchJob?.cancel()
        super.onDestroyView()
        _binding = null
    }
}

private class LocationHistoryAdapter(
    private val onClick: (MockLocationItem) -> Unit,
    private val onLongClick: (View, MockLocationItem) -> Unit
) : ListAdapter<MockLocationItem, LocationHistoryAdapter.VH>(DIFF) {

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
        val item = getItem(position)
        holder.binding.tvTitle.text = item.name
        holder.binding.tvSubValue.text = item.formatLatLng()
        holder.binding.tvPinned.visibility = if (item.pinned) View.VISIBLE else View.GONE
        holder.binding.markSelected(item.id == selectedId)
        holder.binding.root.setOnClickListener { onClick(item) }
        holder.binding.root.setOnLongClickListener { onLongClick(it, item); true }
        holder.binding.btnMore.setOnClickListener { onLongClick(it, item) }
        holder.binding.tvSubLabel.visibility = View.GONE
    }

    class VH(val binding: ItemHistoryCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MockLocationItem>() {
            override fun areItemsTheSame(a: MockLocationItem, b: MockLocationItem): Boolean = a.id == b.id
            override fun areContentsTheSame(a: MockLocationItem, b: MockLocationItem): Boolean = a == b
        }
    }
}
