package com.loclab.freelocation.ui.map

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.util.GeocoderService

/** 首页地图和选点页共用的小功能。 */
internal object MapPicking {
    private val POSTAL_SUFFIX = Regex("""\s*邮政编码[:：]\s*\d+""")

    /** 坐标对应的地址，查不到时返回空串。系统地理编码会把邮编拼在后面，当名字用太啰嗦，去掉。 */
    suspend fun addressOf(context: Context, lat: Double, lng: Double): String =
        GeocoderService.reverseGeocode(context, lat, lng)?.first.orEmpty().replace(POSTAL_SUFFIX, "").trim()

    fun showLayerDialog(context: Context, onChanged: () -> Unit) {
        val values = context.resources.getStringArray(R.array.map_values)
        val prefs = LocLabApp.from(context).prefs
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.action_map_layer)
            .setSingleChoiceItems(
                context.resources.getStringArray(R.array.map_entries),
                values.indexOf(prefs.defaultMapSetting).coerceAtLeast(0)
            ) { dialog, which ->
                values.getOrNull(which)?.let {
                    prefs.defaultMap = it
                    onChanged()
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
