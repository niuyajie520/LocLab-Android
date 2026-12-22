package com.loclab.freelocation.cell

import android.content.Context
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.CellTowerSynthesizer
import com.loclab.freelocation.util.MockCellTower
import kotlinx.coroutines.launch
import kotlin.math.floor

/**
 * 模拟位置的基站来源，按优先级：
 * 1. 套用中的环境快照里的真实基站（桥接里的 `env_cells`，Hook 端优先使用，不经过这里）；
 * 2. 导入的离线 OpenCelliD 库；
 * 3. 可选的 OpenCelliD 在线查询；
 * 4. [CellTowerSynthesizer] 按坐标合成（永远可用）。
 *
 * [clusterFor] 在每次位置 tick 里同步调用，所以这里**只读内存缓存**：没命中就先返回合成基站，
 * 同时在后台协程查离线库/在线接口，下一次 tick（约 0.5 s 后）生效。断网、超时都不会卡住模拟。
 */
object CellTowerResolver {

    private class Entry(val records: List<CellRecord>, val expiresAt: Long)

    private const val MAX_ENTRIES = 256
    private const val OFFLINE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val ONLINE_TTL_MS = 30L * 60L * 1000L
    private const val NEGATIVE_TTL_MS = 5L * 60L * 1000L
    private const val FAILURE_TTL_MS = 2L * 60L * 1000L

    @Volatile private var appContext: Context? = null
    @Volatile private var offline: CellLookupIndex? = null
    @Volatile private var online: OpenCellIdClient? = null

    private val lock = Any()
    private val cache = object : LinkedHashMap<Long, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Entry>?) = size > MAX_ENTRIES
    }
    private val inflight = HashSet<Long>()

    /** 进程启动时调用；读配置在 IO 线程。 */
    fun init(context: Context) {
        appContext = context.applicationContext
        reload()
    }

    /** 设置改了（导入/清空离线库、开关在线查询、换 Key）后调用。 */
    fun reload() {
        val ctx = appContext ?: return
        AppDispatchers.appScope.launch {
            val cfg = CellDataConfig(ctx)
            offline = if (cfg.offlineCount > 0L) OfflineCellDatabase(ctx) else null
            online = cfg.openCellIdKey.takeIf { cfg.openCellIdEnabled && it.isNotBlank() }?.let { OpenCellIdClient(it) }
            synchronized(lock) { cache.clear() }
        }
    }

    /** 测试用：直接指定数据源。 */
    internal fun configureForTest(index: CellLookupIndex?, client: OpenCellIdClient?) {
        offline = index
        online = client
        synchronized(lock) { cache.clear(); inflight.clear() }
    }

    val hasRealSource: Boolean get() = offline != null || online != null

    /** 约 0.005° ≈ 500 m 的网格。 */
    internal fun gridKey(lat: Double, lng: Double): Long {
        val gLat = floor(lat * 200.0).toLong() + 18_000L
        val gLng = floor(lng * 200.0).toLong() + 36_000L
        return gLat * 100_000L + gLng
    }

    /** 同步、不阻塞：返回当前位置要用的基站簇（服务小区在前）。 */
    fun clusterFor(lat: Double, lng: Double, chinaCarrier: String, nowMs: Long = System.currentTimeMillis()): List<MockCellTower> {
        val synth = CellTowerSynthesizer.synthesizeCluster(lat, lng, chinaCarrier)
        if (!hasRealSource) return synth
        val key = gridKey(lat, lng)
        val records: List<CellRecord>?
        var needFetch = false
        synchronized(lock) {
            val e = cache[key]
            records = e?.records
            if ((e == null || nowMs > e.expiresAt) && inflight.add(key)) needFetch = true
        }
        if (needFetch) prefetch(key, lat, lng, chinaCarrier, synth)
        return records?.let { RealCellCluster.build(it, lat, lng, synth, chinaCarrier) } ?: synth
    }

    private fun prefetch(key: Long, lat: Double, lng: Double, carrier: String, synth: List<MockCellTower>) {
        AppDispatchers.appScope.launch {
            var records: List<CellRecord> = emptyList()
            var ttl = NEGATIVE_TTL_MS
            try {
                val local = runCatching { offline?.findNearest(lat, lng, 0.015, 12).orEmpty() }.getOrDefault(emptyList())
                if (RealCellCluster.build(local, lat, lng, synth, carrier) != null) {
                    records = local
                    ttl = OFFLINE_TTL_MS
                } else {
                    when (val r = online?.query(lat, lng)) {
                        is OpenCellIdClient.Result.Ok -> {
                            records = r.cells
                            ttl = if (r.cells.isEmpty()) NEGATIVE_TTL_MS else ONLINE_TTL_MS
                        }
                        is OpenCellIdClient.Result.Failed -> ttl = FAILURE_TTL_MS
                        null -> Unit
                    }
                }
            } finally {
                synchronized(lock) {
                    cache[key] = Entry(records, System.currentTimeMillis() + ttl)
                    inflight.remove(key)
                }
            }
        }
    }
}

/** 把真实基站记录变成 Hook 用的 [MockCellTower] 簇，纯 JVM。 */
object RealCellCluster {

    /** 国内三家各自用到的 MNC。 */
    private val CHINA_FAMILY = mapOf(
        "cmcc" to setOf(0, 2, 4, 7, 8),
        "cucc" to setOf(1, 6, 9),
        "ctcc" to setOf(3, 5, 11)
    )

    /**
     * 只用和合成服务小区同一国家、同一运营商（国内按设置里选的运营商）的 LTE 基站，
     * 这样运营商名、频段、SIM 伪装都对得上；一个都没有就返回 null（调用方用合成基站）。
     */
    fun build(
        records: List<CellRecord>,
        lat: Double,
        lng: Double,
        synth: List<MockCellTower>,
        chinaCarrier: String
    ): List<MockCellTower>? {
        val base = synth.firstOrNull() ?: return null
        val allowed = if (base.mcc == 460) CHINA_FAMILY[chinaCarrier.lowercase()] ?: setOf(base.mnc) else setOf(base.mnc)
        val pool = records.asSequence()
            .filter { it.usableAsLte && it.mcc == base.mcc && it.mnc in allowed }
            .map { CellGeo.haversineMeters(lat, lng, it.lat, it.lng) to it }
            .filter { it.first <= 5_000.0 }
            .sortedBy { it.first }
            .distinctBy { it.second.ci }
            .take(3)
            .toList()
        if (pool.isEmpty()) return null
        return pool.mapIndexed { i, (dist, r) ->
            val serving = i == 0
            val rsrp = CellGeo.estimateRsrpDbm(dist, r.avgSignalDbm).let { if (serving) it else minOf(it, -88) }
            val h = (r.ci xor (r.ci ushr 7)).toInt() and 0x7fffffff
            MockCellTower(
                mcc = r.mcc,
                mnc = r.mnc,
                mncString = r.mnc.toString().padStart(2, '0'),
                countryIso = base.countryIso,
                operatorName = base.operatorName,
                tac = r.tac,
                ci = r.ci.toInt(),
                pci = r.pci.coerceIn(0, 503),
                earfcn = base.earfcn,
                band = base.band,
                rsrpDbm = rsrp,
                rsrqDb = if (serving) -7 - h % 4 else -11 - h % 5,
                timingAdvance = CellGeo.timingAdvance(dist),
                registered = serving,
                regionLabel = "${base.regionLabel} · OpenCelliD"
            )
        }
    }
}
