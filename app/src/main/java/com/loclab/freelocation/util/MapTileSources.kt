package com.loclab.freelocation.util

import com.loclab.freelocation.R
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.os.Build
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.data.store.MapRegion
import java.io.File
import java.util.Locale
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

/**
 * 地图底图：高德 / 谷歌（512px 高清）/ Esri 卫星 / OSM / 自定义图源，osmdroid 缓存参数，
 * WGS-84 与 GCJ-02 图源之间的坐标换算，以及内存紧张时清理位图池。
 */
object MapTileSources {

    @Volatile
    private var initialized = false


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

    private val DARK_MAP_FILTER: ColorMatrixColorFilter by lazy {
        // 反色后把色相转回来：底图变深，水是蓝的、绿地还是绿的；最后压一点亮度，避免白字刺眼
        val invert = ColorMatrix(
            floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)
        )
        val hue180 = ColorMatrix(
            floatArrayOf(
                -0.574f, 1.430f, 0.144f, 0f, 0f,
                0.426f, 0.430f, 0.144f, 0f, 0f,
                0.426f, 1.430f, -0.856f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val calm = ColorMatrix().apply { setSaturation(0.55f) }
        val soften = ColorMatrix(
            floatArrayOf(0.80f, 0f, 0f, 0f, 14f, 0f, 0.80f, 0f, 0f, 20f, 0f, 0f, 0.80f, 0f, 20f, 0f, 0f, 0f, 1f, 0f)
        )
        ColorMatrixColorFilter(invert.apply { postConcat(hue180); postConcat(calm); postConcat(soften) })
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

    private class Camera(val center: IGeoPoint, val zoom: Double)

    /**
     * osmdroid 的瓦片尺寸是全局的（TileSystem 静态字段），后打开的页面换了图层就会把它改掉，
     * 回到前一个页面时画面比例和位置都会错。离开时记住视野，回来时把尺寸和视野一起还原。
     */
    fun pauseMap(map: MapView, center: IGeoPoint? = null) {
        val c = center ?: map.projection.currentCenter.let { GeoPoint(it.latitude, it.longitude) }
        map.setTag(R.id.tag_map_camera, if (map.isLaidOut) Camera(c, map.zoomLevelDouble) else null)
        map.onPause()
    }

    fun resumeMap(map: MapView) {
        map.onResume()
        map.setTilesScaledToDpi(map.isTilesScaledToDpi)
        val cam = map.getTag(R.id.tag_map_camera) as? Camera ?: return
        map.controller.setZoom(cam.zoom)
        map.controller.setCenter(cam.center)
        map.invalidate()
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
        mapView.overlayManager.tilesOverlay.setColorFilter(if (isDark && isVector) DARK_MAP_FILTER else null)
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

    /** 没有目标点时的默认视野：有定位权限就用最近一次位置，否则看用户语言所在的大致区域。返回设好的中心点。 */
    @android.annotation.SuppressLint("MissingPermission")
    fun showDefaultRegion(context: Context, mapView: MapView): GeoPoint {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
        val last = lm?.let { m ->
            listOf("gps", "network", "passive").firstNotNullOfOrNull { p -> runCatching { m.getLastKnownLocation(p) }.getOrNull() }
        }
        if (last != null) {
            mapView.controller.setZoom(13.0)
            return wgs84ToMapGeoPoint(context, last.latitude, last.longitude).also { mapView.controller.setCenter(it) }
        }
        val chinese = context.resources.configuration.locales[0].language == "zh"
        mapView.controller.setZoom(4.0)
        return (if (chinese) GeoPoint(33.0, 108.0) else GeoPoint(47.0, 9.0)).also { mapView.controller.setCenter(it) }
    }

    fun trimMemory() {
        if (!initialized) return
        runCatching {
            org.osmdroid.tileprovider.BitmapPool.getInstance().clearBitmapPool()
        }
    }
}
