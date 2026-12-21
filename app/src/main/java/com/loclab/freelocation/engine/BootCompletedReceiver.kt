package com.loclab.freelocation.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = LocLabApp.from(context)
        if (!app.prefs.bootAutoRestore) return
        val kind = app.prefs.lastActiveKind ?: return

        val pending = goAsync()
        AppDispatchers.appScope.launch {
            try {
                // Clamp wait safely inside broadcast budget; full restoration runs via foreground service.
                val delayMs = app.prefs.sysReadyTimeMs.coerceIn(0L, 5000L)
                if (delayMs > 0L) delay(delayMs)
                when (kind) {
                    "single" -> {
                        val lat = app.prefs.lastActiveLat?.toDoubleOrNull() ?: return@launch
                        val lng = app.prefs.lastActiveLng?.toDoubleOrNull() ?: return@launch
                        val alt = app.prefs.lastActiveAlt?.toDoubleOrNull() ?: 0.0
                        val name = app.prefs.lastActiveName.orEmpty()
                        if (CoordinateParser.isValid(lat, lng)) {
                            app.controller.startSingleLocation(
                                MockLocationItem(name = name, latitude = lat, longitude = lng, altitude = alt)
                            )
                        }
                    }
                    "route" -> {
                        val routeId = app.prefs.lastActiveRouteId
                        val route = app.db.getRouteById(routeId) ?: return@launch
                        app.controller.startRoute(route)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
