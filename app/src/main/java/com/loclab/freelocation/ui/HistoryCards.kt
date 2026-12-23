package com.loclab.freelocation.ui

import androidx.core.view.ViewCompat
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.ItemHistoryCardBinding

/** 历史列表里标出当前目标：主色描边，并告诉读屏软件「已选中」。位置、路线、Wi-Fi 三个列表共用。 */
fun ItemHistoryCardBinding.markSelected(selected: Boolean) {
    val ctx = root.context
    root.strokeColor =
        if (selected) SkinManager.resolveColor(ctx, R.attr.loclabPrimary, R.color.colorPrimary)
        else SkinManager.resolveColor(ctx, R.attr.loclabDivider, R.color.divider)
    root.strokeWidth = ((if (selected) 2f else 1f) * ctx.resources.displayMetrics.density).toInt()
    ViewCompat.setStateDescription(root, if (selected) ctx.getString(R.string.label_selected) else null)
}
