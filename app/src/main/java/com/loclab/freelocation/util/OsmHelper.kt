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
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.data.store.MapRegion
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

    data class GeocodeCandidate(
        val lat: Double,
        val lng: Double,
        val name: String,
        val address: String,
        val source: String,
        val coordConverted: Boolean,
        val precise: Boolean
    )

    @Volatile
    private var initialized = false

    @Volatile
    private var systemGeocoderChinaGcj02: Boolean? = null

    private const val GEOCODE_HTTP_TIMEOUT_MS = 6000L
    private const val SYSTEM_GEOCODER_TIMEOUT_MS = 3000L
    private const val GOOGLE_MAP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val COARSE_ADDR_TYPES = setOf(
        "country", "state", "province", "city", "county", "district", "town", "municipality", "region"
    )
    private val COARSE_AMAP_LEVELS = setOf("省", "市", "区县")
    private const val REGION_PART =
        """[\u4e00-\u9fff]{2,6}?(?:特别行政区|自治区|省|市|州|盟|新区|(?<!小)(?<!景)(?<!园)(?<!片)(?<!社)(?<!街)(?<!商)(?<!学)区|县|旗)"""
    private val REGION_PREFIX_RE = Regex("""^($REGION_PART)+""")
    private val REGION_TOKEN_RE = Regex(REGION_PART)
    private val ADMIN_SUFFIX_RE = Regex("""(特别行政区|自治区|新区|省|市|州|盟|区|县|旗)$""")

    internal data class TbmRawPlace(
        val lat: Double,
        val lng: Double,
        val name: String,
        val address: String,
        val category: String
    )

    internal data class TbmParsedResponse(
        val centerLat: Double?,
        val centerLng: Double?,
        val centerSpan: Double?,
        val places: List<TbmRawPlace>
    )

    // ~11 m grid: dragging back and forth over the same spot should not re-query the network.
    private val reverseCache = LruCache<String, Triple<String, String, String>>(128)
    private val candidatesCache = LruCache<String, List<GeocodeCandidate>>(64)
    private val regionCenterCache = LruCache<String, Triple<Double, Double, Double>>(64)

    internal fun extractChineseRegionPrefix(query: String): String? {
        val m = REGION_PREFIX_RE.find(query.trim()) ?: return null
        val prefix = m.value
        return prefix.takeIf { it.isNotEmpty() && it.length < query.trim().length }
    }

    internal fun extractRegionTokens(regionPrefix: String?): List<String> {
        if (regionPrefix.isNullOrBlank()) return emptyList()
        return REGION_TOKEN_RE.findAll(regionPrefix).map { it.value }.toList()
    }

    private fun tokenMatches(text: String, token: String): Boolean {
        if (text.contains(token)) return true
        val stem = token.replace(ADMIN_SUFFIX_RE, "")
        return stem.length >= 2 && text.contains(stem)
    }

    internal fun parseGoogleMapsTbmResponse(raw: String): TbmParsedResponse {
        val cleaned = raw.trimStart().let { s ->
            if (s.startsWith(")]}'")) s.substring(4).trimStart('\n', '\r', ' ', '\t') else s
        }
        val root = runCatching { MiniJson(cleaned).parseValue() as? List<*> }.getOrNull()
            ?: return TbmParsedResponse(null, null, null, emptyList())
        val centerArr = (root.getOrNull(1) as? List<*>)?.getOrNull(0) as? List<*>
        val cSpan = (centerArr?.getOrNull(0) as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
        val cLng = (centerArr?.getOrNull(1) as? Number)?.toDouble()?.takeIf { it.isFinite() && it in -180.0..180.0 }
        val cLat = (centerArr?.getOrNull(2) as? Number)?.toDouble()?.takeIf { it.isFinite() && it in -90.0..90.0 }

        val placesArr = (root.getOrNull(0) as? List<*>)?.getOrNull(1) as? List<*>
        val places = ArrayList<TbmRawPlace>()
        if (placesArr != null) {
            for (item in placesArr) {
                val p = (item as? List<*>)?.getOrNull(14) as? List<*> ?: continue
                val ll = p.getOrNull(9) as? List<*> ?: continue
                val lat = (ll.getOrNull(2) as? Number)?.toDouble() ?: continue
                val lng = (ll.getOrNull(3) as? Number)?.toDouble() ?: continue
                if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) {
                    continue
                }
                val name = (p.getOrNull(11) as? String)?.trim().orEmpty()
                val address = (p.getOrNull(18) as? String)?.trim().orEmpty()
                val catArr = p.getOrNull(13) as? List<*>
                val category = catArr?.mapNotNull { (it as? String)?.takeIf { s -> s.isNotBlank() } }
                    ?.joinToString(",").orEmpty()
                places.add(TbmRawPlace(lat = lat, lng = lng, name = name, address = address, category = category))
            }
        }
        return TbmParsedResponse(cLat, cLng, cSpan, places)
    }

    /** Minimal pure-Kotlin JSON parser so tbm=map parsing works identically on Android and JVM unit tests. */
    private class MiniJson(private val s: String) {
        private var i = 0

        fun parseValue(): Any? {
            skipWs()
            if (i >= s.length) return null
            return when (s[i]) {
                '[' -> parseArray()
                '{' -> parseObject()
                '"' -> parseString()
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> parseNumber()
            }
        }

        private fun skipWs() {
            while (i < s.length && s[i] <= ' ') i++
        }

        private fun parseArray(): List<Any?> {
            i++ // skip '['
            val out = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (i < s.length) {
                out.add(parseValue())
                skipWs()
                if (i >= s.length) break
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; break }
                throw IllegalArgumentException("Expected ',' or ']' at $i")
            }
            return out
        }

        private fun parseObject(): Map<String, Any?> {
            i++ // skip '{'
            val out = HashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (i < s.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (i < s.length && s[i] == ':') i++
                out[key] = parseValue()
                skipWs()
                if (i >= s.length) break
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; break }
                throw IllegalArgumentException("Expected ',' or '}' at $i")
            }
            return out
        }

        private fun parseString(): String {
            i++ // skip '"'
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\' && i < s.length) {
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (i + 4 <= s.length) {
                            sb.append(s.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Double {
            val start = i
            while (i < s.length && s[i] in "+-0123456789.eE") i++
            return s.substring(start, i).toDouble()
        }
    }

    internal fun buildGoogleMapsCandidates(
        query: String,
        regionPrefix: String?,
        places: List<TbmRawPlace>,
        limit: Int
    ): List<GeocodeCandidate> {
        if (places.isEmpty()) return emptyList()
        val regionTokens = extractRegionTokens(regionPrefix)
        val finest = regionTokens.lastOrNull()
        val poiQuery = if (regionPrefix != null) query.removePrefix(regionPrefix).trim() else query.trim()
        val wantTransit = query.contains("站") || query.contains("公交") || query.contains("地铁")
        val scored = places.map { p ->
            val combined = "${p.name} ${p.address}"
            var score = 0
            if (finest != null && tokenMatches(combined, finest)) score += 30
            regionTokens.dropLast(1).forEach { tok ->
                if (tokenMatches(combined, tok)) score += 15
            }
            if (poiQuery.isNotBlank()) {
                if (p.name.contains(poiQuery) || (p.name.length >= 2 && poiQuery.contains(p.name))) {
                    score += 25
                } else {
                    val core = poiQuery.replace(Regex("""(小区|花园|广场|大厦|中心|公寓|家园|府|苑|城)$"""), "")
                    if (core.length >= 2 && p.name.contains(core)) score += 15
                }
                if (p.address.contains(poiQuery)) score += 10
            }
            val isTransit = p.category.contains("公交") || p.category.contains("地铁") ||
                p.category.lowercase(Locale.ROOT).contains("bus") || p.category.lowercase(Locale.ROOT).contains("transit") ||
                p.name.endsWith("站")
            if (!wantTransit && isTransit) score -= 15

            val inChina = CoordTransform.isInChina(p.lat, p.lng)
            val (wLat, wLng) = if (inChina) CoordTransform.gcj02ToWgs84(p.lat, p.lng) else (p.lat to p.lng)

            val finestMatched = finest == null || tokenMatches(combined, finest)
            val bareAdminOnly = p.name.isBlank() ||
                (regionPrefix != null && p.name == regionPrefix) ||
                regionTokens.any { it == p.name }
            val precise = finestMatched && !bareAdminOnly

            score to GeocodeCandidate(
                lat = wLat,
                lng = wLng,
                name = p.name.ifBlank { query },
                address = p.address.ifBlank { p.name.ifBlank { query } },
                source = "google_maps",
                coordConverted = inChina,
                precise = precise
            )
        }
        return scored.sortedByDescending { it.first }.take(limit).map { it.second }
    }

    /**
     * Classifies whether a geocoded result for "北京天安门" is in GCJ-02 (true), WGS-84 (false),
     * or inconclusive (null). Along Beijing's Central Axis (lat 39.895..39.925), exact WGS-84
     * longitude is ~116.3913 vs exact GCJ-02 longitude ~116.3975 (+533 m east).
     */
    fun classifyBeijingAxisCoord(lat: Double, lng: Double): Boolean? {
        if (lat !in 39.895..39.925) return null
        return when (lng) {
            in 116.3950..116.4005 -> true
            in 116.3885..116.3940 -> false
            else -> null
        }
    }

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

    fun resolveEffectiveMapKey(
        context: Context,
        targetLat: Double? = null,
        targetLng: Double? = null
    ): String {
        val app = LocLabApp.from(context)
        val prefs = app.prefs
        val setting = prefs.defaultMapSetting
        if (setting != LocLabPrefs.MAP_AUTO) return setting
        val coords: Pair<Double, Double>? = when {
            targetLat != null && targetLng != null && targetLat.isFinite() && targetLng.isFinite() ->
                targetLat to targetLng
            else -> app.controller.snapshot.value.currentLocation?.let { it.latitude to it.longitude }
                ?: run {
                    val lat = prefs.lastActiveLat?.toDoubleOrNull()
                    val lng = prefs.lastActiveLng?.toDoubleOrNull()
                    if (lat != null && lng != null && lat.isFinite() && lng.isFinite()) lat to lng else null
                }
        }
        return if (coords != null) {
            if (CoordTransform.isInChina(coords.first, coords.second)) "amap_vec" else "google_vec"
        } else {
            if (MapRegion.isMainlandChina(context)) "amap_vec" else "google_vec"
        }
    }

    fun configureMap(
        context: Context,
        mapView: MapView,
        targetLat: Double? = null,
        targetLng: Double? = null
    ) {
        ensureInitialized(context)
        val prefs = LocLabApp.from(context).prefs
        val mapKey = resolveEffectiveMapKey(context, targetLat, targetLng)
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

    fun isGcj02TileSource(
        context: Context,
        targetLat: Double? = null,
        targetLng: Double? = null
    ): Boolean {
        val mapKey = resolveEffectiveMapKey(context, targetLat, targetLng)
        return mapKey == "amap_vec" || mapKey == "amap_sat" || mapKey == "google_vec" || mapKey == "google_sat"
    }

    fun wgs84ToMapGeoPoint(context: Context, lat: Double, lng: Double): GeoPoint {
        return if (isGcj02TileSource(context, lat, lng)) {
            val (gLat, gLng) = CoordTransform.wgs84ToGcj02(lat, lng)
            GeoPoint(gLat, gLng)
        } else {
            GeoPoint(lat, lng)
        }
    }

    fun mapGeoPointToWgs84(context: Context, gp: IGeoPoint): Pair<Double, Double> {
        return if (isGcj02TileSource(context, gp.latitude, gp.longitude)) {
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

    private suspend fun ensureSystemGeocoderCalibrated(appCtx: Context): Boolean {
        systemGeocoderChinaGcj02?.let { return it }
        val probeList = withTimeoutOrNull(SYSTEM_GEOCODER_TIMEOUT_MS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                forwardGeocodeAddressesApi33(appCtx, "北京天安门", 1)
            } else {
                forwardGeocodeAddressesLegacy(appCtx, "北京天安门", 1)
            }
        }
        val first = probeList?.firstOrNull()
        val detected = if (first != null) classifyBeijingAxisCoord(first.latitude, first.longitude) else null
        val result = detected ?: false
        if (detected != null) {
            systemGeocoderChinaGcj02 = detected
            DiagnosticLogger.log(
                "Geocode",
                "System Geocoder calibrated for China: gcj02=$detected (${first?.latitude},${first?.longitude})"
            )
        } else if (first != null) {
            systemGeocoderChinaGcj02 = false
        }
        return result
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
            val useGcj = CoordTransform.isInChina(lat, lng) && ensureSystemGeocoderCalibrated(appCtx)
            val (qLat, qLng) = if (useGcj) CoordTransform.wgs84ToGcj02(lat, lng) else (lat to lng)
            val androidRes = withTimeoutOrNull(SYSTEM_GEOCODER_TIMEOUT_MS) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    reverseGeocodeApi33(appCtx, qLat, qLng)
                } else {
                    reverseGeocodeLegacy(appCtx, qLat, qLng)
                }
            }
            if (androidRes != null) return androidRes
        }
        return reverseGeocodeNominatim(appCtx, lat, lng)
    }

    suspend fun forwardGeocode(context: Context, query: String): Pair<Double, Double>? =
        forwardGeocodeCandidates(context, query, 5).firstOrNull()?.let { it.lat to it.lng }

    suspend fun forwardGeocodeCandidates(
        context: Context,
        query: String,
        limit: Int = 5
    ): List<GeocodeCandidate> = withContext(AppDispatchers.io) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val capped = limit.coerceIn(1, 10)
        val cacheKey = "${trimmed.lowercase(Locale.ROOT)}|$capped|${LocLabApp.from(context).prefs.amapWebKey.isNotBlank()}"
        candidatesCache.get(cacheKey)?.let { return@withContext it }
        val appCtx = context.applicationContext
        val result = forwardGeocodeCandidatesUncached(appCtx, trimmed, capped)
        if (result.isNotEmpty()) candidatesCache.put(cacheKey, result)
        result
    }

    private suspend fun forwardGeocodeCandidatesUncached(
        appCtx: Context,
        query: String,
        limit: Int
    ): List<GeocodeCandidate> {
        val key = LocLabApp.from(appCtx).prefs.amapWebKey
        if (key.isNotBlank()) {
            val amapRes = forwardGeocodeAmapCandidates(appCtx, query, key, limit)
            if (amapRes.isNotEmpty()) return amapRes
        }
        val gmapsRes = fetchGoogleMapsCandidates(appCtx, query, limit)
        if (gmapsRes.isNotEmpty() && gmapsRes.first().precise) return gmapsRes
        var fallbackBest: List<GeocodeCandidate> = gmapsRes
        if (systemGeocoderAvailable()) {
            val addresses = withTimeoutOrNull(SYSTEM_GEOCODER_TIMEOUT_MS) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    forwardGeocodeAddressesApi33(appCtx, query, limit)
                } else {
                    forwardGeocodeAddressesLegacy(appCtx, query, limit)
                }
            }.orEmpty()
            if (addresses.isNotEmpty()) {
                val hasChina = addresses.any { CoordTransform.isInChina(it.latitude, it.longitude) }
                val convertGcj = hasChina && ensureSystemGeocoderCalibrated(appCtx)
                val mapped = addresses.map { addr ->
                    val inChina = CoordTransform.isInChina(addr.latitude, addr.longitude)
                    val shouldConvert = convertGcj && inChina
                    val (wLat, wLng) = if (shouldConvert) {
                        CoordTransform.gcj02ToWgs84(addr.latitude, addr.longitude)
                    } else {
                        addr.latitude to addr.longitude
                    }
                    val full = (0..addr.maxAddressLineIndex).joinToString(", ") { addr.getAddressLine(it) }
                    val feat = addr.featureName?.trim().orEmpty()
                    val name = feat.ifBlank { addr.thoroughfare?.trim().orEmpty() }.ifBlank { full }
                    val isDistinctFeature = feat.isNotBlank() &&
                        feat != addr.locality &&
                        feat != addr.adminArea &&
                        feat != addr.subAdminArea
                    val precise = isDistinctFeature ||
                        !addr.thoroughfare.isNullOrBlank() ||
                        !addr.subThoroughfare.isNullOrBlank()
                    GeocodeCandidate(
                        lat = wLat,
                        lng = wLng,
                        name = name,
                        address = full,
                        source = "android_geocoder",
                        coordConverted = shouldConvert,
                        precise = precise
                    )
                }
                if (mapped.isNotEmpty()) {
                    if (mapped.first().precise) return mapped
                    if (fallbackBest.isEmpty()) fallbackBest = mapped
                }
            }
        }
        if (fallbackBest.isNotEmpty()) return fallbackBest
        return forwardGeocodeNominatimCandidates(appCtx, query, limit)
    }

    private fun fetchGoogleMapsCandidates(
        ctx: Context,
        query: String,
        limit: Int
    ): List<GeocodeCandidate> = runCatching {
        val hasCjk = query.any { it.code in 0x4E00..0x9FFF }
        val defaultLat = if (hasCjk) 35.0 else 20.0
        val defaultLng = if (hasCjk) 105.0 else 0.0
        val defaultSpan = if (hasCjk) 8_000_000.0 else 20_000_000.0
        val regionPrefix = if (hasCjk) extractChineseRegionPrefix(query) else null

        var centerLat = defaultLat
        var centerLng = defaultLng
        var span = defaultSpan
        if (regionPrefix != null) {
            val cached = regionCenterCache.get(regionPrefix)
            if (cached != null) {
                centerLat = cached.first
                centerLng = cached.second
                span = cached.third
            } else {
                val rResp = queryGoogleMapsTbm(ctx, regionPrefix, 35.0, 105.0, 8_000_000.0)
                val rLat = rResp?.centerLat ?: rResp?.places?.firstOrNull()?.lat
                val rLng = rResp?.centerLng ?: rResp?.places?.firstOrNull()?.lng
                if (rLat != null && rLng != null) {
                    val rSpan = (rResp?.centerSpan ?: 120_000.0).coerceIn(20_000.0, 500_000.0)
                    regionCenterCache.put(regionPrefix, Triple(rLat, rLng, rSpan))
                    centerLat = rLat
                    centerLng = rLng
                    span = rSpan
                }
            }
        }

        var resp = queryGoogleMapsTbm(ctx, query, centerLat, centerLng, span)
        if ((resp == null || resp.places.isEmpty()) && regionPrefix != null) {
            resp = queryGoogleMapsTbm(ctx, query, defaultLat, defaultLng, defaultSpan)
        }
        val places = resp?.places.orEmpty()
        buildGoogleMapsCandidates(query, regionPrefix, places, limit)
    }.getOrDefault(emptyList())

    private fun queryGoogleMapsTbm(
        ctx: Context,
        query: String,
        centerLat: Double,
        centerLng: Double,
        span: Double
    ): TbmParsedResponse? = runCatching {
        val encQ = URLEncoder.encode(query.trim(), "UTF-8")
        val pb = String.format(
            Locale.US,
            "!4m12!1m3!1d%.1f!2d%.6f!3d%.6f!2m3!1f0!2f0!3f0!3m2!1i1024!2i768!4f13.1!7i10!10b1",
            span,
            centerLng,
            centerLat
        )
        val url = "https://www.google.com/search?tbm=map&authuser=0&hl=zh-CN&gl=cn&q=$encQ&pb=$pb"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", GOOGLE_MAP_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .build()
        val body = TileHttp.client.newBuilder()
            .callTimeout(GEOCODE_HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
            .newCall(req)
            .execute()
            .use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
            ?: return null
        parseGoogleMapsTbmResponse(body)
    }.getOrNull()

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

    private fun amapStr(obj: JSONObject, key: String): String {
        val v = obj.opt(key) ?: return ""
        return if (v is String) v.trim() else ""
    }

    private fun forwardGeocodeAmapCandidates(
        ctx: Context,
        query: String,
        key: String,
        limit: Int
    ): List<GeocodeCandidate> {
        val wantTransit = query.contains("站") || query.contains("公交") || query.contains("地铁")
        val poiList = runCatching {
            val url = "https://restapi.amap.com/v3/place/text?key=${URLEncoder.encode(key, "UTF-8")}" +
                "&keywords=${URLEncoder.encode(query.trim(), "UTF-8")}&offset=$limit&page=1&extensions=base&output=json"
            val body = httpGet(ctx, url) ?: return@runCatching emptyList()
            val root = JSONObject(body)
            if (root.optString("status") != "1") return@runCatching emptyList()
            val pois = root.optJSONArray("pois") ?: return@runCatching emptyList()
            val parsed = ArrayList<Pair<Boolean, GeocodeCandidate>>(pois.length())
            for (i in 0 until pois.length()) {
                val p = pois.getJSONObject(i)
                val loc = amapStr(p, "location").split(",")
                if (loc.size < 2) continue
                val gLng = loc[0].toDoubleOrNull() ?: continue
                val gLat = loc[1].toDoubleOrNull() ?: continue
                val (wLat, wLng) = CoordTransform.gcj02ToWgs84(gLat, gLng)
                val name = amapStr(p, "name")
                val type = amapStr(p, "type")
                val addrParts = listOf(
                    amapStr(p, "cityname"),
                    amapStr(p, "adname"),
                    amapStr(p, "address")
                ).filter { it.isNotBlank() }
                val isTransit = type.contains("公交车站") || type.contains("地铁站")
                val deprioritize = !wantTransit && isTransit
                parsed.add(
                    deprioritize to GeocodeCandidate(
                        lat = wLat,
                        lng = wLng,
                        name = name.ifBlank { query },
                        address = addrParts.joinToString(""),
                        source = "amap_poi",
                        coordConverted = CoordTransform.isInChina(gLat, gLng),
                        precise = true
                    )
                )
            }
            parsed.sortedBy { if (it.first) 1 else 0 }.map { it.second }
        }.getOrDefault(emptyList())
        if (poiList.isNotEmpty()) return poiList

        return runCatching {
            val url = "https://restapi.amap.com/v3/geocode/geo?key=${URLEncoder.encode(key, "UTF-8")}" +
                "&address=${URLEncoder.encode(query.trim(), "UTF-8")}&output=json"
            val body = httpGet(ctx, url) ?: return@runCatching emptyList()
            val root = JSONObject(body)
            if (root.optString("status") != "1") return@runCatching emptyList()
            val arr = root.optJSONArray("geocodes") ?: return@runCatching emptyList()
            val out = ArrayList<GeocodeCandidate>(minOf(arr.length(), limit))
            for (i in 0 until minOf(arr.length(), limit)) {
                val g = arr.getJSONObject(i)
                val loc = amapStr(g, "location").split(",")
                if (loc.size < 2) continue
                val gLng = loc[0].toDoubleOrNull() ?: continue
                val gLat = loc[1].toDoubleOrNull() ?: continue
                val (wLat, wLng) = CoordTransform.gcj02ToWgs84(gLat, gLng)
                val level = amapStr(g, "level")
                val formatted = amapStr(g, "formatted_address")
                out.add(
                    GeocodeCandidate(
                        lat = wLat,
                        lng = wLng,
                        name = formatted.ifBlank { query },
                        address = formatted,
                        source = "amap_geo",
                        coordConverted = CoordTransform.isInChina(gLat, gLng),
                        precise = level.isNotBlank() && level !in COARSE_AMAP_LEVELS
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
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
    private fun forwardGeocodeAddressesLegacy(ctx: Context, query: String, limit: Int): List<Address> =
        runCatching {
            val geocoder = Geocoder(ctx, Locale.getDefault())
            geocoder.getFromLocationName(query, limit).orEmpty()
        }.getOrDefault(emptyList())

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
    private suspend fun forwardGeocodeAddressesApi33(ctx: Context, query: String, limit: Int): List<Address> =
        suspendCancellableCoroutine { cont ->
            val geocoder = Geocoder(ctx, Locale.getDefault())
            runCatching {
                geocoder.getFromLocationName(query, limit, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        if (cont.isActive) cont.resume(addresses)
                    }

                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                })
            }.onFailure {
                if (cont.isActive) cont.resume(emptyList())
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

    private fun forwardGeocodeNominatimCandidates(
        ctx: Context,
        query: String,
        limit: Int
    ): List<GeocodeCandidate> = runCatching {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=$limit&accept-language=zh-CN,en&q=$encoded"
        val body = httpGet(ctx, url) ?: return emptyList()
        val arr = JSONArray(body)
        val out = ArrayList<GeocodeCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val lat = item.optString("lat").toDoubleOrNull() ?: continue
            val lon = item.optString("lon").toDoubleOrNull() ?: continue
            val display = item.optString("display_name").trim()
            val name = item.optString("name").trim().ifBlank { display.substringBefore(",").trim() }
            val addrType = item.optString("addresstype").trim().lowercase(Locale.ROOT)
            val precise = addrType.isNotBlank() && addrType !in COARSE_ADDR_TYPES
            out.add(
                GeocodeCandidate(
                    lat = lat,
                    lng = lon,
                    name = name.ifBlank { query },
                    address = display,
                    source = "nominatim",
                    coordConverted = false,
                    precise = precise
                )
            )
        }
        out
    }.getOrDefault(emptyList())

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
