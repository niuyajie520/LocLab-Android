package com.loclab.freelocation.data.store

import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.run.CampusRunPlan
import com.loclab.freelocation.run.GaitTemplate
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** 一份备份里的全部用户数据（与数据库无关的纯数据）。 */
data class BackupBundle(
    val locations: List<MockLocationItem> = emptyList(),
    val routes: List<MockRouteItem> = emptyList(),
    val wifis: List<MockWifiItem> = emptyList(),
    val targetApps: List<TargetAppItem> = emptyList(),
    val snapshots: List<EnvironmentSnapshot> = emptyList(),
    /** 不在数据库里的设置：校园跑方案、个人步态模板。不计入 [size]。 */
    val extras: BackupExtras = BackupExtras()
) {
    val size: Int get() = locations.size + routes.size + wifis.size + targetApps.size + snapshots.size
}

/**
 * 备份里附带的设置项，空字符串 = 没有。
 * [campusRunPlan] 是 [CampusRunPlan] 的 JSON，导出时去掉 routeId / envSnapshotIds：这两个是本机数据库的 id，
 * 换台设备（或重装后重新导入）就对不上了。
 */
data class BackupExtras(
    val campusRunPlan: String = "",
    val gaitTemplate: String = ""
) {
    val isEmpty: Boolean get() = campusRunPlan.isEmpty() && gaitTemplate.isEmpty()

    companion object {
        /** 从本机设置生成：方案只保留可移植的部分 */
        fun portable(plan: CampusRunPlan?, gaitTemplate: String): BackupExtras = BackupExtras(
            campusRunPlan = plan?.copy(routeId = 0L, envSnapshotIds = emptyList())?.sanitized()?.toJson()?.toString().orEmpty(),
            gaitTemplate = gaitTemplate.takeIf { GaitTemplate.decode(it) != null }.orEmpty()
        )
    }
}

/** 备份里的设置项读写：由 App 接到偏好设置上，单测里可以换成内存实现。 */
interface BackupExtrasStore {
    fun read(): BackupExtras

    /** 只补本机还没有的项，不覆盖已有设置（和条目“只增不改”的合并规则一致） */
    fun fillMissing(incoming: BackupExtras): Int
}

/**
 * 备份 JSON 的编解码，纯 JVM 实现（只依赖 org.json），可直接单测。
 *
 * 格式 `loclab-backup-v2`：`locations` / `routes` / `wifis` / `targetApps` / `snapshots` 五个数组，
 * 外加可选的 `extras` 对象（校园跑方案、个人步态模板；老版本导入时忽略）。
 * v1（1.x 导出）没有 `snapshots`，照常能导入；v2 文件交给 1.x 导入时多出的数组会被忽略。
 * 解码是宽松的：单条记录缺字段或坐标非法只跳过这一条，不让整份备份导入失败。
 */
object BackupJsonCodec {

    const val FORMAT_V1 = "loclab-backup-v1"
    const val FORMAT_V2 = "loclab-backup-v2"

    fun encode(bundle: BackupBundle, exportedAt: Long = System.currentTimeMillis()): String {
        val root = JSONObject()
        root.put("format", FORMAT_V2)
        root.put("exportedAt", exportedAt)

        val locs = JSONArray()
        bundle.locations.forEach { l ->
            locs.put(
                JSONObject()
                    .put("name", l.name)
                    .put("address", l.address)
                    .put("city", l.city)
                    .put("country", l.country)
                    .put("lat", l.latitude)
                    .put("lng", l.longitude)
                    .put("alt", l.altitude)
                    .put("accuracy", l.accuracy.toDouble())
                    .put("pinned", l.pinned)
            )
        }
        root.put("locations", locs)

        val routes = JSONArray()
        bundle.routes.forEach { r ->
            routes.put(
                JSONObject()
                    .put("name", r.name)
                    .put("startName", r.startName)
                    .put("startLat", r.startLat)
                    .put("startLng", r.startLng)
                    .put("endName", r.endName)
                    .put("endLat", r.endLat)
                    .put("endLng", r.endLng)
                    .put("speedMps", r.speedMps.toDouble())
                    .put("repeat", r.repeat)
                    .put("pinned", r.pinned)
                    .put("waypoints", waypointsToJson(r.waypoints))
            )
        }
        root.put("routes", routes)

        val wifis = JSONArray()
        bundle.wifis.forEach { w ->
            wifis.put(
                JSONObject()
                    .put("ssid", w.ssid)
                    .put("bssid", w.bssid)
                    .put("frequency", w.frequency)
                    .put("level", w.level)
                    .put("capabilities", w.capabilities)
                    .put("pinned", w.pinned)
            )
        }
        root.put("wifis", wifis)

        val apps = JSONArray()
        bundle.targetApps.forEach { a ->
            apps.put(JSONObject().put("packageName", a.packageName).put("appName", a.appName))
        }
        root.put("targetApps", apps)

        val snaps = JSONArray()
        bundle.snapshots.forEach { snaps.put(SnapshotCodec.toJson(it)) }
        root.put("snapshots", snaps)

        if (!bundle.extras.isEmpty) {
            val ex = JSONObject()
            if (bundle.extras.campusRunPlan.isNotEmpty()) {
                runCatching { JSONObject(bundle.extras.campusRunPlan) }.getOrNull()?.let { ex.put("campusRunPlan", it) }
            }
            if (bundle.extras.gaitTemplate.isNotEmpty()) ex.put("gaitTemplate", bundle.extras.gaitTemplate)
            root.put("extras", ex)
        }

        return root.toString(2)
    }

