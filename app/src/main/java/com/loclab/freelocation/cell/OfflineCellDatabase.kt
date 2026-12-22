package com.loclab.freelocation.cell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

/**
 * OpenCelliD 官方 CSV：`radio,mcc,net,area,cell,unit,lon,lat,range,samples,changeable,created,updated,averageSignal`。
 * 纯 JVM，可单测。
 */
object OpenCellIdCsvParser {

    /** 自动识别 gzip（官方下载是 .csv.gz）。 */
    fun open(input: InputStream): InputStream {
        val buf = BufferedInputStream(input)
        buf.mark(2)
        val b0 = buf.read()
        val b1 = buf.read()
        buf.reset()
        return if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(buf, 64 * 1024) else buf
    }

    /** 逐行解析，[mccFilter] 为空表示全要；只回调 Hook 能用的 LTE 记录。返回回调条数。 */
    fun stream(input: InputStream, mccFilter: Set<Int> = emptySet(), onRecord: (CellRecord) -> Unit): Int {
        var count = 0
        BufferedReader(InputStreamReader(open(input), Charsets.UTF_8), 64 * 1024).useLines { lines ->
            for (raw in lines) {
                val rec = parseLine(raw) ?: continue
                if (mccFilter.isNotEmpty() && rec.mcc !in mccFilter) continue
                if (!rec.usableAsLte) continue
                onRecord(rec)
                count++
            }
        }
        return count
    }

    fun parseLine(line: String): CellRecord? {
        val cols = line.trim().split(',')
        if (cols.size < 9) return null
        val mcc = cols[1].trim().toIntOrNull() ?: return null // 表头 "mcc" 在这里被跳过
        val mnc = cols[2].trim().toIntOrNull() ?: return null
        val tac = cols[3].trim().toIntOrNull() ?: return null
        val ci = cols[4].trim().toLongOrNull() ?: return null
        val lng = cols[6].trim().toDoubleOrNull() ?: return null
        val lat = cols[7].trim().toDoubleOrNull() ?: return null
        if (!CellGeo.isValidCoord(lat, lng) || mcc !in 1..999 || mnc !in 0..999) return null
        val unit = cols[5].trim().toIntOrNull() ?: -1
        return CellRecord(
            radio = cols[0].trim().ifBlank { "LTE" },
            mcc = mcc,
            mnc = mnc,
            tac = tac,
            ci = ci,
            pci = if (unit in 0..503 && unit > 0) unit else (ci % 504L).toInt(),
            lat = lat,
            lng = lng,
            rangeMeters = (cols[8].trim().toIntOrNull() ?: 1000).coerceAtLeast(100),
            avgSignalDbm = cols.getOrNull(13)?.trim()?.toIntOrNull() ?: 0,
            source = CellSource.OFFLINE_DB
        )
    }
}

/** 内存索引，单测和小数据集用。 */
class InMemoryCellIndex(private val records: List<CellRecord>) : CellLookupIndex {
    override fun findNearest(lat: Double, lng: Double, radiusDeg: Double, limit: Int): List<CellRecord> =
        records.asSequence()
            .filter { kotlin.math.abs(it.lat - lat) <= radiusDeg && kotlin.math.abs(it.lng - lng) <= radiusDeg }
            .map { CellGeo.haversineMeters(lat, lng, it.lat, it.lng) to it }
            .sortedBy { it.first }
            .take(limit)
            .map { (d, r) -> r.copy(avgSignalDbm = CellGeo.estimateRsrpDbm(d, r.avgSignalDbm)) }
            .toList()
}

/** 导入的离线基站库，独立数据库文件，不影响主库。 */
class OfflineCellDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION), CellLookupIndex {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TBL (
                radio TEXT NOT NULL, mcc INTEGER NOT NULL, mnc INTEGER NOT NULL, tac INTEGER NOT NULL,
                ci INTEGER NOT NULL, pci INTEGER NOT NULL, lat REAL NOT NULL, lng REAL NOT NULL,
                range_m INTEGER NOT NULL, avg_sig INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE UNIQUE INDEX idx_cells_id ON $TBL(mcc, mnc, tac, ci)")
        db.execSQL("CREATE INDEX idx_cells_lat_lng ON $TBL(lat, lng)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** 导入（同一基站重复导入会覆盖），单个事务；[onProgress] 每 5000 条回调一次。 */
    fun importCsv(input: InputStream, mccFilter: Set<Int>, onProgress: (Int) -> Unit = {}): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val st = db.compileStatement(
                "INSERT OR REPLACE INTO $TBL(radio, mcc, mnc, tac, ci, pci, lat, lng, range_m, avg_sig) VALUES (?,?,?,?,?,?,?,?,?,?)"
            )
            var done = 0
            val n = OpenCellIdCsvParser.stream(input, mccFilter) { r ->
                st.clearBindings()
                st.bindString(1, r.radio)
                st.bindLong(2, r.mcc.toLong())
                st.bindLong(3, r.mnc.toLong())
                st.bindLong(4, r.tac.toLong())
                st.bindLong(5, r.ci)
                st.bindLong(6, r.pci.toLong())
                st.bindDouble(7, r.lat)
                st.bindDouble(8, r.lng)
                st.bindLong(9, r.rangeMeters.toLong())
                st.bindLong(10, r.avgSignalDbm.toLong())
                st.executeInsert()
                if (++done % 5000 == 0) onProgress(done)
            }
            st.close()
            db.setTransactionSuccessful()
            return n
        } finally {
            db.endTransaction()
        }
    }

    fun count(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM $TBL", null).use { c ->
        if (c.moveToFirst()) c.getLong(0) else 0L
    }

    fun clear() {
        writableDatabase.delete(TBL, null, null)
        writableDatabase.execSQL("VACUUM")
    }

    override fun findNearest(lat: Double, lng: Double, radiusDeg: Double, limit: Int): List<CellRecord> {
        val out = ArrayList<Pair<Double, CellRecord>>()
        readableDatabase.rawQuery(
            "SELECT radio, mcc, mnc, tac, ci, pci, lat, lng, range_m, avg_sig FROM $TBL " +
                "WHERE lat BETWEEN ? AND ? AND lng BETWEEN ? AND ? LIMIT 400",
            arrayOf((lat - radiusDeg).toString(), (lat + radiusDeg).toString(), (lng - radiusDeg).toString(), (lng + radiusDeg).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val cLat = c.getDouble(6)
                val cLng = c.getDouble(7)
                val d = CellGeo.haversineMeters(lat, lng, cLat, cLng)
                out += d to CellRecord(
                    radio = c.getString(0), mcc = c.getInt(1), mnc = c.getInt(2), tac = c.getInt(3), ci = c.getLong(4),
                    pci = c.getInt(5), lat = cLat, lng = cLng, rangeMeters = c.getInt(8),
                    avgSignalDbm = CellGeo.estimateRsrpDbm(d, c.getInt(9)), source = CellSource.OFFLINE_DB
                )
            }
        }
        return out.sortedBy { it.first }.take(limit).map { it.second }
    }

    companion object {
        const val DB_NAME = "loclab_offline_cells.db"
        private const val DB_VERSION = 1
        private const val TBL = "offline_cells"
    }
}
