package com.loclab.freelocation.ui.home

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.content.res.AppCompatResources
import com.loclab.freelocation.R
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.MapTileSources
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker

/**
 * 「定位」页卡片顶部的小地图：只显示目标点，不接收手势（点按由上层透明 View 处理）。
 * MapView 在首帧之后才创建，冷启动时间不受影响。
 */
internal class MapPreview(private val host: FrameLayout) {

    private var map: MapView? = null
    private var marker: Marker? = null
    private var target: Pair<Double, Double>? = null
    private var resumed = false

    fun attach() {
        host.post { if (map == null && host.isAttachedToWindow) create() }
    }

    private fun create() {
        val ctx = host.context
        MapTileSources.ensureInitialized(ctx)
        val m = MapView(ctx).apply {
            setMultiTouchControls(false)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            isClickable = false
            isFocusable = false
            isTilesScaledToDpi = true
        }
        // 放在透明点按层的下面
        host.addView(m, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        map = m
        if (resumed) m.onResume()
        render()
    }

    fun show(lat: Double?, lng: Double?) {
        target = if (lat != null && lng != null) lat to lng else null
        render()
    }

    private fun render() {
        val m = map ?: return
        val ctx = host.context
        val t = target
        if (t == null) {
            marker?.let { m.overlays.remove(it) }
            marker = null
            MapTileSources.configureMap(ctx, m)
            m.controller.setZoom(2.5)
            m.controller.setCenter(org.osmdroid.util.GeoPoint(20.0, 0.0))
            m.invalidate()
            return
        }
        MapTileSources.configureMap(ctx, m, t.first, t.second)
        val gp = MapTileSources.wgs84ToMapGeoPoint(ctx, t.first, t.second)
        m.controller.setZoom(15.0)
        m.controller.setCenter(gp)
        val mk = marker ?: Marker(m).also { mk ->
            mk.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            mk.setInfoWindow(null)
            AppCompatResources.getDrawable(ctx, R.drawable.ic_pin)?.mutate()?.let { d ->
                d.setTint(SkinManager.resolveColor(ctx, R.attr.loclabPrimary, R.color.colorPrimary))
                mk.icon = d
            }
            m.overlays.add(mk)
            marker = mk
        }
        mk.position = gp
        m.invalidate()
    }

    fun onResume() {
        resumed = true
        map?.onResume()
    }

    fun onPause() {
        resumed = false
        map?.onPause()
    }

    fun onDestroyView() {
        map?.onDetach()
        map = null
        marker = null
    }
}
