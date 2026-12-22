package com.loclab.freelocation.data.store

import com.loclab.freelocation.data.model.BluetoothSample
import com.loclab.freelocation.data.model.CellSample
import com.loclab.freelocation.data.model.CellType
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.WifiSample
import org.json.JSONArray
import org.json.JSONObject

/**
 * 环境快照里 Wi‑Fi / 基站 / 蓝牙列表的 JSON 编解码。纯 JVM（只依赖 org.json），
 * 数据库列、备份文件和写给 Xposed 的桥接文件都用这一套，保证三处格式一致。
 * 字段名用短名，桥接文件会在 Hook 进程里被反复读取，越小越好。
 */
object SnapshotCodec {

    // ---------- Wi‑Fi ----------

    fun encodeWifi(list: List<WifiSample>): String = JSONArray().apply {
        list.forEach { w ->
            put(JSONObject().put("s", w.ssid).put("b", w.bssid).put("r", w.rssi).put("f", w.frequency).put("c", w.capabilities))
        }
    }.toString()

    fun decodeWifi(json: String?): List<WifiSample> = objects(json).mapNotNull { o ->
        val bssid = o.optString("b")
        if (bssid.isBlank()) return@mapNotNull null
        WifiSample(
            ssid = o.optString("s"),
            bssid = bssid,
            rssi = o.optInt("r", -70),
            frequency = o.optInt("f", 2437),
            capabilities = o.optString("c")
        )
    }

    // ---------- 基站 ----------

    fun encodeCells(list: List<CellSample>): String = JSONArray().apply {
        list.forEach { c ->
            put(
                JSONObject()
                    .put("t", c.type.name)
                    .put("mcc", c.mcc)
                    .put("mnc", c.mnc)
                    .put("a", c.area)
                    .put("id", c.cid)
                    .put("p", c.code)
                    .put("ch", c.channel)
                    .put("d", c.dbm)
                    .put("q", c.quality)
                    .put("reg", c.registered)
                    .put("op", c.operator)
            )
        }
    }.toString()

    fun decodeCells(json: String?): List<CellSample> = objects(json).mapNotNull { o ->
        val type = runCatching { CellType.valueOf(o.optString("t")) }.getOrNull() ?: return@mapNotNull null
        val mcc = o.optString("mcc")
        val mnc = o.optString("mnc")
        if (mcc.length != 3 || mnc.length !in 2..3 || !mcc.all(Char::isDigit) || !mnc.all(Char::isDigit)) {
            return@mapNotNull null
        }
        CellSample(
            type = type,
            mcc = mcc,
            mnc = mnc,
            area = o.optInt("a"),
            cid = o.optLong("id"),
            code = o.optInt("p"),
            channel = o.optInt("ch"),
            dbm = o.optInt("d", -100),
            quality = o.optInt("q"),
            registered = o.optBoolean("reg"),
            operator = o.optString("op")
        )
    }

    // ---------- 蓝牙 ----------

    fun encodeBluetooth(list: List<BluetoothSample>): String = JSONArray().apply {
        list.forEach { b ->
            put(JSONObject().put("n", b.name).put("a", b.address).put("r", b.rssi).put("bd", b.bonded).put("le", b.le))
        }
    }.toString()

    fun decodeBluetooth(json: String?): List<BluetoothSample> = objects(json).mapNotNull { o ->
        val addr = o.optString("a").uppercase()
        if (!MAC_RE.matches(addr)) return@mapNotNull null
        BluetoothSample(
            name = o.optString("n"),
            address = addr,
            rssi = o.optInt("r"),
            bonded = o.optBoolean("bd"),
            le = o.optBoolean("le")
        )
    }

    // ---------- 整份快照（备份文件用） ----------

    fun toJson(s: EnvironmentSnapshot): JSONObject = JSONObject()
        .put("label", s.label)
        .put("lat", s.latitude)
        .put("lng", s.longitude)
        .put("createdAt", s.createdAt)
        .put("wifi", JSONArray(encodeWifi(s.wifi)))
        .put("cells", JSONArray(encodeCells(s.cells)))
        .put("bluetooth", JSONArray(encodeBluetooth(s.bluetooth)))

    fun fromJson(o: JSONObject): EnvironmentSnapshot? {
        val lat = o.optDouble("lat", Double.NaN)
        val lng = o.optDouble("lng", Double.NaN)
        if (!lat.isFinite() || !lng.isFinite() || kotlin.math.abs(lat) > 90 || kotlin.math.abs(lng) > 180) return null
        return EnvironmentSnapshot(
            label = o.optString("label").ifBlank { "Snapshot" },
            latitude = lat,
            longitude = lng,
            wifi = decodeWifi(o.optJSONArray("wifi")?.toString()),
            cells = decodeCells(o.optJSONArray("cells")?.toString()),
            bluetooth = decodeBluetooth(o.optJSONArray("bluetooth")?.toString()),
            createdAt = o.optLong("createdAt", System.currentTimeMillis())
        )
    }

    private val MAC_RE = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

    private fun objects(json: String?): List<JSONObject> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }
}