    /** 解析备份；根节点不是 JSON 对象时抛 [org.json.JSONException]。 */
    /**
     * 是不是 LocLab 的备份：有 `format = loclab-backup-*`，或者（老文件）至少有一个已知数组。
     * 云同步用它防止把用户选错的别的 JSON 文件当成空备份覆盖掉。
     */
    fun looksLikeBackup(json: String): Boolean {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return false
        if (root.optString("format").startsWith("loclab-backup")) return true
        return listOf("locations", "routes", "wifis", "targetApps", "snapshots").any { root.optJSONArray(it) != null }
    }

    fun decode(json: String): BackupBundle {
        val root = JSONObject(json)
        return BackupBundle(
            locations = root.optJSONArray("locations").objects().mapNotNull(::decodeLocation),
            routes = root.optJSONArray("routes").objects().mapNotNull(::decodeRoute),
            wifis = root.optJSONArray("wifis").objects().mapNotNull(::decodeWifi),
            targetApps = root.optJSONArray("targetApps").objects().mapNotNull(::decodeTargetApp),
            snapshots = root.optJSONArray("snapshots").objects().mapNotNull(SnapshotCodec::fromJson),
            extras = decodeExtras(root.optJSONObject("extras"))
        )
    }

    /** 宽松解析：方案字段非法就按默认值收敛，步态模板校验不过就丢掉 */
    private fun decodeExtras(o: JSONObject?): BackupExtras {
        if (o == null) return BackupExtras()
        val plan = o.optJSONObject("campusRunPlan")?.let { CampusRunPlan.fromJson(it) }
        val gait = o.optString("gaitTemplate", "")
        return BackupExtras.portable(plan, gait)
    }

    // ---------- 路线途经点（数据库列 waypoints_json 也用这套） ----------

    fun encodeWaypoints(points: List<RoutePoint>): String = waypointsToJson(points).toString()

