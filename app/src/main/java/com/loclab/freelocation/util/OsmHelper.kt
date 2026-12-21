package com.loclab.freelocation.util

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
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
import org.osmdroid.config.Configuration as OsmConfig
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.TilesOverlay
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import android.util.LruCache
import okhttp3.Request
import kotlin.coroutines.resume

object OsmHelper {

    @Volatile
    private var initialized = false

    private const val GEOCODE_HTTP_TIMEOUT_MS = 6000L
    private const val SYSTEM_GEOCODER_TIMEOUT_MS = 3000L

    // ~11 m grid: dragging back and forth over the same spot should not re-query the network.
    private val reverseCache = LruCache<String, Triple<String, String, String>>(128)
    private val forwardCache = LruCache<String, Pair<Double, Double>>(64)

    private fun reverseKey(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.4f,%.4f,%s", lat, lng, Locale.getDefault().toLanguageTag())

    private fun systemGeocoderAvailable(): Boolean = runCatching { Geocoder.isPresent() }.getOrDefault(false)

    private class AMapLabelsOverlay(
        private val labelProvider: MapTileProviderBasic,
        ctx: Context
    ) : TilesOverlay(labelProvider, ctx) {
        override fun onDetach(pMapView: MapView?) {
            runCatching { labelProvider.detach() }
            super.onDetach(pMapView)
        }
    }

    private fun mapLangParam(): String =
        if (Locale.getDefault().language.startsWith("zh")) "zh-CN" else "en"

    private val GOOGLE_VECTOR: ITileSource = object : OnlineTileSourceBase(
        "GoogleVector",
        1,
        20,
        512,
        ".png",
        arrayOf(
            "https://mt0.google.com/vt",
            "https://mt1.google.com/vt",
            "https://mt2.google.com/vt",
            "https://mt3.google.com/vt"
        )
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl?lyrs=m&hl=${mapLangParam()}&gl=cn&scale=2&x=$x&y=$y&z=$z"
        }
    }

