package com.loclab.freelocation.ui.map

import android.view.MotionEvent
import android.annotation.SuppressLint
import com.loclab.freelocation.ui.dialogs.DialogField
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Intent
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.view.WindowInsetsControllerCompat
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
    private var userTouchedMap = false
    private var appliedSkin: String = ""
    private var currentLat = 37.421998
    private var currentLng = -122.084
    private var currentAddress = ""
    private var suppressMapEvents = false
    private var geocodeJob: Job? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        MapTileSources.ensureInitialized(this)
        binding = ActivityMapPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)

        val customTitle = intent.getStringExtra(EXTRA_TITLE)
        if (!customTitle.isNullOrBlank()) binding.tvPickTitle.text = customTitle
        binding.btnBack.setOnClickListener { finish() }
        applyEdgeToEdge()

        val initLat = intent.getDoubleExtra(EXTRA_LAT, Double.NaN)
        val initLng = intent.getDoubleExtra(EXTRA_LNG, Double.NaN)
        if (CoordinateParser.isValid(initLat, initLng)) {
            currentLat = initLat
            currentLng = initLng
        }

        MapTileSources.configureMap(this, binding.mapViewPicker, currentLat, currentLng)
        binding.mapViewPicker.controller.setCenter(MapTileSources.wgs84ToMapGeoPoint(this, currentLat, currentLng))
        updateCoordsText()
        scheduleReverseGeocode()

        // 只有手指碰过地图才跟着更新坐标；布局变化、跳转动画引起的滚动会带来约 1 米的取整误差
        binding.mapViewPicker.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) userTouchedMap = true
            false
        }
        binding.mapViewPicker.addMapListener(object : MapListener {
            override fun onScroll(event: ScrollEvent?): Boolean {
                if (suppressMapEvents || !userTouchedMap) return true
                val (wLat, wLng) = MapTileSources.mapGeoPointToWgs84(this@MapPickerActivity, binding.mapViewPicker.mapCenter)
                currentLat = wLat
                currentLng = wLng
                updateCoordsText()
                scheduleReverseGeocode()
                return true
            }
            override fun onZoom(event: ZoomEvent?): Boolean = true
        })

        binding.etSearchMap.setOnEditorActionListener { _, actionId, event ->
            // 实体键盘和部分输入法只发回车，不带 IME_ACTION_SEARCH
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) {
                performSearch()
                true
            } else false
        }
        binding.btnManualCoords.setOnClickListener { showManualInputDialog() }
        binding.btnMapLayer.setOnClickListener { showMapLayerDialog() }

        binding.btnConfirmPick.setOnClickListener {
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

    /** 地图画到状态栏下面；底部面板避开导航栏，键盘弹出时跟着上移。 */
    private fun applyEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val panelBottom = binding.pickerPanel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.pickerRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(left = bars.left, right = bars.right)
            binding.pickerHeader.updatePadding(top = bars.top)
            binding.pickerPanel.updatePadding(bottom = panelBottom + maxOf(bars.bottom, ime.bottom))
            insets
        }
        // 地图只占面板上方，中心针才会落在看得见的区域中间
        binding.pickerPanel.addOnLayoutChangeListener { panel, _, _, _, _, _, _, _, _ ->
            val margin = (panel.height - PANEL_OVERLAP_DP * resources.displayMetrics.density).toInt()
            val lp = binding.mapArea.layoutParams as ViewGroup.MarginLayoutParams
            if (lp.bottomMargin != margin) binding.mapArea.post {
                suppressMapEvents = true
                userTouchedMap = false
                binding.mapArea.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = margin }
                binding.mapViewPicker.post {
                    binding.mapViewPicker.controller.setCenter(MapTileSources.wgs84ToMapGeoPoint(this, currentLat, currentLng))
                    binding.mapViewPicker.post { suppressMapEvents = false }
                }
            }
        }
    }

    private fun performSearch() {
        val q = binding.etSearchMap.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return
        WindowInsetsControllerCompat(window, binding.etSearchMap).hide(WindowInsetsCompat.Type.ime())
        binding.etSearchMap.clearFocus()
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
        val field = DialogField(
            this, getString(R.string.hint_lat_lng),
            String.format(Locale.US, "%.6f,%.6f", currentLat, currentLng)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_manual_input)
            .setView(field.view)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val parsed = CoordinateParser.parse(field.input.text?.toString().orEmpty())
                if (parsed != null) moveMapTo(parsed.latitude, parsed.longitude)
                else Toast.makeText(this, R.string.msg_invalid_coords, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showMapLayerDialog() {
        MapPicking.showLayerDialog(this) {
            val savedZoom = binding.mapViewPicker.zoomLevelDouble
            suppressMapEvents = true
            MapTileSources.configureMap(this, binding.mapViewPicker, currentLat, currentLng)
            binding.mapViewPicker.controller.setZoom(savedZoom)
            binding.mapViewPicker.controller.setCenter(MapTileSources.wgs84ToMapGeoPoint(this, currentLat, currentLng))
            binding.mapViewPicker.post { suppressMapEvents = false }
        }
    }

    private fun moveMapTo(lat: Double, lng: Double) {
        val prevKey = MapTileSources.resolveEffectiveMapKey(this, currentLat, currentLng)
        val nextKey = MapTileSources.resolveEffectiveMapKey(this, lat, lng)
        userTouchedMap = false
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
        // 地图动了，旧地址作废，免得立刻确认时存成上一个地点的名字
        currentAddress = ""
        binding.tvPickedAddress.setText(R.string.pick_locating_address)
        val lat = currentLat
        val lng = currentLng
        geocodeJob = lifecycleScope.launch {
            delay(500L)
            val address = MapPicking.addressOf(this@MapPickerActivity, lat, lng)
            if (isDestroyed) return@launch
            currentAddress = address
            binding.tvPickedAddress.text = currentAddress.ifBlank { getString(R.string.pick_no_address) }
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
        MapTileSources.resumeMap(binding.mapViewPicker)
    }

    override fun onPause() {
        MapTileSources.pauseMap(binding.mapViewPicker)
        super.onPause()
    }

    override fun onDestroy() {
        geocodeJob?.cancel()
        binding.mapViewPicker.onDetach()
        super.onDestroy()
    }

    companion object {
        private const val PANEL_OVERLAP_DP = 28
        const val EXTRA_TITLE = "title"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LNG = "lng"
        const val EXTRA_NAME = "name"
        const val EXTRA_ADDRESS = "address"
    }
}
