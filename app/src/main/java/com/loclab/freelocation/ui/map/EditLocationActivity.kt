package com.loclab.freelocation.ui.map

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.databinding.ActivityEditLocationBinding
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.OsmHelper
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import java.util.Locale

class EditLocationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEditLocationBinding
    private lateinit var app: LocLabApp
    private var appliedSkin: String = ""
    private var editingItem: MockLocationItem? = null
    private var marker: Marker? = null
    private var lastMapKey: String? = null
    private var suppressTextWatch = false
    private var syncMapJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        app = LocLabApp.from(this)
        OsmHelper.ensureInitialized(this)
        binding = ActivityEditLocationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)

        binding.toolbar.setNavigationOnClickListener { finish() }
        SkinManager.styleToolbar(binding.toolbar)
        lastMapKey = OsmHelper.resolveEffectiveMapKey(this)
        OsmHelper.configureMap(this, binding.mapViewEdit)

        val id = intent.getLongExtra(EXTRA_LOCATION_ID, -1L)
        lifecycleScope.launch {
            val item = withContext(AppDispatchers.io) { app.db.getLocationById(id) } ?: run {
                finish()
                return@launch
            }
            editingItem = item
            suppressTextWatch = true
            binding.etName.setText(item.name)
            binding.etAddress.setText(item.address)
            binding.etLatitude.setText(String.format(Locale.US, "%.6f", item.latitude))
            binding.etLongitude.setText(String.format(Locale.US, "%.6f", item.longitude))
            binding.etAltitude.setText(String.format(Locale.US, "%.1f", item.altitude))
            suppressTextWatch = false

            val gp = OsmHelper.wgs84ToMapGeoPoint(this@EditLocationActivity, item.latitude, item.longitude)
            val desiredKey = OsmHelper.resolveEffectiveMapKey(this@EditLocationActivity, item.latitude, item.longitude)
            if (desiredKey != lastMapKey) {
                lastMapKey = desiredKey
                OsmHelper.configureMap(this@EditLocationActivity, binding.mapViewEdit, item.latitude, item.longitude)
            }
            binding.mapViewEdit.controller.setCenter(gp)
            setMarker(gp)
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressTextWatch) return
                syncMapJob?.cancel()
                syncMapJob = lifecycleScope.launch {
                    delay(350L)
                    val lat = binding.etLatitude.text?.toString()?.toDoubleOrNull() ?: return@launch
                    val lng = binding.etLongitude.text?.toString()?.toDoubleOrNull() ?: return@launch
                    if (CoordinateParser.isValid(lat, lng)) {
                        val gp = OsmHelper.wgs84ToMapGeoPoint(this@EditLocationActivity, lat, lng)
                        binding.mapViewEdit.controller.animateTo(gp)
                        setMarker(gp)
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        }
        binding.etLatitude.addTextChangedListener(watcher)
        binding.etLongitude.addTextChangedListener(watcher)

        binding.mapViewEdit.overlays.add(0, MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                val (wLat, wLng) = OsmHelper.mapGeoPointToWgs84(this@EditLocationActivity, p)
                suppressTextWatch = true
                binding.etLatitude.setText(String.format(Locale.US, "%.6f", wLat))
                binding.etLongitude.setText(String.format(Locale.US, "%.6f", wLng))
                suppressTextWatch = false
                setMarker(p)
                return true
            }
            override fun longPressHelper(p: GeoPoint): Boolean = false
        }))

        binding.fabSave.setOnClickListener { saveChanges() }
    }

    private fun setMarker(gp: GeoPoint) {
        val m = marker ?: Marker(binding.mapViewEdit).also {
            it.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            ContextCompat.getDrawable(this, R.drawable.ic_pin)?.mutate()?.let { d ->
                d.setTint(SkinManager.resolveColor(this, R.attr.loclabPrimary, R.color.colorPrimary))
                it.icon = d
            }
            binding.mapViewEdit.overlays.add(it)
            marker = it
        }
        m.position = gp
        binding.mapViewEdit.invalidate()
    }

    private fun saveChanges() {
        val orig = editingItem ?: return
        val lat = binding.etLatitude.text?.toString()?.toDoubleOrNull()
        val lng = binding.etLongitude.text?.toString()?.toDoubleOrNull()
        val alt = binding.etAltitude.text?.toString()?.toDoubleOrNull() ?: 0.0
        if (lat == null || lng == null || !CoordinateParser.isValid(lat, lng)) {
            Toast.makeText(this, R.string.msg_invalid_coords, Toast.LENGTH_SHORT).show()
            return
        }
        val name = binding.etName.text?.toString()?.trim().orEmpty()
            .ifBlank { String.format(Locale.US, "%.6f, %.6f", lat, lng) }
        val addr = binding.etAddress.text?.toString()?.trim().orEmpty()
        lifecycleScope.launch {
            withContext(AppDispatchers.io) {
                app.db.updateLocation(orig.copy(name = name, address = addr, latitude = lat, longitude = lng, altitude = alt))
            }
            Toast.makeText(this@EditLocationActivity, R.string.msg_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        binding.mapViewEdit.onResume()
    }

    override fun onPause() {
        binding.mapViewEdit.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        syncMapJob?.cancel()
        marker = null
        binding.mapViewEdit.onDetach()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_LOCATION_ID = "location_id"
    }
}
