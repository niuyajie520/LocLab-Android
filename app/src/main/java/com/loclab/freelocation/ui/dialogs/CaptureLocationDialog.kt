package com.loclab.freelocation.ui.dialogs

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.util.GeocoderService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Locale

object CaptureLocationDialog {

    @SuppressLint("MissingPermission")
    fun show(
        context: Context,
        scope: CoroutineScope,
        onCaptured: (MockLocationItem) -> Unit
    ) {
        val sources = arrayOf(
            context.getString(R.string.capture_source_auto),
            context.getString(R.string.capture_source_gps),
            context.getString(R.string.capture_source_network)
        )
        var picked = 0
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.dialog_capture_title)
            .setSingleChoiceItems(sources, 0) { _, which -> picked = which }
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dialog_capture_start) { _, _ ->
                captureNow(context, scope, picked, onCaptured)
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun captureNow(
        context: Context,
        scope: CoroutineScope,
        sourceIndex: Int,
        onCaptured: (MockLocationItem) -> Unit
    ) {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: run {
            Toast.makeText(context, R.string.dialog_capture_failed, Toast.LENGTH_SHORT).show()
            return
        }

        val providers = when (sourceIndex) {
            1 -> listOf(LocationManager.GPS_PROVIDER)
            2 -> listOf(LocationManager.NETWORK_PROVIDER)
            else -> listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        }

        var best: Location? = null
        for (p in providers) {
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || l.time > best!!.time) best = l
        }
        if (best != null) {
            deliver(context, scope, best!!, onCaptured)
            return
        }

        Toast.makeText(context, R.string.dialog_capture_reading, Toast.LENGTH_SHORT).show()
        val handler = Handler(Looper.getMainLooper())
        var done = false
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (done) return
                done = true
                runCatching { lm.removeUpdates(this) }
                deliver(context, scope, location, onCaptured)
            }
        }
        var requested = false
        for (p in providers) {
            if (runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) {
                runCatching {
                    lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
                    requested = true
                }
            }
        }
        if (!requested) {
            Toast.makeText(context, R.string.dialog_capture_failed, Toast.LENGTH_SHORT).show()
            return
        }
        handler.postDelayed({
            if (!done) {
                done = true
                runCatching { lm.removeUpdates(listener) }
                Toast.makeText(context, R.string.dialog_capture_failed, Toast.LENGTH_SHORT).show()
            }
        }, 8000L)
    }

    private fun deliver(
        context: Context,
        scope: CoroutineScope,
        loc: Location,
        onCaptured: (MockLocationItem) -> Unit
    ) {
        val fallbackName = String.format(Locale.US, "%.6f, %.6f", loc.latitude, loc.longitude)
        val item = MockLocationItem(
            name = fallbackName,
            address = fallbackName,
            latitude = loc.latitude,
            longitude = loc.longitude,
            altitude = loc.altitude,
            accuracy = loc.accuracy.takeIf { it > 0f } ?: 1.2f
        )
        scope.launch {
            val geo = GeocoderService.reverseGeocode(context, loc.latitude, loc.longitude)
            val finalItem = if (geo != null) {
                item.copy(
                    name = geo.first.ifBlank { fallbackName },
                    address = geo.first,
                    city = geo.second,
                    country = geo.third
                )
            } else {
                item
            }
            onCaptured(finalItem)
        }
    }
}
