package com.loclab.freelocation.ui.route

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.databinding.ActivityEditRouteBinding
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.ui.map.MapPickerActivity
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.MapTileSources
import com.loclab.freelocation.util.OsrmRouteHelper
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.BoundingBox
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.util.Locale

class EditRouteActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEditRouteBinding
    private lateinit var app: LocLabApp
    private var appliedSkin: String = ""
    private var editing: MockRouteItem? = null
    private val waypoints = mutableListOf<RoutePoint>()
    private var polyline: Polyline? = null
    private val markers = mutableListOf<Marker>()

    private val addWpLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val lat = data.getDoubleExtra(MapPickerActivity.EXTRA_LAT, Double.NaN)
            val lng = data.getDoubleExtra(MapPickerActivity.EXTRA_LNG, Double.NaN)
            if (CoordinateParser.isValid(lat, lng)) {
                val insertAt = if (waypoints.size >= 2) waypoints.lastIndex else waypoints.size
                waypoints.add(insertAt, RoutePoint(lat, lng))
                renderRoute()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        app = LocLabApp.from(this)
        MapTileSources.ensureInitialized(this)
        binding = ActivityEditRouteBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)
        binding.toolbar.setNavigationOnClickListener { finish() }
        SkinManager.styleToolbar(binding.toolbar)

        MapTileSources.configureMap(this, binding.mapViewRoute)

        val routeId = intent.getLongExtra(EXTRA_ROUTE_ID, -1L)
        lifecycleScope.launch {
            val route = app.repo.route(routeId)
            if (route == null) {
                finish()
                return@launch
            }
            editing = route
            waypoints.clear()
            waypoints.addAll(route.allPoints())
            binding.etRouteName.setText(route.name)
            binding.etSpeed.setText(String.format(Locale.US, "%.1f", route.speedMps))
            val first = waypoints.firstOrNull()
            if (first != null) {
                MapTileSources.configureMap(this@EditRouteActivity, binding.mapViewRoute, first.latitude, first.longitude)
            }
            renderRoute()
        }

        binding.btnAddWaypoint.setOnClickListener {
            val last = waypoints.lastOrNull()
            val intent = Intent(this, MapPickerActivity::class.java).apply {
                putExtra(MapPickerActivity.EXTRA_TITLE, getString(R.string.action_add_waypoint))
                if (last != null) {
                    putExtra(MapPickerActivity.EXTRA_LAT, last.latitude)
                    putExtra(MapPickerActivity.EXTRA_LNG, last.longitude)
                }
            }
            addWpLauncher.launch(intent)
        }

        binding.btnSnapRoad.setOnClickListener {
            if (waypoints.size < 2) return@setOnClickListener
            val speed = binding.etSpeed.text?.toString()?.toFloatOrNull()?.coerceIn(0.5f, 100f)
                ?: editing?.speedMps ?: 5.0f
            binding.btnSnapRoad.isEnabled = false
            Toast.makeText(this, R.string.msg_snapping_road, Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                try {
                    val res = withContext(AppDispatchers.io) {
                        OsrmRouteHelper.snapToRoads(waypoints.toList(), speed)
                    }
                    res.onSuccess { snapped ->
                        waypoints.clear()
                        waypoints.addAll(snapped)
                        renderRoute()
                        Toast.makeText(
                            this@EditRouteActivity,
                            getString(R.string.msg_snap_road_ok, snapped.size),
                            Toast.LENGTH_SHORT
                        ).show()
                    }.onFailure {
                        Toast.makeText(
                            this@EditRouteActivity,
                            R.string.msg_snap_road_fail,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } finally {
                    binding.btnSnapRoad.isEnabled = true
                }
            }
        }

        binding.btnClearWaypoints.setOnClickListener {
            if (waypoints.size > 2) {
                val start = waypoints.first()
                val end = waypoints.last()
                waypoints.clear()
                waypoints.add(start)
                waypoints.add(end)
                renderRoute()
            }
        }

        binding.fabSaveRoute.setOnClickListener { save() }
    }

    private fun renderRoute() {
        binding.tvWaypointsCount.text = getString(R.string.route_waypoints_fmt, waypoints.size)
        val map = binding.mapViewRoute
        polyline?.let { map.overlays.remove(it) }
        markers.forEach { map.overlays.remove(it) }
        markers.clear()

        if (waypoints.isEmpty()) return
        val geoPoints = waypoints.map { MapTileSources.wgs84ToMapGeoPoint(this, it.latitude, it.longitude) }
        val line = Polyline(map).apply {
            setPoints(geoPoints)
            outlinePaint.color = SkinManager.resolveColor(this@EditRouteActivity, R.attr.loclabPrimary, R.color.colorPrimary)
            outlinePaint.strokeWidth = 7f
        }
        map.overlays.add(line)
        polyline = line

        val pinDrawable = ContextCompat.getDrawable(this, R.drawable.ic_pin)?.mutate()?.apply {
            setTint(SkinManager.resolveColor(this@EditRouteActivity, R.attr.loclabPrimary, R.color.colorPrimary))
        }
        geoPoints.forEachIndexed { idx, gp ->
            val m = Marker(map).apply {
                position = gp
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = when (idx) {
                    0 -> getString(R.string.label_start_point)
                    geoPoints.lastIndex -> getString(R.string.label_end_point)
                    else -> "#$idx"
                }
                if (pinDrawable != null) icon = pinDrawable
            }
            map.overlays.add(m)
            markers += m
        }

        if (geoPoints.size >= 2) {
            // 地图还没量出大小时缩放级别会算错（缩到整个东亚），等布局完成再定位
            val box = BoundingBox.fromGeoPoints(geoPoints).increaseByScale(1.35f)
            map.post { if (!isDestroyed) runCatching { map.zoomToBoundingBox(box, false) } }
        } else {
            map.controller.setCenter(geoPoints.first())
        }
        map.invalidate()
    }

    private fun save() {
        val orig = editing ?: return
        val name = binding.etRouteName.text?.toString()?.trim().orEmpty().ifBlank { orig.name }
        val speed = binding.etSpeed.text?.toString()?.toFloatOrNull()?.coerceIn(0.5f, 100f) ?: orig.speedMps
        val updated = orig.copy(
            name = name,
            speedMps = speed,
            startLat = waypoints.firstOrNull()?.latitude ?: orig.startLat,
            startLng = waypoints.firstOrNull()?.longitude ?: orig.startLng,
            endLat = waypoints.lastOrNull()?.latitude ?: orig.endLat,
            endLng = waypoints.lastOrNull()?.longitude ?: orig.endLng,
            waypoints = waypoints.toList()
        )
        lifecycleScope.launch {
            app.repo.updateRoute(updated)
            Toast.makeText(this@EditRouteActivity, R.string.msg_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        MapTileSources.resumeMap(binding.mapViewRoute)
    }

    override fun onPause() {
        MapTileSources.pauseMap(binding.mapViewRoute)
        super.onPause()
    }

    override fun onDestroy() {
        polyline = null
        markers.clear()
        binding.mapViewRoute.onDetach()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ROUTE_ID = "route_id"
    }
}
