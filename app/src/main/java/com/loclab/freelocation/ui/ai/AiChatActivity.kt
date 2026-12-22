package com.loclab.freelocation.ui.ai

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.ai.AiChatSession
import com.loclab.freelocation.ai.AiConfig
import com.loclab.freelocation.ai.AiToolHost
import com.loclab.freelocation.ai.ChatCommand
import com.loclab.freelocation.ai.ChatCommands
import com.loclab.freelocation.ai.ChatItem
import com.loclab.freelocation.ai.ConversationMeta
import com.loclab.freelocation.ai.MapFocus
import com.loclab.freelocation.ai.RoutePlan
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.databinding.ActivityAiChatBinding
import com.loclab.freelocation.databinding.DialogAuthConfirmBinding
import com.loclab.freelocation.databinding.ItemChatMessageBinding
import com.loclab.freelocation.databinding.ItemChatRouteBinding
import com.loclab.freelocation.databinding.ItemConversationBinding
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.ui.route.EditRouteActivity
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.MapTileSources
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import java.util.Locale
import kotlin.coroutines.resume

/**
 * AI 助手：左边是对话，右侧抽屉是历史对话，顶部是可收起的地图面板。
 * plan_route 的结果显示成路线卡片（确认启动 / 不满意 / 地图 / 编辑），点地图就画到顶部地图里。
 */
class AiChatActivity : AppCompatActivity(), AiToolHost {

    private lateinit var binding: ActivityAiChatBinding
    private var appliedSkin: String = ""
    private val adapter = ChatAdapter()
    private val convAdapter = ConversationAdapter()
    private var busy = false
    private var imeVisible = false
    private var focus: MapFocus? = null
    private val mapOverlays = mutableListOf<Overlay>()
    private var mapPoints: List<GeoPoint> = emptyList()
    private var lastMapKey: String? = null

