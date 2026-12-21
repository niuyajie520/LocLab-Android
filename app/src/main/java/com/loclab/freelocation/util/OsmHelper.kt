package com.loclab.freelocation.util

import android.content.Context
import android.location.Geocoder
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.views.MapView
import java.io.File
import java.util.Locale

object OsmHelper {

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            Configuration.getInstance().apply {
                userAgentValue = "${appCtx.packageName}/${BuildConfig.VERSION_NAME} (Android)"
                osmdroidBasePath = File(appCtx.cacheDir, "osmdroid")
                osmdroidTileCache = File(appCtx.cacheDir, "osmdroid/tiles")
                tileFileSystemCacheMaxBytes = 32L * 1024L * 1024L
                tileFileSystemCacheTrimBytes = 24L * 1024L * 1024L
                cacheMapTileCount = 12
                tileDownloadThreads = 2
                tileFileSystemThreads = 2
            }
            initialized = true
        }
    }

    fun configureMap(context: Context, mapView: MapView) {
        ensureInitialized(context)
        val prefs = LocLabApp.from(context).prefs
        val source = when (prefs.defaultMap) {
            "osm_topo" -> TileSourceFactory.OpenTopo
            else -> TileSourceFactory.MAPNIK
        }
        mapView.setTileSource(source)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(15.0)
    }

    fun trimMemory() {
        if (!initialized) return
        runCatching {
            org.osmdroid.tileprovider.BitmapPool.getInstance().clearBitmapPool()
        }
    }

    suspend fun reverseGeocode(context: Context, lat: Double, lng: Double): Triple<String, String, String>? =
        withContext(AppDispatchers.io) {
            @Suppress("DEPRECATION")
            runCatching {
                val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
                val list = geocoder.getFromLocation(lat, lng, 1)
                val addr = list?.firstOrNull() ?: return@withContext null
                val full = (0..addr.maxAddressLineIndex).joinToString(", ") { addr.getAddressLine(it) }
                val city = addr.locality ?: addr.subAdminArea ?: ""
                val country = addr.countryName ?: ""
                Triple(full, city, country)
            }.getOrNull()
        }

    suspend fun forwardGeocode(context: Context, query: String): Pair<Double, Double>? =
        withContext(AppDispatchers.io) {
            @Suppress("DEPRECATION")
            runCatching {
                val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
                val list = geocoder.getFromLocationName(query, 1)
                val addr = list?.firstOrNull() ?: return@withContext null
                addr.latitude to addr.longitude
            }.getOrNull()
        }
}
