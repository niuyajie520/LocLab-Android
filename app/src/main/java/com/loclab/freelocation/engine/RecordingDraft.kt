package com.loclab.freelocation.engine

import android.content.Context
import com.loclab.freelocation.data.model.RoutePoint
import org.json.JSONArray
import java.io.File

/**
 * 录制轨迹的草稿：录制中定期把已抽稀的点写到私有目录，进程被杀或断电后还能找回，
 * 正常停止并存成路线后删除。
 */
object RecordingDraft {

    private const val FILE = "route_record_draft.json"

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    fun write(context: Context, points: List<RoutePoint>) {
        if (points.size < 2) return
        val arr = JSONArray()
        points.forEach { p -> arr.put(JSONArray().put(p.latitude).put(p.longitude).put(p.altitude)) }
        val f = file(context)
        val tmp = File(f.parentFile, "$FILE.tmp")
        runCatching {
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun read(context: Context): List<RoutePoint>? {
        val f = file(context)
        if (!f.exists()) return null
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val p = arr.optJSONArray(i) ?: return@mapNotNull null
                val lat = p.optDouble(0, Double.NaN)
                val lng = p.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lng.isFinite()) null else RoutePoint(lat, lng, p.optDouble(2, 0.0).takeIf { it.isFinite() } ?: 0.0)
            }
        }.getOrNull()?.takeIf { it.size >= 2 }
    }

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
