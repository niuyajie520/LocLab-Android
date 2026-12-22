package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import java.util.Locale

/** 路线导出为 GPX 1.1 轨迹（trk/trkseg/trkpt，带海拔）。纯 JVM。 */
object GpxCodec {

    fun write(name: String, points: List<RoutePoint>, creator: String = "LocLab"): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<gpx version="1.1" creator="""").append(escape(creator))
            .append("""" xmlns="http://www.topografix.com/GPX/1/1">""").append('\n')
        append("  <trk>\n    <name>").append(escape(name)).append("</name>\n    <trkseg>\n")
        points.forEach { p ->
            append("      <trkpt lat=\"").append(fmt(p.latitude)).append("\" lon=\"").append(fmt(p.longitude)).append('"')
            if (p.altitude != 0.0) {
                append("><ele>").append(String.format(Locale.US, "%.1f", p.altitude)).append("</ele></trkpt>\n")
            } else {
                append("/>\n")
            }
        }
        append("    </trkseg>\n  </trk>\n</gpx>\n")
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.7f", v)

    fun escape(s: String): String = buildString(s.length) {
        s.forEach { c ->
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (c.code >= 0x20 || c == '\n' || c == '\t') append(c)
            }
        }
    }
}