    private val GOOGLE_HYBRID: ITileSource = object : OnlineTileSourceBase(
        "GoogleHybrid",
        1,
        20,
        512,
        ".jpg",
        arrayOf(
            "https://mt0.google.com/vt",
            "https://mt1.google.com/vt",
            "https://mt2.google.com/vt",
            "https://mt3.google.com/vt"
        )
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl?lyrs=y&hl=${mapLangParam()}&scale=2&x=$x&y=$y&z=$z"
        }
    }

    private val ESRI_SATELLITE: ITileSource = object : OnlineTileSourceBase(
        "EsriWorldImagery",
        1,
        18,
        256,
        ".jpg",
        arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/")
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl$z/$y/$x"
        }
    }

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
        ".jpg",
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

    private val AMAP_LABELS: ITileSource = object : OnlineTileSourceBase(
        "AMapLabels",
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
            return "$baseUrl?style=8&x=$x&y=$y&z=$z"
        }
    }

    private val DARK_DIM_FILTER: ColorMatrixColorFilter by lazy {
        val m = ColorMatrix().apply { setScale(0.86f, 0.86f, 0.88f, 1f) }
        ColorMatrixColorFilter(m)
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
            runCatching {
                System.setProperty("http.keepAlive", "true")
                System.setProperty("http.maxConnections", "24")
            }
            OsmConfig.getInstance().apply {
                userAgentValue = "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}) LocLab/${BuildConfig.VERSION_NAME}"
                osmdroidBasePath = File(appCtx.cacheDir, "osmdroid")
                osmdroidTileCache = File(appCtx.cacheDir, "osmdroid/tiles")
                tileFileSystemCacheMaxBytes = 128L * 1024L * 1024L
                tileFileSystemCacheTrimBytes = 96L * 1024L * 1024L
                cacheMapTileCount = 128
                tileDownloadThreads = 12
                tileDownloadMaxQueueSize = 128
                tileFileSystemThreads = 6
                tileFileSystemMaxQueueSize = 128
                expirationOverrideDuration = 14L * 24L * 3600L * 1000L
            }
            initialized = true
        }
    }

    fun configureMap(context: Context, mapView: MapView) {
        ensureInitialized(context)
        val prefs = LocLabApp.from(context).prefs
        val mapKey = prefs.defaultMap
        val source = when (mapKey) {
            "google_vec" -> GOOGLE_VECTOR
            "google_sat" -> GOOGLE_HYBRID
            "esri_sat", "carto_voyager" -> ESRI_SATELLITE
            "amap_vec" -> AMAP_VECTOR
            "amap_sat" -> AMAP_SATELLITE
            "osm_topo" -> TileSourceFactory.OpenTopo
            "custom" -> buildCustomTileSource(prefs.customTileUrl) ?: TileSourceFactory.MAPNIK
            else -> TileSourceFactory.MAPNIK
        }
        val stale = mapView.overlays.filterIsInstance<AMapLabelsOverlay>()
        stale.forEach { it.onDetach(mapView) }
        mapView.overlays.removeAll(stale)

        val needsDefaultZoom = mapView.zoomLevelDouble < 2.0
        val sourceChanged = mapView.tileProvider.tileSource?.name() != source.name()
        val isHiDpi512 = mapKey == "google_vec" || mapKey == "google_sat"
        if (mapView.tileProvider !is TileHttp.FastTileProvider) {
            // HTTP/2 + shared connection pool instead of osmdroid's HttpURLConnection downloader.
            mapView.setTileProvider(TileHttp.FastTileProvider(context.applicationContext, source))
        }
        TileHttp.prewarm(mapKey)
        mapView.setUseDataConnection(true)
        mapView.setTilesScaledToDpi(!isHiDpi512)
        mapView.minZoomLevel = 3.0
        mapView.maxZoomLevel = 20.0
        mapView.setTileSource(source)
        if (sourceChanged) {
            mapView.tileProvider.clearTileCache()
        }
        mapView.setMultiTouchControls(true)
        if (needsDefaultZoom) {
            mapView.controller.setZoom(15.0)
        }
        if (mapKey == "amap_sat") {
            val labelProvider = TileHttp.FastTileProvider(context.applicationContext, AMAP_LABELS).apply {
                tileRequestCompleteHandlers.add(mapView.tileRequestCompleteHandler)
                setUseDataConnection(true)
            }
            val labelsOverlay = AMapLabelsOverlay(labelProvider, context.applicationContext).apply {
                loadingBackgroundColor = Color.TRANSPARENT
                loadingLineColor = Color.TRANSPARENT
            }
            mapView.overlays.add(0, labelsOverlay)
        }
        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isVector = mapKey == "google_vec" || mapKey == "amap_vec" || mapKey == "osm" || mapKey == "osm_topo"
        mapView.overlayManager.tilesOverlay.setColorFilter(if (isDark && isVector) DARK_DIM_FILTER else null)
        mapView.invalidate()
    }

    fun isGcj02TileSource(context: Context): Boolean {
        val mapKey = LocLabApp.from(context).prefs.defaultMap
        return mapKey == "amap_vec" || mapKey == "amap_sat" || mapKey == "google_vec" || mapKey == "google_sat"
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
            val cacheKey = reverseKey(lat, lng)
            reverseCache.get(cacheKey)?.let { return@withContext it }
            val appCtx = context.applicationContext
            val result = reverseGeocodeUncached(appCtx, lat, lng)
            if (result != null) reverseCache.put(cacheKey, result)
            result
        }

    private suspend fun reverseGeocodeUncached(appCtx: Context, lat: Double, lng: Double): Triple<String, String, String>? {
        val key = LocLabApp.from(appCtx).prefs.amapWebKey
        if (key.isNotBlank()) {
            val amapRes = reverseGeocodeAmap(appCtx, lat, lng, key)
            if (amapRes != null) return amapRes
        }
        // Most phones sold in China have no geocoder backend; skip straight to the network instead
        // of waiting for a guaranteed failure.
        if (systemGeocoderAvailable()) {
            val androidRes = withTimeoutOrNull(SYSTEM_GEOCODER_TIMEOUT_MS) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    reverseGeocodeApi33(appCtx, lat, lng)
                } else {
                    reverseGeocodeLegacy(appCtx, lat, lng)
                }
            }
            if (androidRes != null) return androidRes
        }
        return reverseGeocodeNominatim(appCtx, lat, lng)
    }

    suspend fun forwardGeocode(context: Context, query: String): Pair<Double, Double>? =
        withContext(AppDispatchers.io) {
            val cacheKey = query.trim().lowercase(Locale.ROOT)
            forwardCache.get(cacheKey)?.let { return@withContext it }
            val appCtx = context.applicationContext
            val result = forwardGeocodeUncached(appCtx, query)
            if (result != null) forwardCache.put(cacheKey, result)
            result
        }

    private suspend fun forwardGeocodeUncached(appCtx: Context, query: String): Pair<Double, Double>? {
        val key = LocLabApp.from(appCtx).prefs.amapWebKey
        if (key.isNotBlank()) {
            val amapRes = forwardGeocodeAmap(appCtx, query, key)
            if (amapRes != null) return amapRes
        }
        if (systemGeocoderAvailable()) {
            val androidRes = withTimeoutOrNull(SYSTEM_GEOCODER_TIMEOUT_MS) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    forwardGeocodeApi33(appCtx, query)
                } else {
                    forwardGeocodeLegacy(appCtx, query)
                }
            }
            if (androidRes != null) return androidRes
        }
        return forwardGeocodeNominatim(appCtx, query)
    }

    private fun reverseGeocodeAmap(ctx: Context, lat: Double, lng: Double, key: String): Triple<String, String, String>? =
        runCatching {
            val (gLat, gLng) = CoordTransform.wgs84ToGcj02(lat, lng)
            val url = String.format(
                Locale.US,
                "https://restapi.amap.com/v3/geocode/regeo?key=%s&location=%.6f,%.6f&output=json",
                URLEncoder.encode(key, "UTF-8"),
                gLng,
                gLat
            )
            val body = httpGet(ctx, url) ?: return null
            val root = JSONObject(body)
            if (root.optString("status") != "1") return null
            val regeo = root.optJSONObject("regeocode") ?: return null
            val formatted = regeo.optString("formatted_address").trim()
            if (formatted.isEmpty()) return null
            val comp = regeo.optJSONObject("addressComponent")
            val cityRaw = comp?.opt("city")
            val city = when (cityRaw) {
                is String -> cityRaw.trim()
                else -> ""
            }.ifBlank { comp?.optString("province").orEmpty() }
            val country = comp?.optString("country").orEmpty()
            Triple(formatted, city, country)
        }.getOrNull()

    private fun forwardGeocodeAmap(ctx: Context, query: String, key: String): Pair<Double, Double>? =
        runCatching {
            val url = "https://restapi.amap.com/v3/place/text?key=${URLEncoder.encode(key, "UTF-8")}" +
                "&keywords=${URLEncoder.encode(query.trim(), "UTF-8")}&offset=1&page=1&output=json"
            val body = httpGet(ctx, url) ?: return null
            val root = JSONObject(body)
            if (root.optString("status") != "1") return null
            val pois = root.optJSONArray("pois") ?: return null
            if (pois.length() == 0) return null
            val loc = pois.getJSONObject(0).optString("location").split(",")
            if (loc.size < 2) return null
            val gLng = loc[0].toDoubleOrNull() ?: return null
            val gLat = loc[1].toDoubleOrNull() ?: return null
            CoordTransform.gcj02ToWgs84(gLat, gLng)
        }.getOrNull()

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

    private fun httpGet(ctx: Context, urlString: String): String? =
        runCatching {
            val req = Request.Builder()
                .url(urlString)
                .header("User-Agent", "${ctx.packageName}/${BuildConfig.VERSION_NAME} (Android)")
                .build()
            TileHttp.client.newBuilder()
                .callTimeout(GEOCODE_HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build()
                .newCall(req)
                .execute()
                .use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        }.getOrNull()
}
