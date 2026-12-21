package com.loclab.freelocation.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.parser.CoordinateParser

/**
 * Allows ADB or external apps to trigger mock location when `External API` is enabled in Settings.
 * Example:
 *   adb shell am broadcast -a com.loclab.freelocation.ACTION_MOCK_START --ed lat 31.2304 --ed lng 121.4737
 *   adb shell am broadcast -a com.loclab.freelocation.ACTION_MOCK_STOP
 */
class ExternalApiReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = LocLabApp.from(context)
        if (!app.prefs.externalApiEnabled) return

        when (intent.action) {
            ACTION_MOCK_START -> {
                val lat = intent.getDoubleExtra("lat", Double.NaN)
                val lng = intent.getDoubleExtra("lng", Double.NaN)
                val alt = intent.getDoubleExtra("alt", 0.0)
                val name = intent.getStringExtra("name") ?: "External API"
                if (CoordinateParser.isValid(lat, lng)) {
                    app.controller.startSingleLocation(
                        MockLocationItem(name = name, latitude = lat, longitude = lng, altitude = alt)
                    )
                }
            }
            ACTION_MOCK_STOP -> {
                app.controller.stopMock()
            }
        }
    }

    companion object {
        const val ACTION_MOCK_START = "com.loclab.freelocation.ACTION_MOCK_START"
        const val ACTION_MOCK_STOP = "com.loclab.freelocation.ACTION_MOCK_STOP"
    }
}