    fun decodeWaypoints(json: String?): List<RoutePoint> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching { waypointsFromJson(JSONArray(json)) }.getOrDefault(emptyList())
    }

    private fun waypointsToJson(points: List<RoutePoint>): JSONArray {
        val arr = JSONArray()
        for (p in points) {
            val obj = JSONObject().put("lat", p.latitude).put("lng", p.longitude)
            if (p.altitude != 0.0) obj.put("alt", p.altitude)
            if (p.speedFactor != 1f) obj.put("v", p.speedFactor.toDouble())
            arr.put(obj)
        }
        return arr
    }

    private fun waypointsFromJson(arr: JSONArray?): List<RoutePoint> =
        arr.objects().mapNotNull { o ->
            val lat = o.coord("lat", 90.0) ?: return@mapNotNull null
            val lng = o.coord("lng", 180.0) ?: return@mapNotNull null
            RoutePoint(lat, lng, o.optDouble("alt", 0.0).finiteOr(0.0), o.optDouble("v", 1.0).finiteOr(1.0).toFloat())
        }

    // ---------- 单条记录 ----------

    private fun decodeLocation(o: JSONObject): MockLocationItem? {
        val lat = o.coord("lat", 90.0) ?: return null
        val lng = o.coord("lng", 180.0) ?: return null
        return MockLocationItem(
            name = o.optString("name").ifBlank { "Imported" },
            address = o.optString("address", ""),
            city = o.optString("city", ""),
            country = o.optString("country", ""),
            latitude = lat,
            longitude = lng,
            altitude = o.optDouble("alt", 0.0).finiteOr(0.0),
            accuracy = o.optDouble("accuracy", 1.2).finiteOr(1.2).toFloat(),
            pinned = o.optBoolean("pinned", false)
        )
    }

    private fun decodeRoute(o: JSONObject): MockRouteItem? {
        val startLat = o.coord("startLat", 90.0) ?: return null
        val startLng = o.coord("startLng", 180.0) ?: return null
        val endLat = o.coord("endLat", 90.0) ?: return null
        val endLng = o.coord("endLng", 180.0) ?: return null
        return MockRouteItem(
            name = o.optString("name").ifBlank { "Imported Route" },
            startName = o.optString("startName").ifBlank { "Start" },
            startLat = startLat,
            startLng = startLng,
            endName = o.optString("endName").ifBlank { "End" },
            endLat = endLat,
            endLng = endLng,
            waypoints = waypointsFromJson(o.optJSONArray("waypoints")),
            speedMps = o.optDouble("speedMps", 5.0).finiteOr(5.0).toFloat(),
            repeat = o.optBoolean("repeat", false),
            pinned = o.optBoolean("pinned", false)
        )
    }

    private fun decodeWifi(o: JSONObject): MockWifiItem? {
        val ssid = o.optString("ssid")
        val bssid = o.optString("bssid")
        if (ssid.isBlank() && bssid.isBlank()) return null
        return MockWifiItem(
            ssid = ssid,
            bssid = bssid,
            frequency = o.optInt("frequency", 2437),
            level = o.optInt("level", -55),
            capabilities = o.optString("capabilities").ifBlank { "[WPA2-PSK-CCMP][ESS]" },
            pinned = o.optBoolean("pinned", false)
        )
    }

    private fun decodeTargetApp(o: JSONObject): TargetAppItem? {
        val pkg = o.optString("packageName").trim()
        if (pkg.isEmpty()) return null
        return TargetAppItem(packageName = pkg, appName = o.optString("appName").ifBlank { pkg })
    }

    // ---------- 合并去重 ----------

    /**
     * 从 [incoming] 里挑出 [existing] 还没有的记录：位置按坐标（约 1 m）+ 名称、路线按名称+起终点、
     * Wi‑Fi 按 SSID+BSSID、目标 App 按包名、快照按名称+坐标+采集时间判重。备份内部的重复也只留第一条。
     */
    fun newItemsOnly(existing: BackupBundle, incoming: BackupBundle): BackupBundle {
        val locKeys = existing.locations.mapTo(HashSet()) { locationKey(it) }
        val routeKeys = existing.routes.mapTo(HashSet()) { routeKey(it) }
        val wifiKeys = existing.wifis.mapTo(HashSet()) { wifiKey(it) }
        val appKeys = existing.targetApps.mapTo(HashSet()) { it.packageName }
        val snapKeys = existing.snapshots.mapTo(HashSet()) { snapshotKey(it) }
        return BackupBundle(
            locations = incoming.locations.filter { locKeys.add(locationKey(it)) },
            routes = incoming.routes.filter { routeKeys.add(routeKey(it)) },
            wifis = incoming.wifis.filter { wifiKeys.add(wifiKey(it)) },
            targetApps = incoming.targetApps.filter { appKeys.add(it.packageName) },
            snapshots = incoming.snapshots.filter { snapKeys.add(snapshotKey(it)) },
            extras = BackupExtras(
                campusRunPlan = incoming.extras.campusRunPlan.takeIf { existing.extras.campusRunPlan.isEmpty() }.orEmpty(),
                gaitTemplate = incoming.extras.gaitTemplate.takeIf { existing.extras.gaitTemplate.isEmpty() }.orEmpty()
            )
        )
    }

    private fun grid(v: Double): Long = Math.round(v * 1e5) // 1e-5° ≈ 1.1 m

    private fun locationKey(l: MockLocationItem) = "${grid(l.latitude)},${grid(l.longitude)},${l.name.trim()}"

    private fun routeKey(r: MockRouteItem) =
        "${r.name.trim()}|${grid(r.startLat)},${grid(r.startLng)}|${grid(r.endLat)},${grid(r.endLng)}|${r.waypoints.size}"

    private fun wifiKey(w: MockWifiItem) = "${w.ssid}|${w.bssid.lowercase()}"

    private fun snapshotKey(s: EnvironmentSnapshot) =
        "${s.label.trim()}|${grid(s.latitude)},${grid(s.longitude)}|${s.createdAt}"

    // ---------- 工具 ----------

    private fun JSONArray?.objects(): List<JSONObject> {
        this ?: return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }

    /** 读一个坐标，缺失、非数字或超出 ±[limit] 都返回 null。 */
    private fun JSONObject.coord(key: String, limit: Double): Double? {
        if (!has(key)) return null
        val v = optDouble(key, Double.NaN)
        return if (v.isFinite() && abs(v) <= limit) v else null
    }

    private fun Double.finiteOr(fallback: Double): Double = if (isFinite()) this else fallback
}
