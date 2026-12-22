package com.loclab.freelocation.ui.map

import android.content.Intent
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.databinding.ActivityMapPickerBinding
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.MapTileSources
import com.loclab.freelocation.util.GeocoderService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import java.util.Locale

class MapPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMapPickerBinding
    private var appliedSkin: String = ""
    private var currentLat = 37.421998
    private var currentLng = -122.084
    private var currentAddress = ""
    private var suppressMapEvents = false
    private var geocodeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        MapTileSources.ensureInitialized(this)
        binding = ActivityMapPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)

        val customTitle = intent.getStringExtra(EXTRA_TITLE)
        if (!customTitle.isNullOrBlank()) binding.toolbar.title = customTitle
        binding.toolbar.setNavigationOnClickListener { finish() }
        SkinManager.styleToolbar(binding.toolbar)

        val initLat = intent.getDoubleExtra(EXTRA_LAT, Double.NaN)
        val initLng = intent.getDoubleExtra(EXTRA_LNG, Double.NaN)
        if (CoordinateParser.isValid(initLat, initLng)) {
            currentLat = initLat
            currentLng = initLng
        }

        MapTileSources.configureMap(this, binding.mapViewPicker, currentLat, currentLng)
        binding.mapViewPicker.controller.setCenter(MapTileSources.wgs84ToMapGeoPoint(this, currentLat, currentLng))
        updateCoordsText()

        binding.mapViewPicker.addMapListener(object : MapListener {
            override fun onScroll(event: ScrollEvent?): Boolean {
                if (suppressMapEvents) return true
                val (wLat, wLng) = MapTileSources.mapGeoPointToWgs84(this@MapPickerActivity, binding.mapViewPicker.mapCenter)
                currentLat = wLat
                currentLng = wLng
                updateCoordsText()
                scheduleReverseGeocode()
                return true
            }
            override fun onZoom(event: ZoomEvent?): Boolean = true
        })

        binding.btnSearchMap.setOnClickListener { performSearch() }
        binding.etSearchMap.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else false
        }
        binding.btnManualCoords.setOnClickListener { showManualInputDialog() }
        binding.btnMapLayer.setOnClickListener { showMapLayerDialog() }

        binding.fabConfirmPick.setOnClickListener {
            val out = Intent().apply {
                putExtra(EXTRA_LAT, currentLat)
                putExtra(EXTRA_LNG, currentLng)
                putExtra(EXTRA_ADDRESS, currentAddress)
                putExtra(EXTRA_NAME, currentAddress.ifBlank { formatCoords(currentLat, currentLng) })
            }
            setResult(RESULT_OK, out)
            finish()
        }
    }

    private fun performSearch() {
        val q = binding.etSearchMap.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return
        CoordinateParser.parse(q)?.let {
            moveMapTo(it.latitude, it.longitude)
            return
        }
        lifecycleScope.launch {
            val found = GeocoderService.forwardGeocode(this@MapPickerActivity, q)
            if (found != null) moveMapTo(found.first, found.second)
            else Toast.makeText(this@MapPickerActivity, R.string.msg_import_parse_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showManualInputDialog() {
        val et = EditText(this).apply {
            hint = "lat,lng"
            setText(String.format(Locale.US, "%.6f,%.6f", currentLat, currentLng))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_manual_input)
            .setView(et)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val parsed = CoordinateParser.parse(et.text?.toString().orEmpty())
                if (parsed != null) moveMapTo(parsed.latitude, parsed.longitude)
                else Toast.makeText(this, R.string.msg_invalid_coords, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showMapLayerDialog() {
        val entries = resources.getStringArray(R.array.map_entries)
        val values = resources.getStringArray(R.array.map_values)
        val prefs = LocLabApp.from(this).prefs
        val currentIdx = values.indexOf(prefs.defaultMapSetting).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.action_map_layer)
            .setSingleChoiceItems(entries, currentIdx) { dialog, which ->
                val nextKey = values.getOrNull(which) ?: return@setSingleChoiceItems
                val savedLat = currentLat
                val savedLng = currentLng
                val savedZoom = binding.mapViewPicker.zoomLevelDouble
                suppressMapEvents = true
                prefs.defaultMap = nextKey
                MapTileSources.configureMap(this, binding.mapViewPicker, savedLat, savedLng)
                binding.mapViewPicker.controller.setZoom(savedZoom)
                binding.mapViewPicker.controller.setCenter(
                    MapTileSources.wgs84ToMapGeoPoint(this, savedLat, savedLng)
                )
                currentLat = savedLat
                currentLng = savedLng
                updateCoordsText()
                binding.mapViewPicker.post { suppressMapEvents = false }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun moveMapTo(lat: Double, lng: Double) {
        val prevKey = MapTileSources.resolveEffectiveMapKey(this, currentLat, currentLng)
        val nextKey = MapTileSources.resolveEffectiveMapKey(this, lat, lng)
        currentLat = lat
        currentLng = lng
        if (nextKey != prevKey) {
            suppressMapEvents = true
            val savedZoom = binding.mapViewPicker.zoomLevelDouble
            MapTileSources.configureMap(this, binding.mapViewPicker, lat, lng)
            binding.mapViewPicker.controller.setZoom(savedZoom)
            binding.mapViewPicker.controller.setCenter(MapTileSources.wgs84ToMapGeoPoint(this, lat, lng))
            binding.mapViewPicker.post { suppressMapEvents = false }
        } else {
            binding.mapViewPicker.controller.animateTo(MapTileSources.wgs84ToMapGeoPoint(this, lat, lng))
        }
        updateCoordsText()
        scheduleReverseGeocode()
    }

    private fun updateCoordsText() {
        binding.tvPickedCoords.text = formatCoords(currentLat, currentLng)
    }

    private fun scheduleReverseGeocode() {
        geocodeJob?.cancel()
        val lat = currentLat
        val lng = currentLng
        geocodeJob = lifecycleScope.launch {
            delay(500L)
            val res = GeocoderService.reverseGeocode(this@MapPickerActivity, lat, lng)
            if (res != null && !isDestroyed) {
                currentAddress = res.first
                binding.tvPickedAddress.text = res.first
            }
        }
    }

    private fun formatCoords(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.6f, %.6f", lat, lng)

    override fun onResume() {
        super.onResume()
        if (LocLabApp.from(this).prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        binding.mapViewPicker.onResume()
    }

    override fun onPause() {
        binding.mapViewPicker.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        geocodeJob?.cancel()
        binding.mapViewPicker.onDetach()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LNG = "lng"
        const val EXTRA_NAME = "name"
        const val EXTRA_ADDRESS = "address"
    }
}
