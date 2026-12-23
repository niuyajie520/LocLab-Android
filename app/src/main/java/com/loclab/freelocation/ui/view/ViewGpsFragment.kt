package com.loclab.freelocation.ui.view

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.FragmentViewGpsBinding
import com.loclab.freelocation.ui.MainFabHandler
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.MapTileSources
import org.osmdroid.views.overlay.Marker
import java.util.Locale

class ViewGpsFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentViewGpsBinding? = null
    private val binding get() = _binding!!
    private var marker: Marker? = null
    private var lastMapKey: String? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        MapTileSources.ensureInitialized(requireContext())
        _binding = FragmentViewGpsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        lastMapKey = MapTileSources.resolveEffectiveMapKey(requireContext())
        MapTileSources.configureMap(requireContext(), binding.mapViewGps)
        MapTileSources.showDefaultRegion(requireContext(), binding.mapViewGps)
        refreshGps()
    }

    override fun onMainFabClick() {
        refreshGps()
    }

    @SuppressLint("MissingPermission")
    private fun refreshGps() {
        val ctx = context ?: return
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        var best: Location? = null
        if (lm != null) {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused", LocationManager.PASSIVE_PROVIDER)) {
                val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (best == null || loc.time > best!!.time) best = loc
            }
        }
        if (best != null) {
            render(best!!.latitude, best!!.longitude, best!!.altitude, best!!.accuracy, best!!.speed, best!!.bearing)
            return
        }
        val mock = LocLabApp.from(ctx).controller.snapshot.value.currentLocation
        if (mock != null) {
            render(mock.latitude, mock.longitude, mock.altitude, mock.accuracy, 0f, 0f)
        }
    }

    private fun render(lat: Double, lng: Double, alt: Double, acc: Float, speed: Float, bearing: Float) {
        val b = _binding ?: return
        b.tvLat.text = String.format(Locale.US, "%.6f", lat)
        b.tvLng.text = String.format(Locale.US, "%.6f", lng)
        b.tvAlt.text = String.format(Locale.US, "%.0f m", alt)
        b.tvAcc.text = String.format(Locale.US, "%.1f m", acc)
        b.tvSpeed.text = String.format(Locale.US, "%.1f m/s", speed)
        b.tvBearing.text = String.format(Locale.US, "%.0f°", bearing)

        val gp = MapTileSources.wgs84ToMapGeoPoint(requireContext(), lat, lng)
        val desiredKey = MapTileSources.resolveEffectiveMapKey(requireContext(), lat, lng)
        if (desiredKey != lastMapKey) {
            lastMapKey = desiredKey
            MapTileSources.configureMap(requireContext(), b.mapViewGps, lat, lng)
        }
        if (marker == null) b.mapViewGps.controller.setZoom(15.0)
        b.mapViewGps.controller.setCenter(gp)
        val m = marker ?: Marker(b.mapViewGps).also {
            it.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            ContextCompat.getDrawable(requireContext(), R.drawable.ic_pin)?.mutate()?.let { d ->
                d.setTint(SkinManager.resolveColor(requireContext(), R.attr.loclabPrimary, R.color.colorPrimary))
                it.icon = d
            }
            b.mapViewGps.overlays.add(it)
            marker = it
        }
        m.position = gp
        b.mapViewGps.invalidate()
    }

    override fun onResume() {
        super.onResume()
        _binding?.mapViewGps?.let { MapTileSources.resumeMap(it) }
    }

    override fun onPause() {
        _binding?.mapViewGps?.let { MapTileSources.pauseMap(it) }
        super.onPause()
    }

    override fun onDestroyView() {
        marker = null
        _binding?.mapViewGps?.onDetach()
        super.onDestroyView()
        _binding = null
    }
}