    /** 地图面板收起与否只是界面偏好，放在私有 prefs，不进 Xposed 读得到的 loclab_prefs。 */
    private val uiPrefs by lazy { getSharedPreferences("loclab_ai_ui", MODE_PRIVATE) }
    private var mapHidden: Boolean
        get() = uiPrefs.getBoolean("map_hidden", false)
        set(v) { uiPrefs.edit().putBoolean("map_hidden", v).apply() }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        MapTileSources.ensureInitialized(this)
        binding = ActivityAiChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)
        AiChatSession.init(this)

        // 左上角返回：走系统返回分发，和手势/返回键行为一致；先收起键盘，避免第一下只关了输入法
        binding.toolbar.navigationContentDescription = getString(R.string.ai_back)
        binding.toolbar.setNavigationOnClickListener {
            hideKeyboard()
            onBackPressedDispatcher.onBackPressed()
        }
        binding.toolbar.inflateMenu(R.menu.menu_ai_chat)
        binding.toolbar.setOnMenuItemClickListener(::onMenuItem)
        SkinManager.styleToolbar(binding.toolbar)

        binding.rvMessages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvMessages.adapter = adapter
        binding.rvMessages.itemAnimator = null
        binding.rvConversations.layoutManager = LinearLayoutManager(this)
        binding.rvConversations.adapter = convAdapter

        binding.btnNewChat.setOnClickListener {
            AiChatSession.newConversation()
            binding.drawer.closeDrawer(GravityCompat.END)
            binding.etInput.requestFocus()
        }
        binding.btnSend.setOnClickListener { send() }
        binding.etInput.doAfterTextChanged { showCommandSuggestions(it?.toString().orEmpty()) }
        binding.tvEmpty.setOnClickListener { if (!AiConfig(this).isConfigured) showSettingsDialog() }
        buildChips()
        setupMap()
        applyInsets()
        refreshHeader()

        val drawerBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = binding.drawer.closeDrawer(GravityCompat.END)
        }
        onBackPressedDispatcher.addCallback(this, drawerBack)
        binding.drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) { drawerBack.isEnabled = true; hideKeyboard() }
            override fun onDrawerClosed(drawerView: View) { drawerBack.isEnabled = false }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AiChatSession.items.combine(AiChatSession.busy) { a, b -> a to b }.collect { (items, isBusy) ->
                        render(items, isBusy)
                    }
                }
                launch {
                    AiChatSession.title.collect { t ->
                        binding.toolbar.title = t.ifBlank { getString(R.string.title_ai_assistant) }
                    }
                }
                launch {
                    AiChatSession.list.combine(AiChatSession.currentId) { a, b -> a to b }.collect { (list, cur) ->
                        convAdapter.current = cur
                        convAdapter.submitList(list)
                        convAdapter.notifyDataSetChanged()
                    }
                }
                launch {
                    AiChatSession.mapFocus.collect { f ->
                        focus = f
                        drawMap(f)
                        updateMapPanel()
                    }
                }
            }
        }
    }

    /** targetSdk 35 在 Android 15+ 强制全面屏：工具栏要让出状态栏，底部输入框要让出导航栏和键盘。 */
    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.drawer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.content.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            binding.drawerPanel.updatePadding(top = bars.top, bottom = bars.bottom, right = bars.right)
            val nowIme = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (nowIme != imeVisible) {
                imeVisible = nowIme
                // 打字时把地图收起来，给对话留地方；收起键盘再回来
                binding.root.post { updateMapPanel() }
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etInput.windowToken, 0)
    }

    private fun showKeyboard() {
        binding.etInput.requestFocus()
        binding.etInput.setSelection(binding.etInput.text?.length ?: 0)
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        binding.etInput.post { imm?.showSoftInput(binding.etInput, InputMethodManager.SHOW_IMPLICIT) }
    }

    /** 副标题显示「服务商 · 模型」；未配置时空状态提示点击设置。 */
    private fun refreshHeader() {
        val cfg = AiConfig(this)
        binding.toolbar.subtitle = if (cfg.isConfigured) "${cfg.provider.name} · ${cfg.model}" else null
        if (cfg.isConfigured) binding.tvEmpty.setText(R.string.ai_empty_sub) else binding.tvEmpty.setText(R.string.ai_not_configured_tap)
        binding.chips.isVisible = cfg.isConfigured
    }

    private fun buildChips() {
        val ids = intArrayOf(R.string.ai_suggest_where, R.string.ai_suggest_route, R.string.ai_suggest_set, R.string.ai_suggest_diag)
        binding.chips.removeAllViews()
        for (id in ids) {
            val chip = Chip(this).apply {
                text = getString(id)
                isCheckable = false
                setOnClickListener { sendText(getString(id)) }
            }
            binding.chips.addView(chip)
        }
        binding.chips.addView(Chip(this).apply {
            text = getString(R.string.ai_cmd_chip)
            isCheckable = false
            setOnClickListener {
                binding.etInput.setText("/")
                showKeyboard()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        AiChatSession.host = this
    }

    override fun onResume() {
        super.onResume()
        if (LocLabApp.from(this).prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        binding.mapView.onResume()
    }

    override fun onPause() {
        binding.mapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        if (AiChatSession.host === this) AiChatSession.host = null
        super.onStop()
    }

    override fun onDestroy() {
        binding.mapView.onDetach()
        super.onDestroy()
    }

    private fun render(raw: List<ChatItem>, isBusy: Boolean) {
        val items = ChatItem.routeCardsLast(raw)
        val busyChanged = busy != isBusy
        busy = isBusy
        binding.emptyState.isVisible = items.isEmpty()
        binding.progress.visibility = if (isBusy) View.VISIBLE else View.INVISIBLE
        binding.btnSend.isEnabled = !isBusy
        binding.btnSend.alpha = if (isBusy) 0.4f else 1f
        binding.toolbar.menu.findItem(R.id.action_ai_stop)?.isVisible = isBusy
        adapter.submitList(items) {
            // 列表内容没变时 DiffUtil 不会重绑，路线卡片的按钮会卡在 busy 时的灰色状态
            if (busyChanged) {
                items.forEachIndexed { i, it ->
                    if (it.kind == ChatItem.Kind.ROUTE) adapter.notifyItemChanged(i, PAYLOAD_BUSY)
                }
            }
            if (items.isNotEmpty()) binding.rvMessages.scrollToPosition(items.size - 1)
        }
    }

    private fun send() {
        val text = binding.etInput.text?.toString().orEmpty().trim()
        if (text.isEmpty() || busy) return
        // 「/定位」后面没写内容：留在输入框里提示补上，不白跑一轮模型
        val cmd = ChatCommands.parse(text)
        if (cmd != null && cmd.command.needsArg && cmd.arg.isBlank()) {
            fillCommand(cmd.command)
            Toast.makeText(this, getString(R.string.ai_cmd_need_arg, cmd.command.key, cmd.command.example), Toast.LENGTH_SHORT).show()
            return
        }
        if (sendText(text)) binding.etInput.setText("")
    }

    /** 输入框以「/」开头、还没打空格时，在输入框上方列出匹配的指令。 */
    private fun showCommandSuggestions(text: String) {
        val matches = ChatCommands.suggest(text)
        binding.cmdList.removeAllViews()
        binding.cmdScroll.isVisible = matches.isNotEmpty()
        if (matches.isEmpty()) return
        for (c in matches) binding.cmdList.addView(commandRow(c))
        val rowH = dp(this, 48)
        binding.cmdScroll.layoutParams = binding.cmdScroll.layoutParams.apply {
            height = if (matches.size > 4) rowH * 9 / 2 else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        binding.cmdScroll.scrollTo(0, 0)
    }

    private fun commandRow(c: ChatCommand): View {
        val strong = SkinManager.resolveColor(this, R.attr.loclabTextStrong, R.color.textStrong)
        val muted = ContextCompat.getColor(this, R.color.textMuted)
        val label = SpannableStringBuilder().apply {
            append(c.icon).append("  ")
            val start = length
            append("/").append(c.key)
            setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("   ")
            val s2 = length
            append(c.title)
            if (c.example.isNotEmpty()) append("  · ").append(c.example)
            setSpan(android.text.style.ForegroundColorSpan(muted), s2, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(0.88f), s2, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return TextView(this).apply {
            text = label
            setTextColor(strong)
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(this@AiChatActivity, 48)
            setPadding(dp(this@AiChatActivity, 16), 0, dp(this@AiChatActivity, 16), 0)
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            contentDescription = "/${c.key} ${c.title}"
            setOnClickListener {
                if (c.needsArg) fillCommand(c)
                else if (sendText("/${c.key}")) binding.etInput.setText("")
            }
        }
    }

    /** 把「/定位 」填进输入框，光标放到最后，等用户写内容。 */
    private fun fillCommand(c: ChatCommand) {
        binding.etInput.setText("/${c.key} ")
        showKeyboard()
    }

    /** 发出去了返回 true。 */
    private fun sendText(text: String): Boolean {
        if (busy) {
            Toast.makeText(this, R.string.ai_route_busy, Toast.LENGTH_SHORT).show()
            return false
        }
        if (!AiConfig(this).isConfigured && !ChatCommands.isHelp(text)) {
            showSettingsDialog()
            return false
        }
        AiChatSession.send(this, text)
        return true
    }

    private fun onMenuItem(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_ai_new -> { AiChatSession.newConversation(); true }
        R.id.action_ai_history -> {
            hideKeyboard()
            binding.drawer.openDrawer(GravityCompat.END)
            true
        }
        R.id.action_ai_map -> {
            if (focus == null) {
                Toast.makeText(this, R.string.ai_map_nothing, Toast.LENGTH_SHORT).show()
            } else {
                mapHidden = binding.mapPanel.isVisible
                if (!mapHidden) hideKeyboard()
                updateMapPanel()
            }
            true
        }
        R.id.action_ai_settings -> { showSettingsDialog(); true }
        R.id.action_ai_model -> { showModelSwitcher(); true }
        R.id.action_ai_clear -> {
            AlertDialog.Builder(this)
                .setMessage(R.string.ai_clear_confirm)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.ai_clear) { _, _ -> AiChatSession.clear() }
                .show()
            true
        }
        R.id.action_ai_stop -> { AiChatSession.stop(); true }
        else -> false
    }

    private fun showSettingsDialog() {
        AiSettingsDialog(this) { refreshHeader() }.show()
    }

    /** 在已启用的模型之间快速切换（当前服务商）。 */
    private fun showModelSwitcher() {
        val cfg = AiConfig(this)
        val models = cfg.enabledModelsOf(cfg.providerId).toMutableList()
        if (cfg.model.isNotBlank() && cfg.model !in models) models.add(0, cfg.model)
        if (models.isEmpty()) {
            Toast.makeText(this, R.string.ai_model_switch_empty, Toast.LENGTH_SHORT).show()
            showSettingsDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ai_model_switch) + " · " + cfg.provider.name)
            .setSingleChoiceItems(models.toTypedArray(), models.indexOf(cfg.model)) { d, which ->
                cfg.model = models[which]
                refreshHeader()
                Toast.makeText(this, getString(R.string.ai_model_switched, models[which]), Toast.LENGTH_SHORT).show()
                d.dismiss()
            }
            .setNeutralButton(R.string.ai_settings) { _, _ -> showSettingsDialog() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // ---------------- 地图面板 ----------------

    private fun setupMap() {
        val map = binding.mapView
        lastMapKey = MapTileSources.resolveEffectiveMapKey(this)
        MapTileSources.configureMap(this, map)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        map.setMultiTouchControls(true)
        binding.btnMapHide.setOnClickListener { mapHidden = true; updateMapPanel() }
        binding.btnMapFit.setOnClickListener { zoomToFocus() }
        binding.btnMapOpenMain.setOnClickListener {
            val nav = if (focus is MapFocus.Point) R.id.nav_mock_location else R.id.nav_mock_route
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_NAV, nav)
            )
        }
    }

    private fun updateMapPanel() {
        val show = focus != null && !mapHidden && !imeVisible
        if (show == binding.mapPanel.isVisible) return
        binding.mapPanel.isVisible = show
        if (show) binding.mapView.addOnFirstLayoutListener { _, _, _, _, _ -> zoomToFocus() }
        if (show) binding.mapView.post { zoomToFocus() }
    }

    private fun drawMap(f: MapFocus?) {
        val map = binding.mapView
        mapOverlays.forEach { map.overlays.remove(it) }
        mapOverlays.clear()
        mapPoints = emptyList()
        if (f == null) {
            map.invalidate()
            return
        }
        val (targetLat, targetLng) = when (f) {
            is MapFocus.Route -> f.plan.points.firstOrNull()?.let { it.latitude to it.longitude } ?: (null to null)
            is MapFocus.Point -> f.lat to f.lng
        }
        if (targetLat != null && targetLng != null) {
            val desiredKey = MapTileSources.resolveEffectiveMapKey(this, targetLat, targetLng)
            if (desiredKey != lastMapKey) {
                lastMapKey = desiredKey
                MapTileSources.configureMap(this, map, targetLat, targetLng)
            }
        }
        when (f) {
            is MapFocus.Route -> {
                val pts = f.plan.points.map { MapTileSources.wgs84ToMapGeoPoint(this, it.latitude, it.longitude) }
                if (pts.isEmpty()) return
                val color = SkinManager.resolveColor(
                    this,
                    if (f.started) R.attr.loclabPrimary else R.attr.loclabPrimaryContainer,
                    if (f.started) R.color.colorPrimary else R.color.colorAccent
                )
                val line = Polyline(map).apply {
                    setPoints(pts)
                    outlinePaint.color = color
                    outlinePaint.strokeWidth = 8f
                }
                map.overlays.add(line)
                mapOverlays += line
                addPinColor(pts.first(), f.plan.startName.ifBlank { getString(R.string.label_start_point) }, SkinManager.resolveColor(this, R.attr.loclabPrimary, R.color.colorPrimary))
                if (pts.size > 1) addPinColor(pts.last(), f.plan.endName.ifBlank { getString(R.string.label_end_point) }, ContextCompat.getColor(this, R.color.errorText))
                mapPoints = pts
                val km = f.plan.roadKm ?: f.plan.distanceKm
                val state = getString(if (f.started) R.string.ai_route_started else R.string.ai_route_pending)
                binding.tvMapCaption.text = "${f.plan.name} · ${fmtKm(km)} km · $state"
            }
            is MapFocus.Point -> {
                val gp = MapTileSources.wgs84ToMapGeoPoint(this, f.lat, f.lng)
                addPinColor(gp, f.name, SkinManager.resolveColor(this, R.attr.loclabPrimary, R.color.colorPrimary))
                mapPoints = listOf(gp)
                binding.tvMapCaption.text = f.name.ifBlank { String.format(Locale.US, "%.5f, %.5f", f.lat, f.lng) }
            }
        }
        if (binding.mapPanel.isVisible) zoomToFocus()
        map.invalidate()
    }

    private fun addPinColor(gp: GeoPoint, title: String, color: Int) {
        val map = binding.mapView
        val pin = ContextCompat.getDrawable(this, R.drawable.ic_pin)?.mutate()?.apply {
            setTint(color)
        }
        val m = Marker(map).apply {
            position = gp
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            this.title = title
            if (pin != null) icon = pin
        }
        map.overlays.add(m)
        mapOverlays += m
    }

    private fun zoomToFocus() {
        val map = binding.mapView
        val pts = mapPoints
        if (pts.isEmpty() || map.width == 0 || map.height == 0) return
        if (pts.size >= 2) {
            runCatching { map.zoomToBoundingBox(BoundingBox.fromGeoPoints(pts).increaseByScale(1.1f), false, dp(this, 56)) }
                .onFailure { map.controller.setCenter(pts.first()) }
        } else {
            map.controller.setZoom(16.0)
            map.controller.setCenter(pts.first())
        }
        map.invalidate()
    }

    // ---------------- 路线卡片动作 ----------------

    private fun onStartRoute(item: ChatItem) {
        if (!AiChatSession.confirmPlan(this, item.id)) {
            Toast.makeText(this, R.string.ai_route_busy, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onShowOnMap(item: ChatItem) {
        mapHidden = false
        hideKeyboard()
        AiChatSession.focusPlan(item.id)
        updateMapPanel()
        zoomToFocus()
    }

    /** 编辑：已存过就直接打开；没存过先存成一条路线，记下 id，再打开编辑页。 */
    private fun onEditRoute(item: ChatItem) {
        val plan = item.plan ?: return
        if (plan.routeId > 0) {
            openEditor(plan.routeId)
            return
        }
        if (plan.points.size < 2) return
        lifecycleScope.launch {
            val app = LocLabApp.from(this@AiChatActivity)
            val first = plan.points.first()
            val last = plan.points.last()
            val route = MockRouteItem(
                name = plan.name,
                startName = plan.startName,
                startLat = first.latitude, startLng = first.longitude,
                endName = plan.endName,
                endLat = last.latitude, endLng = last.longitude,
                waypoints = plan.points,
                speedMps = (plan.speedKmh / 3.6).toFloat().coerceAtLeast(0.1f),
            )
            val id = runCatching { app.repo.addRoute(route) }.getOrDefault(-1L)
            if (id <= 0) {
                Toast.makeText(this@AiChatActivity, R.string.ai_route_save_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            AiChatSession.attachRouteId(item.id, id)
            openEditor(id)
        }
    }

    private fun openEditor(routeId: Long) {
        startActivity(Intent(this, EditRouteActivity::class.java).putExtra(EditRouteActivity.EXTRA_ROUTE_ID, routeId))
    }

    /** 不满意：给几个常见理由，一点就让模型重新规划；也可以自己说。 */
    private fun onRejectRoute(item: ChatItem) {
        val plan = item.plan ?: return
        val tag = "（plan_id=${plan.id}）"
        val options = arrayOf(
            getString(R.string.ai_reject_other_route),
            getString(R.string.ai_reject_mode),
            getString(R.string.ai_reject_time),
            getString(R.string.ai_reject_custom),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_reject_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> reject(item, "这条路线「${plan.name}」不满意，换一条明显不同的路线，其他条件不变$tag")
                    1 -> pickMode(item, plan, tag)
                    2 -> askTime(item, plan, tag)
                    else -> {
                        AiChatSession.rejectPlan(this, item.id, null)
                        binding.etInput.setText(getString(R.string.ai_reject_prefill))
                        showKeyboard()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun reject(item: ChatItem, followUp: String) {
        if (busy) {
            Toast.makeText(this, R.string.ai_route_busy, Toast.LENGTH_SHORT).show()
            return
        }
        AiChatSession.rejectPlan(this, item.id, followUp)
    }

    private fun pickMode(item: ChatItem, plan: RoutePlan, tag: String) {
        val labels = arrayOf(getString(R.string.ai_mode_walk), getString(R.string.ai_mode_bike), getString(R.string.ai_mode_drive), getString(R.string.ai_mode_fly))
        val values = arrayOf("walk", "bike", "drive", "fly")
        val cur = values.indexOf(normalizeMode(plan.mode))
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_reject_mode)
            .setSingleChoiceItems(labels, cur) { d, which ->
                d.dismiss()
                reject(item, "这条路线「${plan.name}」不满意，改成${labels[which]}（mode=${values[which]}），重新规划，其他条件不变$tag")
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun askTime(item: ChatItem, plan: RoutePlan, tag: String) {
        val input = EditText(this).apply {
            hint = getString(R.string.ai_reject_time_hint)
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            val pad = dp(this@AiChatActivity, 20)
            setPadding(pad, dp(this@AiChatActivity, 8), pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_reject_time)
            .setView(box)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val t = input.text?.toString().orEmpty().trim()
                if (t.isNotEmpty()) reject(item, "这条路线「${plan.name}」不满意，调整时间：$t，按这个重新规划$tag")
            }
            .show()
    }

    // ---------------- AiToolHost ----------------

    override suspend fun confirmMockAuthorization(): Boolean {
        if (isFinishing || isDestroyed) return false
        return suspendCancellableCoroutine { cont: CancellableContinuation<Boolean> ->
            val authBinding = DialogAuthConfirmBinding.inflate(layoutInflater)
            var answered = false
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.dialog_auth_title)
                .setView(authBinding.root)
                .setNegativeButton(R.string.action_cancel) { _, _ ->
                    answered = true
                    if (cont.isActive) cont.resume(false)
                }
                .setPositiveButton(R.string.action_confirm_allowed) { _, _ ->
                    answered = true
                    LocLabApp.from(this).prefs.authRememberedNoRoot = authBinding.cbRememberAuth.isChecked
                    if (cont.isActive) cont.resume(true)
                }
                .setOnDismissListener { if (!answered && cont.isActive) cont.resume(false) }
                .show()
            cont.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
        }
    }

    // ---------------- 消息列表 ----------------

    private inner class ChatAdapter : ListAdapter<ChatItem, RecyclerView.ViewHolder>(CHAT_DIFF) {

        inner class TextVH(val b: ItemChatMessageBinding) : RecyclerView.ViewHolder(b.root)
        inner class RouteVH(val b: ItemChatRouteBinding) : RecyclerView.ViewHolder(b.root)

        override fun getItemViewType(position: Int) =
            if (getItem(position).kind == ChatItem.Kind.ROUTE && getItem(position).plan != null) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 1) RouteVH(ItemChatRouteBinding.inflate(inf, parent, false))
            else TextVH(ItemChatMessageBinding.inflate(inf, parent, false))
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (holder is RouteVH && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_BUSY }) {
                holder.b.btnRouteStart.isEnabled = !busy
                holder.b.btnRouteReject.isEnabled = !busy
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = getItem(position)
            when (holder) {
                is RouteVH -> bindRoute(holder.b, item)
                is TextVH -> bindText(holder.b, item)
            }
        }

        private fun bindText(b: ItemChatMessageBinding, item: ChatItem) {
            val tv = b.tvText
            val ctx = tv.context
            val lp = tv.layoutParams as FrameLayout.LayoutParams
            tv.maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.82f).toInt()
            when (item.kind) {
                ChatItem.Kind.USER -> {
                    tv.text = item.text
                    lp.gravity = Gravity.END
                    tv.setBackgroundResource(R.drawable.bg_bubble_user)
                    tv.setTextColor(SkinManager.resolveColor(ctx, R.attr.loclabOnPrimary, R.color.white))
                    tv.textSize = 15f
                    tv.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                }
                ChatItem.Kind.ASSISTANT, ChatItem.Kind.ROUTE -> {
                    tv.text = formatMarkdown(item.text)
                    lp.gravity = Gravity.START
                    tv.setBackgroundResource(R.drawable.bg_bubble_ai)
                    tv.setTextColor(SkinManager.resolveColor(ctx, R.attr.loclabTextStrong, R.color.textStrong))
                    tv.textSize = 15f
                    tv.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                }
                ChatItem.Kind.TOOL, ChatItem.Kind.ERROR -> {
                    tv.text = item.text
                    lp.gravity = Gravity.START
                    tv.background = null
                    tv.setTextColor(
                        ContextCompat.getColor(ctx, if (item.kind == ChatItem.Kind.ERROR) R.color.errorText else R.color.textMuted)
                    )
                    tv.textSize = 12f
                    tv.setPadding(dp(ctx, 4), dp(ctx, 1), dp(ctx, 4), dp(ctx, 1))
                }
            }
            tv.layoutParams = lp
        }

        private fun bindRoute(b: ItemChatRouteBinding, item: ChatItem) {
            val plan = item.plan ?: return
            val ctx = b.root.context
            val mode = normalizeMode(plan.mode)
            b.ivRouteMode.setImageResource(
                when (mode) {
                    "bike" -> R.drawable.ic_bike
                    "walk" -> R.drawable.ic_pin
                    "fly" -> R.drawable.ic_flight
                    else -> R.drawable.ic_route
                }
            )
            b.tvRouteTitle.text = plan.name.ifBlank { "${plan.startName} → ${plan.endName}" }
            val modeLabel = getString(
                when (mode) {
                    "walk" -> R.string.ai_mode_walk
                    "bike" -> R.string.ai_mode_bike
                    "drive" -> R.string.ai_mode_drive
                    "fly" -> R.string.ai_mode_fly
                    else -> R.string.ai_mode_auto
                }
            )
            val dist = plan.roadKm?.let { getString(R.string.ai_route_road_km, fmtKm(it)) }
                ?: getString(R.string.ai_route_line_km, fmtKm(plan.distanceKm))
            val title = b.tvRouteTitle.text.toString()
            // 标题里已经有起终点就不再重复一行
            val ends = if (plan.startName.isNotBlank() && plan.endName.isNotBlank() &&
                !(title.contains(plan.startName) && title.contains(plan.endName))
            ) "${plan.startName} → ${plan.endName}\n" else ""
            b.tvRouteMeta.text = "$ends$modeLabel · $dist"
            b.tvSpeed.text = stat(String.format(Locale.US, "%.1f km/h", plan.speedKmh), getString(R.string.ai_route_speed))
            b.tvDuration.text = stat(plan.durationText.ifBlank { "—" }, getString(R.string.ai_route_duration))
            b.tvEta.text = stat(plan.eta.ifBlank { "—" }, getString(R.string.ai_route_eta))
            val note = listOfNotNull(plan.source.takeIf { it.isNotBlank() }, plan.note?.takeIf { it.isNotBlank() }).joinToString(" · ")
            b.tvRouteNote.text = note
            b.tvRouteNote.isVisible = note.isNotEmpty()

            val pending = item.state == ChatItem.PENDING
            b.btnRouteStart.isVisible = pending
            b.btnRouteReject.isVisible = pending
            b.btnRouteStart.isEnabled = !busy
            b.btnRouteReject.isEnabled = !busy
            b.card.alpha = if (item.state == ChatItem.REJECTED) 0.55f else 1f
            when (item.state) {
                ChatItem.STARTED -> {
                    b.tvRouteState.setText(R.string.ai_route_started)
                    b.tvRouteState.background.mutate().setTint(ContextCompat.getColor(ctx, R.color.successBg))
                    b.tvRouteState.setTextColor(ContextCompat.getColor(ctx, R.color.successText))
                }
                ChatItem.REJECTED -> {
                    b.tvRouteState.setText(R.string.ai_route_rejected)
                    b.tvRouteState.background.mutate().setTint(ContextCompat.getColor(ctx, R.color.surfaceMuted))
                    b.tvRouteState.setTextColor(ContextCompat.getColor(ctx, R.color.textMuted))
                }
                else -> {
                    b.tvRouteState.setText(R.string.ai_route_pending)
                    b.tvRouteState.background.mutate().setTint(ContextCompat.getColor(ctx, R.color.warningBg))
                    b.tvRouteState.setTextColor(ContextCompat.getColor(ctx, R.color.warningText))
                }
            }
            b.btnRouteStart.setOnClickListener { onStartRoute(item) }
            b.btnRouteReject.setOnClickListener { onRejectRoute(item) }
            b.btnRouteMap.setOnClickListener { onShowOnMap(item) }
            b.btnRouteEdit.setOnClickListener { onEditRoute(item) }
            b.card.setOnClickListener { onShowOnMap(item) }
        }

        /** 大号数值 + 小号标签，两行。 */
        private fun stat(value: String, label: String): CharSequence {
            val sb = SpannableStringBuilder(value)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append('\n')
            val s = sb.length
            sb.append(label)
            sb.setSpan(RelativeSizeSpan(0.78f), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return sb
        }
    }

    // ---------------- 对话列表 ----------------

    private inner class ConversationAdapter : ListAdapter<ConversationMeta, ConversationAdapter.VH>(CONV_DIFF) {
        var current: String = ""

        inner class VH(val b: ItemConversationBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemConversationBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = getItem(position)
            val title = c.title.ifBlank { getString(R.string.ai_untitled) }
            holder.b.tvConvTitle.text = title
            val now = System.currentTimeMillis()
            holder.b.tvConvTime.text = if (now - c.updatedAt < DateUtils.MINUTE_IN_MILLIS) {
                getString(R.string.ai_just_now)
            } else {
                DateUtils.getRelativeTimeSpanString(c.updatedAt, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
            }
            holder.b.root.isActivated = c.id == current
            holder.b.root.setOnClickListener {
                AiChatSession.switchTo(c.id)
                binding.drawer.closeDrawer(GravityCompat.END)
            }
            holder.b.btnConvDelete.setOnClickListener {
                AlertDialog.Builder(this@AiChatActivity)
                    .setTitle(R.string.ai_delete_chat)
                    .setMessage(getString(R.string.ai_delete_chat_confirm, title))
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.ai_delete) { _, _ -> AiChatSession.delete(c.id) }
                    .show()
            }
        }
    }

    companion object {
        private val CHAT_DIFF = object : DiffUtil.ItemCallback<ChatItem>() {
            override fun areItemsTheSame(a: ChatItem, b: ChatItem) = a.id == b.id
            override fun areContentsTheSame(a: ChatItem, b: ChatItem) = a == b
        }
        private val CONV_DIFF = object : DiffUtil.ItemCallback<ConversationMeta>() {
            override fun areItemsTheSame(a: ConversationMeta, b: ConversationMeta) = a.id == b.id
            override fun areContentsTheSame(a: ConversationMeta, b: ConversationMeta) = a == b
        }

        private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

        private fun fmtKm(km: Double) = String.format(Locale.US, if (km >= 100) "%.0f" else "%.1f", km)

        /** RoutePlan.mode 是模型原样给的参数，统一成 walk / bike / drive。 */
        private const val PAYLOAD_BUSY = "busy"

        fun normalizeMode(raw: String?): String? = when (raw?.lowercase(Locale.ROOT)) {
            null, "" -> null
            "walk", "foot", "run", "walking", "running" -> "walk"
            "bike", "cycle", "bicycle", "cycling" -> "bike"
            "fly", "flight", "plane", "air" -> "fly"
            else -> "drive"
        }

        /** 很轻的 markdown：**粗体**、`代码`、# 标题、- 列表。模型回复常带这些符号，直接显示很乱。 */
        fun formatMarkdown(src: String): CharSequence {
            val out = SpannableStringBuilder()
            src.lines().forEachIndexed { i, rawLine ->
                if (i > 0) out.append('\n')
                var line = rawLine
                var heading = false
                val h = Regex("^\\s{0,3}#{1,6}\\s+").find(line)
                if (h != null) { line = line.substring(h.range.last + 1); heading = true }
                val li = Regex("^(\\s*)[-*]\\s+").find(line)
                if (li != null) line = li.groupValues[1] + "• " + line.substring(li.range.last + 1)
                val start = out.length
                appendInline(out, line)
                if (heading) out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return out
        }

        private fun appendInline(out: SpannableStringBuilder, line: String) {
            var i = 0
            while (i < line.length) {
                if (line.startsWith("**", i)) {
                    val end = line.indexOf("**", i + 2)
                    if (end > i + 2) {
                        val s = out.length
                        out.append(line, i + 2, end)
                        out.setSpan(StyleSpan(Typeface.BOLD), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 2
                        continue
                    }
                }
                if (line[i] == '`') {
                    val end = line.indexOf('`', i + 1)
                    if (end > i + 1) {
                        val s = out.length
                        out.append(line, i + 1, end)
                        out.setSpan(TypefaceSpan("monospace"), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                        continue
                    }
                }
                out.append(line[i])
                i++
            }
        }
    }
}
