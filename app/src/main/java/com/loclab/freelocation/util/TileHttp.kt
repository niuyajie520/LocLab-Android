package com.loclab.freelocation.util

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.osmdroid.config.Configuration as OsmConfig
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.modules.CantContinueException
import org.osmdroid.tileprovider.modules.IFilesystemCache
import org.osmdroid.tileprovider.modules.INetworkAvailablityCheck
import org.osmdroid.tileprovider.modules.MapTileDownloader
import org.osmdroid.tileprovider.modules.TileDownloader
import org.osmdroid.tileprovider.tilesource.BitmapTileSourceBase
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.util.Counters
import org.osmdroid.util.MapTileIndex
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttp client for map tiles and geocoding.
 *
 * osmdroid's default TileDownloader uses HttpURLConnection, which on Android is HTTP/1.1 only:
 * every parallel tile needs its own TCP+TLS connection (~0.5 s each on a cold mobile link).
 * The AMap / Google tile CDNs speak HTTP/2, so with OkHttp all parallel tiles for one host share
 * one already-warm connection, and TLS sessions are reused across hosts.
 */
object TileHttp {

    private const val TAG = "LocLabTiles"

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            })
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val AMAP_WARM_URLS = listOf(
        "https://webrd01.is.autonavi.com/appmaptile?lang=zh_cn&size=1&style=8&x=0&y=0&z=1",
        "https://webrd02.is.autonavi.com/appmaptile?lang=zh_cn&size=1&style=8&x=1&y=0&z=1",
        "https://webrd03.is.autonavi.com/appmaptile?lang=zh_cn&size=1&style=8&x=0&y=1&z=1",
        "https://webrd04.is.autonavi.com/appmaptile?lang=zh_cn&size=1&style=8&x=1&y=1&z=1"
    )

    private val AMAP_SAT_WARM_URLS = listOf(
        "https://webst01.is.autonavi.com/appmaptile?style=6&x=0&y=0&z=1",
        "https://webst02.is.autonavi.com/appmaptile?style=6&x=1&y=0&z=1",
        "https://webst03.is.autonavi.com/appmaptile?style=8&x=0&y=1&z=1",
        "https://webst04.is.autonavi.com/appmaptile?style=8&x=1&y=1&z=1"
    )

    @Volatile
    private var lastWarmAt = 0L

    /**
     * Opens DNS + TCP + TLS (HTTP/2) to the tile hosts of the chosen map in the background, so the
     * first screen of tiles does not pay the handshake. Cheap: four z=1 tiles, at most once a minute.
     */
    fun prewarm(mapKey: String) {
        val urls = when (mapKey) {
            "amap_vec" -> AMAP_WARM_URLS
            "amap_sat" -> AMAP_SAT_WARM_URLS
            else -> return
        }
        val now = System.currentTimeMillis()
        if (now - lastWarmAt < 60_000L) return
        lastWarmAt = now
        Thread({
            runCatching {
                val ua = userAgent()
                urls.forEach { url ->
                    client.newCall(Request.Builder().url(url).header("User-Agent", ua).build())
                        .enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) = Unit
                            override fun onResponse(call: Call, response: Response) {
                                response.close()
                            }
                        })
                }
            }.onFailure { Log.w(TAG, "prewarm failed: $it") }
        }, "tile-prewarm").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }.start()
    }

    fun userAgent(): String = OsmConfig.getInstance().userAgentValue ?: "LocLab"

    /** TileDownloader that goes through [client] instead of HttpURLConnection. */
    class OkHttpTileDownloader : TileDownloader() {
        @Throws(CantContinueException::class)
        override fun downloadTile(
            pMapTileIndex: Long,
            pRedirectCount: Int,
            pUrl: String?,
            pFilesystemCache: IFilesystemCache?,
            pTileSource: OnlineTileSourceBase
        ): Drawable? {
            if (pUrl.isNullOrEmpty()) return null
            val cfg = OsmConfig.getInstance()
            val ua = if (pTileSource.tileSourcePolicy.normalizesUserAgent()) {
                cfg.normalizedUserAgent
            } else {
                cfg.userAgentValue
            } ?: "LocLab"
            val builder = Request.Builder().url(pUrl).header(cfg.userAgentHttpHeader ?: "User-Agent", ua)
            cfg.additionalHttpRequestProperties?.forEach { (k, v) -> builder.header(k, v) }
            return try {
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Counters.tileDownloadErrors++
                        Log.w(TAG, "tile ${MapTileIndex.toString(pMapTileIndex)} HTTP ${resp.code}")
                        return null
                    }
                    val bytes = resp.body?.bytes() ?: return null
                    if (bytes.isEmpty()) return null
                    val expiration = pTileSource.tileSourcePolicy.computeExpirationTime(
                        resp.header("Expires"),
                        resp.header("Cache-Control"),
                        System.currentTimeMillis()
                    )
                    val input = ByteArrayInputStream(bytes)
                    pFilesystemCache?.let {
                        it.saveFile(pTileSource, pMapTileIndex, input, expiration)
                        input.reset()
                    }
                    pTileSource.getDrawable(input)
                }
            } catch (e: BitmapTileSourceBase.LowMemoryException) {
                Counters.countOOM++
                throw CantContinueException(e)
            } catch (e: Exception) {
                Counters.tileDownloadErrors++
                null
            }
        }
    }

    /** MapTileProviderBasic whose network module downloads through [client]. */
    class FastTileProvider(context: Context, source: ITileSource) : MapTileProviderBasic(context, source) {
        override fun createDownloaderProvider(
            networkAvailabilityCheck: INetworkAvailablityCheck?,
            tileSource: ITileSource?
        ): MapTileDownloader {
            return super.createDownloaderProvider(networkAvailabilityCheck, tileSource).apply {
                setTileDownloader(OkHttpTileDownloader())
            }
        }
    }
}
