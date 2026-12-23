package com.loclab.freelocation.ui.run

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButtonToggleGroup
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.ActivityCampusRunBinding
import com.loclab.freelocation.engine.NoRootMockEngine
import com.loclab.freelocation.engine.RecordingDraft
import com.loclab.freelocation.engine.RouteRecordingService
import com.loclab.freelocation.run.CampusRunEngine
import com.loclab.freelocation.run.CampusRunPlan
import com.loclab.freelocation.run.CampusRunSession
import com.loclab.freelocation.run.GaitTemplate
import com.loclab.freelocation.run.PacePreset
import com.loclab.freelocation.run.RunTrack
import com.loclab.freelocation.run.TrackShapes
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.ui.map.MapPickerActivity
import com.loclab.freelocation.ui.route.EditRouteActivity
import com.loclab.freelocation.ui.settings.SetupGuideActivity
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 校园跑专区：路线、配速、目标、拟真、个人步态、沿途环境集中在一页，开始后同一页变成实时仪表盘。
 * 所有设定存在 [CampusRunPlan]（偏好 + 备份），这里只是它的编辑器。
 */
class CampusRunActivity : AppCompatActivity() {

    private lateinit var b: ActivityCampusRunBinding
    private lateinit var app: LocLabApp
    private var plan = CampusRunPlan()
    private var route: MockRouteItem? = null
    private var track: RunTrack? = null
    /** 程序设置控件值时为 true，避免监听器回写形成循环 */
    private var binding = false

