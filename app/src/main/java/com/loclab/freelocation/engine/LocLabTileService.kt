package com.loclab.freelocation.engine

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LocLabTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val app = LocLabApp.from(this)
        val snap = app.controller.snapshot.value
        if (snap.isAnyMocking) {
            app.controller.stopMock()
            updateTileState(active = false, subtitleText = getString(R.string.tile_subtitle_off))
            return
        }

        val prefs = app.prefs
        val lastKind = prefs.lastActiveKind
        val lastRouteId = prefs.lastActiveRouteId
        val lastLat = prefs.lastActiveLat?.toDoubleOrNull()
        val lastLng = prefs.lastActiveLng?.toDoubleOrNull()
        val lastAlt = prefs.lastActiveAlt?.toDoubleOrNull() ?: 0.0
        val lastName = prefs.lastActiveName.orEmpty()

        if (lastKind != "route" && lastLat != null && lastLng != null && CoordinateParser.isValid(lastLat, lastLng)) {
            val item = MockLocationItem(
                name = lastName.ifBlank { "$lastLat, $lastLng" },
                latitude = lastLat,
                longitude = lastLng,
                altitude = lastAlt
            )
            app.controller.startSingleLocation(item)
            updateTileState(active = true, subtitleText = item.name)
            return
        }

        AppDispatchers.appScope.launch(AppDispatchers.io) {
            val route = if (lastKind == "route" && lastRouteId > 0L) app.db.getRouteById(lastRouteId) else null
            val fallbackLoc = if (route == null) app.db.getAllLocations().firstOrNull() else null
            withContext(Dispatchers.Main) {
                when {
                    route != null -> {
                        app.controller.startRoute(route)
                        updateTileState(active = true, subtitleText = route.name)
                    }
                    fallbackLoc != null -> {
                        app.controller.startSingleLocation(fallbackLoc)
                        updateTileState(active = true, subtitleText = fallbackLoc.name)
                    }
                    else -> openMainApp()
                }
            }
        }
    }

    private fun syncTile() {
        val snap = LocLabApp.from(this).controller.snapshot.value
        val active = snap.isAnyMocking
        val sub = if (active) {
            snap.activeRouteName ?: snap.currentLocation?.name ?: getString(R.string.tile_label)
        } else {
            getString(R.string.tile_subtitle_off)
        }
        updateTileState(active, sub)
    }

    private fun updateTileState(active: Boolean, subtitleText: String) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitleText
        }
        tile.updateTile()
    }

    private fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                40,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            // 14 以下只有 Intent 版本；14+ 走上面的 PendingIntent 分支
            @Suppress("DEPRECATION")
            @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestSync(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                requestListeningState(appCtx, ComponentName(appCtx, LocLabTileService::class.java))
            }
        }
    }
}
