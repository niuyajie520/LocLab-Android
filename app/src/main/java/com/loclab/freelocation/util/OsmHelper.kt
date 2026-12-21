package com.loclab.freelocation.util

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.api.IGeoPoint
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.resume

object OsmHelper {

    @Volatile
    private var initialized = false

    private val CARTO_VOYAGER: ITileSource = XYTileSource(
        "CartoVoyager",
        1,
        19,
        256,
        ".png",
        arrayOf(
            "https://a.basemaps.cartocdn.com/rastertiles/voyager/",
            "https://b.basemaps.cartocdn.com/rastertiles/voyager/",
            "https://c.basemaps.cartocdn.com/rastertiles/voyager/"
        )
    )

    private val AMAP_VECTOR: ITileSource = object : OnlineTileSourceBase(
        "AMapVector",
        1,
        18,
        256,
        ".png",
        arrayOf(
            "https://webrd01.is.autonavi.com/appmaptile",
            "https://webrd02.is.autonavi.com/appmaptile",
            "https://webrd03.is.autonavi.com/appmaptile",
            "https://webrd04.is.autonavi.com/appmaptile"
        )
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl?lang=zh_cn&size=1&scale=1&style=8&x=$x&y=$y&z=$z"
        }
    }

    private val AMAP_SATELLITE: ITileSource = object : OnlineTileSourceBase(
        "AMapSatellite",
        1,
        18,
        256,
        ".png",
        arrayOf(
            "https://webst01.is.autonavi.com/appmaptile",
            "https://webst02.is.autonavi.com/appmaptile",
            "https://webst03.is.autonavi.com/appmaptile",
            "https://webst04.is.autonavi.com/appmaptile"
        )
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl?style=6&x=$x&y=$y&z=$z"
        }
    }

    private fun buildCustomTileSource(template: String): ITileSource? {
        val url = template.trim()
        if (url.isEmpty() || !url.contains("{z}") || !url.contains("{x}") || !url.contains("{y}")) {
            return null
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null
        }
        return object : OnlineTileSourceBase(
            "CustomTile",
            1,
            20,
            256,
            ".png",
            arrayOf(url)
        ) {
            override fun getTileURLString(pMapTileIndex: Long): String {
                val z = MapTileIndex.getZoom(pMapTileIndex).toString()
                val x = MapTileIndex.getX(pMapTileIndex).toString()
                val y = MapTileIndex.getY(pMapTileIndex).toString()
                return url.replace("{z}", z).replace("{x}", x).replace("{y}", y)
            }
        }
    }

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
            "carto_voyager" -> CARTO_VOYAGER
            "amap_vec" -> AMAP_VECTOR
            "amap_sat" -> AMAP_SATELLITE
            "osm_topo" -> TileSourceFactory.OpenTopo
            "custom" -> buildCustomTileSource(prefs.customTileUrl) ?: TileSourceFactory.MAPNIK
            else -> TileSourceFactory.MAPNIK
        }
        mapView.setTileSource(source)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(15.0)
    }

    fun isGcj02TileSource(context: Context): Boolean {
        val mapKey = LocLabApp.from(context).prefs.defaultMap
        return mapKey == "amap_vec" || mapKey == "amap_sat"
    }

    fun wgs84ToMapGeoPoint(context: Context, lat: Double, lng: Double): GeoPoint {
        return if (isGcj02TileSource(context)) {
            val (gLat, gLng) = CoordTransform.wgs84ToGcj02(lat, lng)
            GeoPoint(gLat, gLng)
        } else {
            GeoPoint(lat, lng)
        }
    }

    fun mapGeoPointToWgs84(context: Context, gp: IGeoPoint): Pair<Double, Double> {
        return if (isGcj02TileSource(context)) {
            CoordTransform.gcj02ToWgs84(gp.latitude, gp.longitude)
        } else {
            gp.latitude to gp.longitude
        }
    }

    fun trimMemory() {
        if (!initialized) return
        runCatching {
            org.osmdroid.tileprovider.BitmapPool.getInstance().clearBitmapPool()
        }
    }

    suspend fun reverseGeocode(context: Context, lat: Double, lng: Double): Triple<String, String, String>? =
        withContext(AppDispatchers.io) {
            val appCtx = context.applicationContext
            val androidRes = withTimeoutOrNull(4000L) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    reverseGeocodeApi33(appCtx, lat, lng)
                } else {
                    reverseGeocodeLegacy(appCtx, lat, lng)
                }
            }
            if (androidRes != null) return@withContext androidRes
            reverseGeocodeNominatim(appCtx, lat, lng)
        }

    suspend fun forwardGeocode(context: Context, query: String): Pair<Double, Double>? =
        withContext(AppDispatchers.io) {
            val appCtx = context.applicationContext
            val androidRes = withTimeoutOrNull(4000L) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    forwardGeocodeApi33(appCtx, query)
                } else {
                    forwardGeocodeLegacy(appCtx, query)
                }
            }
            if (androidRes != null) return@withContext androidRes
            forwardGeocodeNominatim(appCtx, query)
        }

    private fun formatAddress(addr: Address): Triple<String, String, String> {
        val full = (0..addr.maxAddressLineIndex).joinToString(", ") { addr.getAddressLine(it) }
        val city = addr.locality ?: addr.subAdminArea ?: ""
        val country = addr.countryName ?: ""
        return Triple(full, city, country)
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocodeLegacy(ctx: Context, lat: Double, lng: Double): Triple<String, String, String>? =
        runCatching {
            val geocoder = Geocoder(ctx, Locale.getDefault())
            val addr = geocoder.getFromLocation(lat, lng, 1)?.firstOrNull() ?: return null
            formatAddress(addr)
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun forwardGeocodeLegacy(ctx: Context, query: String): Pair<Double, Double>? =
        runCatching {
            val geocoder = Geocoder(ctx, Locale.getDefault())
            val addr = geocoder.getFromLocationName(query, 1)?.firstOrNull() ?: return null
            addr.latitude to addr.longitude
        }.getOrNull()

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun reverseGeocodeApi33(ctx: Context, lat: Double, lng: Double): Triple<String, String, String>? =
        suspendCancellableCoroutine { cont ->
            val geocoder = Geocoder(ctx, Locale.getDefault())
            runCatching {
                geocoder.getFromLocation(lat, lng, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        if (cont.isActive) {
                            cont.resume(addresses.firstOrNull()?.let { formatAddress(it) })
                        }
                    }

                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun forwardGeocodeApi33(ctx: Context, query: String): Pair<Double, Double>? =
        suspendCancellableCoroutine { cont ->
            val geocoder = Geocoder(ctx, Locale.getDefault())
            runCatching {
                geocoder.getFromLocationName(query, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        val addr = addresses.firstOrNull()
                        if (cont.isActive) {
                            cont.resume(addr?.let { it.latitude to it.longitude })
                        }
                    }

                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }

    private fun reverseGeocodeNominatim(ctx: Context, lat: Double, lng: Double): Triple<String, String, String>? =
        runCatching {
            val lang = Locale.getDefault().toLanguageTag()
            val url = String.format(
                Locale.US,
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.6f&lon=%.6f&accept-language=%s",
                lat,
                lng,
                URLEncoder.encode(lang, "UTF-8")
            )
            val body = httpGet(ctx, url) ?: return null
            val obj = JSONObject(body)
            val display = obj.optString("display_name").trim()
            if (display.isEmpty()) return null
            val addr = obj.optJSONObject("address")
            val city = addr?.optString("city")?.takeIf { it.isNotBlank() }
                ?: addr?.optString("town")?.takeIf { it.isNotBlank() }
                ?: addr?.optString("county")?.takeIf { it.isNotBlank() }
                ?: addr?.optString("state").orEmpty()
            val country = addr?.optString("country").orEmpty()
            Triple(display, city, country)
        }.getOrNull()

    private fun forwardGeocodeNominatim(ctx: Context, query: String): Pair<Double, Double>? =
        runCatching {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=$encoded"
            val body = httpGet(ctx, url) ?: return null
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val first = arr.getJSONObject(0)
            val lat = first.optString("lat").toDoubleOrNull() ?: return null
            val lon = first.optString("lon").toDoubleOrNull() ?: return null
            lat to lon
        }.getOrNull()

    private fun httpGet(ctx: Context, urlString: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "${ctx.packageName}/${BuildConfig.VERSION_NAME} (Android)")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