    private val pickCenter = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val data = res.data ?: return@registerForActivityResult
        val lat = data.getDoubleExtra(MapPickerActivity.EXTRA_LAT, Double.NaN)
        val lng = data.getDoubleExtra(MapPickerActivity.EXTRA_LNG, Double.NaN)
        if (lat in -90.0..90.0 && lng in -180.0..180.0) createStandardTrack(lat, lng)
    }

    private val editRoute = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        reloadRoute()
    }

    private val recordGait = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        renderGait()
    }

    private val recordPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true) toggleRecording()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val skin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        app = LocLabApp.from(this)
        b = ActivityCampusRunBinding.inflate(layoutInflater)
        setContentView(b.root)
        SkinManager.applySystemBarAppearance(this, skin)
        SkinManager.styleToolbar(b.toolbar)
        b.toolbar.setNavigationOnClickListener { finish() }

        plan = app.prefs.campusRunPlan
        wireRoute()
        wirePace()
        wireTarget()
        wireRealism()
        wireGait()
        wireEnv()
        wireDashboard()
        b.btnStart.setOnClickListener { startRun() }

        bindAll()
        reloadRoute()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { CampusRunSession.live.collect { renderLive(it) } }
                launch { RouteRecordingService.state.collect { renderRecording() } }
                // drop(1)：跳过订阅时的当前值，只响应之后新存好的录制
                launch { RouteRecordingService.saved.drop(1).collect { adoptNewestRoute() } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderGait()
        renderDraft()
    }

    // ---------------------------------------------------------------- 设定读写

    private fun update(block: (CampusRunPlan) -> CampusRunPlan) {
        plan = block(plan).sanitized()
        app.prefs.campusRunPlan = plan
        renderDerived()
    }

    private fun bindAll() {
        binding = true
        b.groupTrackMode.check(
            when (plan.trackMode) {
                CampusRunPlan.TrackMode.AUTO -> R.id.btnModeAuto
                CampusRunPlan.TrackMode.LOOP -> R.id.btnModeLoop
                CampusRunPlan.TrackMode.OUT_AND_BACK -> R.id.btnModeBack
            }
        )
        setPaceFields(plan.paceSecPerKm, fromSlider = false, fromText = null)
        b.groupTarget.check(if (plan.targetKind == CampusRunPlan.TargetKind.DISTANCE) R.id.btnTargetDistance else R.id.btnTargetLaps)
        b.swCooldown.isChecked = plan.finishMode == CampusRunPlan.FinishMode.COOLDOWN
        b.sliderLateral.value = ((plan.lateralM * 10).roundToInt() / 10.0).toFloat().coerceIn(0f, 3f)
        b.groupLevel.check(levelButton(plan.realismLevel))
        b.sliderFluct.value = plan.fluctuationPct.toFloat()
        b.swAutoCadence.isChecked = plan.autoCadence
        b.sliderCadence.value = plan.fixedCadenceSpm.toFloat()
        b.groupPose.check(
            when (plan.pose) {
                "handheld" -> R.id.btnPoseHand
                "flat" -> R.id.btnPoseFlat
                else -> R.id.btnPosePocket
            }
        )
        b.swSensors.isChecked = plan.syncSensors
        b.swUseGait.isChecked = plan.useGaitTemplate
        binding = false
        bindTargetField()
        renderDerived()
    }

    private fun levelButton(level: Int) = when (level) {
        0 -> R.id.btnLevel0
        1 -> R.id.btnLevel1
        3 -> R.id.btnLevel3
        else -> R.id.btnLevel2
    }

    private fun onToggle(group: MaterialButtonToggleGroup, f: (Int) -> Unit) {
        group.addOnButtonCheckedListener { _, id, checked -> if (checked && !binding) f(id) }
    }

    // ---------------------------------------------------------------- 路线

    private fun wireRoute() {
        onToggle(b.groupTrackMode) { id ->
            update {
                it.copy(
                    trackMode = when (id) {
                        R.id.btnModeLoop -> CampusRunPlan.TrackMode.LOOP
                        R.id.btnModeBack -> CampusRunPlan.TrackMode.OUT_AND_BACK
                        else -> CampusRunPlan.TrackMode.AUTO
                    }
                )
            }
            rebuildTrack()
        }
        b.btnPickRoute.setOnClickListener { pickRoute() }
        b.btnDrawRoute.setOnClickListener {
            pickCenter.launch(
                Intent(this, MapPickerActivity::class.java)
                    .putExtra(MapPickerActivity.EXTRA_TITLE, getString(R.string.run_draw_pick_center))
            )
        }
        b.btnRecordRoute.setOnClickListener { toggleRecording() }
        b.tvDraft.setOnClickListener { recoverDraft() }
        b.tvRouteName.setOnLongClickListener {
            val r = route ?: return@setOnLongClickListener false
            editRoute.launch(Intent(this, EditRouteActivity::class.java).putExtra(EditRouteActivity.EXTRA_ROUTE_ID, r.id))
            true
        }
    }

    private fun reloadRoute() {
        lifecycleScope.launch {
            val r = if (plan.routeId > 0) app.repo.route(plan.routeId) else null
            setRoute(r)
        }
    }

    private fun setRoute(r: MockRouteItem?) {
        route = r
        if (r != null && r.id != plan.routeId) update { it.copy(routeId = r.id) }
        rebuildTrack()
    }

    private fun rebuildTrack() {
        val r = route
        track = r?.let { runCatching { RunTrack(it.allPoints(), plan.forcedTrackMode()) }.getOrNull() }
        if (r == null) {
            b.tvRouteName.setText(R.string.run_no_route)
            b.tvRouteInfo.setText(R.string.run_no_route_hint)
        } else {
            b.tvRouteName.text = r.name
            val t = track
            b.tvRouteInfo.text = if (t == null) {
                getString(R.string.run_route_too_short)
            } else {
                getString(
                    if (t.mode == RunTrack.Mode.LOOP) R.string.run_route_info_loop else R.string.run_route_info_back,
                    t.lapLength.roundToInt()
                )
            }
        }
        renderDerived()
    }

    private fun pickRoute() {
        lifecycleScope.launch {
            val routes = app.repo.routes()
            if (routes.isEmpty()) {
                Toast.makeText(this@CampusRunActivity, R.string.run_no_saved_routes, Toast.LENGTH_LONG).show()
                return@launch
            }
            val labels = routes.map { r ->
                val len = runCatching { RunTrack(r.allPoints()).lapLength }.getOrNull()
                if (len == null) r.name else "${r.name}  ·  ${len.roundToInt()} m"
            }.toTypedArray()
            MaterialAlertDialogBuilder(this@CampusRunActivity)
                .setTitle(R.string.run_pick_route)
                .setItems(labels) { _, which -> setRoute(routes[which]) }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun createStandardTrack(lat: Double, lng: Double) {
        val pts = TrackShapes.standard400(lat, lng)
        val name = getString(R.string.run_track_name_fmt, SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date()))
        val item = MockRouteItem(
            name = name,
            startName = getString(R.string.run_track_start),
            startLat = pts.first().latitude,
            startLng = pts.first().longitude,
            endName = getString(R.string.run_track_start),
            endLat = pts.last().latitude,
            endLng = pts.last().longitude,
            waypoints = pts,
            speedMps = plan.speedMps.toFloat()
        )
        lifecycleScope.launch {
            val id = app.repo.addRoute(item)
            val saved = app.repo.route(id) ?: item.copy(id = id)
            setRoute(saved)
            Toast.makeText(this@CampusRunActivity, R.string.run_track_created, Toast.LENGTH_LONG).show()
            editRoute.launch(Intent(this@CampusRunActivity, EditRouteActivity::class.java).putExtra(EditRouteActivity.EXTRA_ROUTE_ID, id))
        }
    }

    private fun toggleRecording() {
        if (RouteRecordingService.state.value.recording) {
            RouteRecordingService.stop(this)
            return
        }
        val snap = app.controller.snapshot.value
        if (snap.isMockingLocation || snap.isMockingRoute) {
            Toast.makeText(this, R.string.record_stop_mock_first, Toast.LENGTH_LONG).show()
            return
        }
        val perms = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            recordPerms.launch(missing.toTypedArray())
            return
        }
        RecordingDraft.clear(this)
        RouteRecordingService.start(this)
        Toast.makeText(this, R.string.run_record_started, Toast.LENGTH_LONG).show()
    }

    private fun renderRecording() {
        val rec = RouteRecordingService.state.value
        b.btnRecordRoute.text = if (rec.recording) {
            getString(R.string.route_record_stop, rec.points, RouteRecordingService.formatDistance(rec.distanceM))
        } else {
            getString(R.string.run_record_route)
        }
        renderDraft()
    }

    /** 录制存好后自动选中最新那条 */
    private fun adoptNewestRoute() {
        lifecycleScope.launch {
            val newest = app.repo.routes().maxByOrNull { it.createdAt } ?: return@launch
            setRoute(newest)
        }
    }

    private fun renderDraft() {
        if (RouteRecordingService.state.value.recording) {
            b.tvDraft.visibility = View.GONE
            return
        }
        lifecycleScope.launch {
            val pts = withContext(AppDispatchers.io) { RecordingDraft.read(this@CampusRunActivity) }
            if (pts == null) {
                b.tvDraft.visibility = View.GONE
            } else {
                b.tvDraft.visibility = View.VISIBLE
                b.tvDraft.text = getString(R.string.run_draft_found_fmt, pts.size)
            }
        }
    }

    private fun recoverDraft() {
        lifecycleScope.launch {
            val pts = withContext(AppDispatchers.io) { RecordingDraft.read(this@CampusRunActivity) } ?: return@launch
            val name = getString(R.string.run_draft_name_fmt, SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date()))
            val item = MockRouteItem(
                name = name,
                startName = getString(R.string.record_start),
                startLat = pts.first().latitude,
                startLng = pts.first().longitude,
                endName = getString(R.string.record_end),
                endLat = pts.last().latitude,
                endLng = pts.last().longitude,
                waypoints = pts,
                speedMps = plan.speedMps.toFloat()
            )
            val id = app.repo.addRoute(item)
            withContext(AppDispatchers.io) { RecordingDraft.clear(this@CampusRunActivity) }
            setRoute(app.repo.route(id) ?: item.copy(id = id))
            renderDraft()
            Toast.makeText(this@CampusRunActivity, R.string.run_draft_saved, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- 配速

    private fun wirePace() {
        b.sliderPace.addOnChangeListener { _, v, fromUser ->
            if (fromUser && !binding) {
                setPaceFields(v.roundToInt(), fromSlider = true, fromText = null)
                update { it.copy(paceSecPerKm = v.roundToInt()) }
            }
        }
        b.etPace.setOnEditorActionListener { tv, _, _ -> commitPaceText(tv); false }
        b.etPace.setOnFocusChangeListener { v, has -> if (!has) commitPaceText(v as TextView) }
        b.etSpeed.setOnEditorActionListener { tv, _, _ -> commitSpeedText(tv); false }
        b.etSpeed.setOnFocusChangeListener { v, has -> if (!has) commitSpeedText(v as TextView) }
        val presets = mapOf(
            R.id.chipWalk to PacePreset.WALK,
            R.id.chipJog to PacePreset.JOG,
            R.id.chipCampus to PacePreset.CAMPUS,
            R.id.chipTest to PacePreset.FITNESS_TEST
        )
        presets.forEach { (id, preset) ->
            findViewById<View>(id).setOnClickListener {
                setPaceFields(preset.paceSecPerKm, fromSlider = false, fromText = null)
                update { it.copy(paceSecPerKm = preset.paceSecPerKm) }
            }
        }
    }

    private fun commitPaceText(tv: TextView) {
        if (binding) return
        val sec = CampusRunPlan.parsePace(tv.text?.toString().orEmpty())
        if (sec == null) {
            setPaceFields(plan.paceSecPerKm, false, null)
            return
        }
        setPaceFields(sec, fromSlider = false, fromText = tv)
        update { it.copy(paceSecPerKm = sec) }
    }

    private fun commitSpeedText(tv: TextView) {
        if (binding) return
        val v = tv.text?.toString()?.replace(',', '.')?.toDoubleOrNull()
        if (v == null || v <= 0.0) {
            setPaceFields(plan.paceSecPerKm, false, null)
            return
        }
        val sec = CampusRunPlan.speedToPace(v).coerceIn(CampusRunPlan.MIN_PACE_SEC, CampusRunPlan.MAX_PACE_SEC)
        setPaceFields(sec, fromSlider = false, fromText = tv)
        update { it.copy(paceSecPerKm = sec) }
    }

    /** 配速三处显示（文本、m/s、滑块）同步，[fromText] 是用户正在改的那个框，不回写 */
    private fun setPaceFields(sec: Int, fromSlider: Boolean, fromText: TextView?) {
        val was = binding
        binding = true
        val clamped = sec.coerceIn(CampusRunPlan.MIN_PACE_SEC, CampusRunPlan.MAX_PACE_SEC)
        if (fromText !== b.etPace) b.etPace.setText(CampusRunPlan.formatPace(clamped))
        if (fromText !== b.etSpeed) b.etSpeed.setText(String.format(Locale.US, "%.2f", CampusRunPlan.paceToSpeed(clamped)))
        if (!fromSlider) b.sliderPace.value = ((clamped / 5) * 5).toFloat().coerceIn(b.sliderPace.valueFrom, b.sliderPace.valueTo)
        val presetId = when (clamped) {
            PacePreset.WALK.paceSecPerKm -> R.id.chipWalk
            PacePreset.JOG.paceSecPerKm -> R.id.chipJog
            PacePreset.CAMPUS.paceSecPerKm -> R.id.chipCampus
            PacePreset.FITNESS_TEST.paceSecPerKm -> R.id.chipTest
            else -> View.NO_ID
        }
        if (presetId == View.NO_ID) b.chipsPace.clearCheck() else b.chipsPace.check(presetId)
        binding = was
    }

    // ---------------------------------------------------------------- 目标

    private fun wireTarget() {
        onToggle(b.groupTarget) { id ->
            update { it.copy(targetKind = if (id == R.id.btnTargetLaps) CampusRunPlan.TargetKind.LAPS else CampusRunPlan.TargetKind.DISTANCE) }
            bindTargetField()
        }
        val km = mapOf(R.id.chip2k to 2000, R.id.chip3k to 3000, R.id.chip5k to 5000)
        km.forEach { (id, m) ->
            findViewById<View>(id).setOnClickListener {
                update { it.copy(targetKind = CampusRunPlan.TargetKind.DISTANCE, targetMeters = m) }
                binding = true
                b.groupTarget.check(R.id.btnTargetDistance)
                binding = false
                bindTargetField()
            }
        }
        b.etTarget.setOnFocusChangeListener { _, has -> if (!has) commitTarget() }
        b.etTarget.setOnEditorActionListener { _, _, _ -> commitTarget(); false }
        b.swCooldown.setOnCheckedChangeListener { _, on ->
            if (!binding) update { it.copy(finishMode = if (on) CampusRunPlan.FinishMode.COOLDOWN else CampusRunPlan.FinishMode.STOP) }
        }
    }

    private fun commitTarget() {
        if (binding) return
        val n = b.etTarget.text?.toString()?.trim()?.toIntOrNull()
        if (n != null && n > 0) {
            update {
                if (it.targetKind == CampusRunPlan.TargetKind.LAPS) it.copy(targetLaps = n) else it.copy(targetMeters = n)
            }
        }
        bindTargetField()
    }

    private fun bindTargetField() {
        binding = true
        val laps = plan.targetKind == CampusRunPlan.TargetKind.LAPS
        b.tilTarget.hint = getString(if (laps) R.string.run_target_laps_hint else R.string.run_target_meters_hint)
        b.etTarget.setText(String.format(Locale.US, "%d", if (laps) plan.targetLaps else plan.targetMeters))
        b.chipsDistance.visibility = if (laps) View.GONE else View.VISIBLE
        val chip = when (plan.targetMeters) {
            2000 -> R.id.chip2k
            3000 -> R.id.chip3k
            5000 -> R.id.chip5k
            else -> View.NO_ID
        }
        if (laps || chip == View.NO_ID) b.chipsDistance.clearCheck() else b.chipsDistance.check(chip)
        binding = false
        renderDerived()
    }

    // ---------------------------------------------------------------- 拟真

    private fun wireRealism() {
        b.sliderLateral.addOnChangeListener { _, v, fromUser -> if (fromUser) update { it.copy(lateralM = v.toDouble()) } }
        onToggle(b.groupLevel) { id ->
            update {
                it.copy(
                    realismLevel = when (id) {
                        R.id.btnLevel0 -> 0
                        R.id.btnLevel1 -> 1
                        R.id.btnLevel3 -> 3
                        else -> 2
                    }
                )
            }
        }
        b.sliderFluct.addOnChangeListener { _, v, fromUser -> if (fromUser) update { it.copy(fluctuationPct = v.roundToInt()) } }
        b.swAutoCadence.setOnCheckedChangeListener { _, on -> if (!binding) update { it.copy(autoCadence = on) } }
        b.sliderCadence.addOnChangeListener { _, v, fromUser -> if (fromUser) update { it.copy(fixedCadenceSpm = v.roundToInt()) } }
        onToggle(b.groupPose) { id ->
            update {
                it.copy(
                    pose = when (id) {
                        R.id.btnPoseHand -> "handheld"
                        R.id.btnPoseFlat -> "flat"
                        else -> "pocket"
                    }
                )
            }
        }
        b.swSensors.setOnCheckedChangeListener { _, on -> if (!binding) update { it.copy(syncSensors = on) } }
    }

    /** 由设定推出的说明文字：km/h、步频、预计用时、偏移幅度等 */
    private fun renderDerived() {
        val kmh = plan.speedMps * 3.6
        b.tvPaceInfo.text = getString(R.string.run_pace_info_fmt, kmh, plan.baseCadenceSpm.roundToInt())
        val t = track
        val target = if (t != null) plan.targetMetersFor(t.lapLength) else plan.targetMeters.toDouble()
        val minutes = (target / plan.speedMps / 60.0)
        b.tvTargetInfo.text = when {
            t == null -> getString(R.string.run_target_info_noroute_fmt, target / 1000.0, minutes)
            plan.targetKind == CampusRunPlan.TargetKind.LAPS -> getString(R.string.run_target_info_laps_fmt, target / 1000.0, minutes)
            else -> getString(R.string.run_target_info_fmt, target / t.lapLength, minutes)
        }
        b.tvLateral.text = getString(R.string.run_lateral_fmt, plan.lateralM)
        b.tvFluct.text = getString(R.string.run_fluct_fmt, plan.fluctuationPct)
        b.tvCadenceFixed.text = getString(R.string.run_cadence_fixed_fmt, plan.fixedCadenceSpm)
        b.sliderCadence.isEnabled = !plan.autoCadence
        b.tvCadenceFixed.alpha = if (plan.autoCadence) 0.5f else 1f
        b.tvEnv.text = if (plan.envSnapshotIds.isEmpty()) getString(R.string.run_env_none)
        else getString(R.string.run_env_count_fmt, plan.envSnapshotIds.size)
        b.tvRestartApp.text = if (plan.restartPackage.isBlank()) getString(R.string.run_restart_none)
        else getString(R.string.run_restart_fmt, appLabel(plan.restartPackage))
        b.btnStart.isEnabled = track != null && !CampusRunSession.isActive
    }

    // ---------------------------------------------------------------- 步态

    private fun wireGait() {
        b.swUseGait.setOnCheckedChangeListener { _, on -> if (!binding) update { it.copy(useGaitTemplate = on) } }
        b.btnRecordGait.setOnClickListener { recordGait.launch(Intent(this, GaitRecordActivity::class.java)) }
        b.btnDeleteGait.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage(R.string.run_gait_delete_confirm)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_delete) { _, _ ->
                    app.prefs.gaitTemplate = ""
                    renderGait()
                }
                .show()
        }
    }

    private fun renderGait() {
        val tpl = GaitTemplate.decode(app.prefs.gaitTemplate)
        b.tvGait.text = if (tpl == null) getString(R.string.run_gait_none)
        else getString(R.string.run_gait_fmt, tpl.cadenceSpm, tpl.strideCount)
        b.btnDeleteGait.visibility = if (tpl == null) View.GONE else View.VISIBLE
        b.swUseGait.isEnabled = tpl != null
        b.btnRecordGait.setText(if (tpl == null) R.string.run_record_gait else R.string.run_rerecord_gait)
    }

    // ---------------------------------------------------------------- 环境 + 跑步 App

    private fun wireEnv() {
        b.btnPickEnv.setOnClickListener { pickSnapshots() }
        b.btnPickApp.setOnClickListener { pickRestartApp() }
        b.tvRestartHint.visibility = if (app.prefs.runMode == RunMode.ROOT) View.VISIBLE else View.GONE
    }

    private fun pickSnapshots() {
        lifecycleScope.launch {
            val all = app.repo.snapshots()
            if (all.isEmpty()) {
                Toast.makeText(this@CampusRunActivity, R.string.run_env_empty, Toast.LENGTH_LONG).show()
                return@launch
            }
            val checked = BooleanArray(all.size) { all[it].id in plan.envSnapshotIds }
            MaterialAlertDialogBuilder(this@CampusRunActivity)
                .setTitle(R.string.run_pick_env)
                .setMultiChoiceItems(all.map { it.label }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_confirm) { _, _ ->
                    update { p -> p.copy(envSnapshotIds = all.filterIndexed { i, _ -> checked[i] }.map { it.id }) }
                }
                .show()
        }
    }

    private fun appLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun pickRestartApp() {
        if (app.prefs.runMode != RunMode.ROOT) {
            Toast.makeText(this, R.string.run_restart_root_only, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val apps = withContext(AppDispatchers.io) {
                val pm = packageManager
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcher, 0)
                    .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                    .filter { it.first != packageName }
                    .distinctBy { it.first }
                    .sortedBy { it.second.lowercase(Locale.ROOT) }
            }
            val labels = listOf(getString(R.string.run_restart_none_option)) + apps.map { it.second }
            MaterialAlertDialogBuilder(this@CampusRunActivity)
                .setTitle(R.string.run_pick_app)
                .setItems(labels.toTypedArray()) { _, which ->
                    update { it.copy(restartPackage = if (which == 0) "" else apps[which - 1].first) }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    // ---------------------------------------------------------------- 开始 / 仪表盘

    private fun startRun(hookChecked: Boolean = false) {
        currentFocus?.clearFocus()
        val r = route
        if (r == null || track == null) {
            Toast.makeText(this, R.string.run_no_route_hint, Toast.LENGTH_LONG).show()
            return
        }
        if (RouteRecordingService.state.value.recording) {
            Toast.makeText(this, R.string.run_stop_recording_first, Toast.LENGTH_LONG).show()
            return
        }
        if (!hookChecked && SetupGuideActivity.warnIfSystemHookMissing(this) { startRun(hookChecked = true) }) return
        val mode = app.prefs.runMode ?: RunMode.NOROOT
        if (mode == RunMode.NOROOT && !NoRootMockEngine.isMockLocationPermitted(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_mock_perm_title)
                .setMessage(R.string.dialog_mock_perm_msg)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                }
                .show()
            return
        }
        lifecycleScope.launch {
            when (CampusRunSession.start(this@CampusRunActivity, plan, r)) {
                CampusRunSession.StartResult.Ok -> b.scroll.smoothScrollTo(0, 0)
                CampusRunSession.StartResult.RouteTooShort ->
                    Toast.makeText(this@CampusRunActivity, R.string.run_route_too_short, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun wireDashboard() {
        b.btnPause.setOnClickListener { CampusRunSession.togglePause(this) }
        b.btnStop.setOnClickListener { app.controller.stopMock() }
        b.btnJoystick.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, R.string.run_overlay_needed, Toast.LENGTH_LONG).show()
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                return@setOnClickListener
            }
            app.controller.setJoystickActive(!app.prefs.joystickEnabled)
        }
    }

    private fun renderLive(live: CampusRunSession.Live?) {
        val running = live != null
        b.cardDashboard.visibility = if (running) View.VISIBLE else View.GONE
        b.tvIntro.visibility = if (running) View.GONE else View.VISIBLE
        b.btnStart.isEnabled = !running && track != null
        b.btnStart.setText(if (running) R.string.run_in_progress else R.string.run_start)
        if (live == null) return
        val f = live.frame
        if (f == null) {
            b.tvPhase.setText(R.string.run_phase_starting)
            return
        }
        val totalLaps = (f.targetMeters / live.lapLength).let { if (it < 10) String.format(Locale.US, "%.1f", it) else it.roundToInt().toString() }
        val lapNow = (f.courseMeters / live.lapLength).let { String.format(Locale.US, "%.1f", it) }
        b.tvPhase.text = getString(
            when (f.phase) {
                CampusRunEngine.Phase.RUNNING -> R.string.run_phase_running_fmt
                CampusRunEngine.Phase.PAUSED -> R.string.run_phase_paused_fmt
                CampusRunEngine.Phase.RETURNING -> R.string.run_phase_returning_fmt
                CampusRunEngine.Phase.COOLDOWN -> R.string.run_phase_cooldown_fmt
                CampusRunEngine.Phase.FINISHED -> R.string.run_phase_finished_fmt
            },
            lapNow, totalLaps
        )
        b.tvDistance.text = getString(R.string.run_distance_fmt, f.courseMeters / 1000.0, f.targetMeters / 1000.0)
        b.progressRun.setProgressCompat(((f.courseMeters / f.targetMeters).coerceIn(0.0, 1.0) * 1000).toInt(), false)
        b.tvPaceNow.text = if (f.speedMps > 0.3) CampusRunPlan.formatPace(CampusRunPlan.speedToPace(f.speedMps).coerceAtMost(5999)) else "--"
        b.tvPaceAvg.text = if (f.avgPaceSecPerKm > 0) CampusRunPlan.formatPace(f.avgPaceSecPerKm) else "--"
        b.tvCadence.text = if (f.cadenceSpm > 1) String.format(Locale.US, "%d", f.cadenceSpm.roundToInt()) else "--"
        b.tvSteps.text = String.format(Locale.US, "%d", f.runSteps)
        b.tvElapsed.text = clock(f.elapsedMs / 1000)
        b.tvRemaining.text = clock(f.remainingSec.toLong())
        val paused = f.phase == CampusRunEngine.Phase.PAUSED
        b.btnPause.setText(if (paused) R.string.action_resume else R.string.action_pause)
        val canPause = f.phase == CampusRunEngine.Phase.RUNNING || paused
        b.btnPause.isEnabled = canPause
        // 冷却和完成阶段不能再暂停：直接收起按钮，只留“停止模拟”
        b.btnPause.visibility = if (canPause || f.phase == CampusRunEngine.Phase.RETURNING) View.VISIBLE else View.GONE
        b.btnJoystick.visibility = if (paused) View.VISIBLE else View.GONE
        b.tvDashHint.text = getString(
            when (f.phase) {
                CampusRunEngine.Phase.PAUSED -> R.string.run_pause_hint
                CampusRunEngine.Phase.RETURNING -> R.string.run_returning_hint
                CampusRunEngine.Phase.FINISHED -> R.string.run_finished_hint
                else -> if (live.usingTemplate) R.string.run_hint_template else R.string.run_hint_builtin
            }
        )
    }

    private fun clock(sec: Long): String {
        val s = sec.coerceAtLeast(0)
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }
}
