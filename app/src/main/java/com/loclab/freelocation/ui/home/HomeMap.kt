package com.loclab.freelocation.ui.home

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.drawable.BitmapDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.toBitmap
import com.loclab.freelocation.R
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.MapTileSources
import org.osmdroid.api.IGeoPoint
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker

/**
 * 首页铺满背景的地图：拖动、缩放只是浏览；单击或长按才选点（[onPick]，WGS-84）。
 * 同时显示两个针：当前目标，和刚在地图上点出来、还没保存的点（此时目标针变淡）。
 * MapView 在首帧之后才创建，冷启动时间不受影响。
 */
internal class HomeMap(
    private val host: FrameLayout,
    private val onPick: (Double, Double) -> Unit,
    private val onTargetPinClick: () -> Unit
) {
    private var map: MapView? = null
    private var targetPin: Marker? = null
    private var pickedPin: Marker? = null
    private var target: Pair<Double, Double>? = null
    private var picked: Pair<Double, Double>? = null
    /** 第一次拿到目标（哪怕是「没有」）之前先不显示地图，免得闪一下别处。 */
    private var ready = false
    private var resumed = false
    private var appliedSource: String? = null
    private var offsetY = 0
    /** 面板滑动时地图围绕它平移；手指碰过地图后作废，下次重新取。 */
    private var anchor: IGeoPoint? = null

    /** 重建后第一次显示时用的视野；为空就对准选中的点。 */
    var restoreCamera: DoubleArray? = null

    fun attach() {
        host.post { if (map == null && host.isAttachedToWindow) create() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun create() {
        val ctx = host.context
        MapTileSources.ensureInitialized(ctx)
        val m = MapView(ctx).apply {
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            contentDescription = ctx.getString(R.string.map_preview_desc)
            visibility = View.INVISIBLE
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) anchor = null
                false
            }
        }
        m.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean = pick(p)
            override fun longPressHelper(p: GeoPoint): Boolean = pick(p)
        }))
        host.addView(m, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        map = m
        m.setMapCenterOffset(0, offsetY)
        if (resumed) m.onResume()
        if (ready) firstShow()
    }

    private fun pick(p: GeoPoint): Boolean {
        val (lat, lng) = MapTileSources.mapGeoPointToWgs84(host.context, p)
        onPick(lat, lng)
        return true
    }

    private fun firstShow() {
        val m = map ?: return
        applySource()
        renderPins()
        val cam = restoreCamera
        restoreCamera = null
        if (cam != null) moveTo(cam[0] to cam[1], cam[2], animate = false, converted = true) else recenter(animate = false)
        m.visibility = View.VISIBLE
    }

    /** 只更新针，不移动画面。 */
    fun setPins(target: Pair<Double, Double>?, picked: Pair<Double, Double>?) {
        this.target = target
        this.picked = picked
        if (!ready) {
            ready = true
            if (map != null) firstShow()
            return
        }
        applySource()
        renderPins()
    }

    /** 回到当前选中的点；一个都没有时回到默认视野。 */
    fun recenter(animate: Boolean = true, minZoom: Double = TARGET_ZOOM) {
        val m = map ?: return
        val t = picked ?: target
        if (t == null) {
            // 地图还没布局时投影的中心是 (0,0)，得用刚设的那个，否则会停在大西洋
            anchor = MapTileSources.showDefaultRegion(host.context, m)
            return
        }
        moveTo(t, maxOf(m.zoomLevelDouble, minZoom), animate)
    }

    /** 平移到点出来的位置，缩放不变。 */
    fun panToPicked() {
        val m = map ?: return
        moveTo(picked ?: return, m.zoomLevelDouble, animate = true)
    }

    private fun moveTo(p: Pair<Double, Double>, zoom: Double, animate: Boolean, converted: Boolean = false) {
        val m = map ?: return
        val gp = if (converted) GeoPoint(p.first, p.second) else MapTileSources.wgs84ToMapGeoPoint(host.context, p.first, p.second)
        anchor = gp
        if (animate && m.isLaidOut && resumed) {
            m.controller.animateTo(gp, zoom, PAN_MS)
        } else {
            m.controller.setZoom(zoom)
            m.controller.setCenter(gp)
        }
    }

    /** 图层设置、深浅色变了才重新配置，避免每次选点都清空瓦片。 */
    fun applySource() {
        val m = map ?: return
        val ctx = host.context
        val at = picked ?: target
        val key = MapTileSources.resolveEffectiveMapKey(ctx, at?.first, at?.second)
        val night = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val source = "$key/$night"
        // 自定义图层的地址可能改了，总是重新配置
        if (source == appliedSource && key != "custom") return
        val changed = appliedSource != null && source != appliedSource
        appliedSource = source
        MapTileSources.configureMap(ctx, m, at?.first, at?.second)
        if (changed) {
            // 新图层的坐标系可能不同，针和画面都要重新换算
            renderPins()
            if (at != null) moveTo(at, m.zoomLevelDouble, animate = false)
        }
    }

    /** 面板盖住了地图下半部分：把地图中心移到看得见的区域中间，跟着面板一起动。 */
    fun setCenterOffset(y: Int) {
        if (y == offsetY) return
        offsetY = y
        val m = map ?: return
        val center = anchor ?: m.projection.currentCenter.let { GeoPoint(it.latitude, it.longitude) }.also { anchor = it }
        m.setMapCenterOffset(0, y)
        m.controller.setCenter(center)
        m.invalidate()
    }

    private fun renderPins() {
        val m = map ?: return
        targetPin = place(m, targetPin, target, if (picked == null) 1f else 0.45f, onTargetPinClick)
        pickedPin = place(m, pickedPin, picked, 1f) {}
        m.invalidate()
    }

    private fun place(m: MapView, old: Marker?, at: Pair<Double, Double>?, alpha: Float, onClick: () -> Unit): Marker? {
        if (at == null) {
            old?.let { m.overlays.remove(it) }
            return null
        }
        val pin = old ?: Marker(m).also { mk ->
            val ctx = host.context
            val size = (PIN_DP * ctx.resources.displayMetrics.density).toInt()
            AppCompatResources.getDrawable(ctx, R.drawable.ic_pin)?.mutate()?.let { d ->
                d.setTint(SkinManager.resolveColor(ctx, R.attr.loclabPrimary, R.color.colorPrimary))
                mk.icon = BitmapDrawable(ctx.resources, d.toBitmap(size, size))
            }
            // 图标 24 格里针尖在第 22 格
            mk.setAnchor(Marker.ANCHOR_CENTER, 22f / 24f)
            mk.setInfoWindow(null)
            mk.setOnMarkerClickListener { _, _ -> onClick(); true }
            m.overlays.add(mk)
        }
        pin.alpha = alpha
        pin.position = MapTileSources.wgs84ToMapGeoPoint(host.context, at.first, at.second)
        return pin
    }

    fun onResume() {
        resumed = true
        map?.let { MapTileSources.resumeMap(it) }
        if (ready) applySource()
    }

    fun onPause() {
        resumed = false
        map?.let { MapTileSources.pauseMap(it, anchor) }
    }

    /** 当前视野（地图自己的坐标系 + 缩放），界面被系统回收重建时用来恢复。 */
    fun camera(): DoubleArray? {
        val m = map?.takeIf { it.isLaidOut && ready } ?: return restoreCamera
        val c = anchor ?: m.projection.currentCenter.let { GeoPoint(it.latitude, it.longitude) }
        return doubleArrayOf(c.latitude, c.longitude, m.zoomLevelDouble)
    }

    fun onDestroyView() {
        map?.onDetach()
        map = null
        targetPin = null
        pickedPin = null
    }

    private companion object {
        const val TARGET_ZOOM = 15.0
        const val PIN_DP = 40
        const val PAN_MS = 350L
    }
}
