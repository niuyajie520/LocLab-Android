package com.loclab.freelocation.ui.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.loclab.freelocation.R
import com.loclab.freelocation.ui.SkinManager

/**
 * 设置列表：同一分类下连续的条目拼成一张圆角卡片，分类标题留在卡片外面。
 * 背景直接换在条目上，按下时的水波纹也跟着圆角走。
 */
internal class PreferenceCardDecoration(context: Context) : RecyclerView.ItemDecoration() {

    private val density = context.resources.displayMetrics.density
    private val side = (16 * density).toInt()
    private val gap = (12 * density).toInt()
    private val radius = 24f * density
    private val cardColor = SkinManager.resolveColor(context, R.attr.loclabCardBg, R.color.cardBackground)
    private val ripple = ColorStateList.valueOf(
        MaterialColors.compositeARGBWithAlpha(
            SkinManager.resolveColor(context, R.attr.loclabTextStrong, R.color.textStrong), RIPPLE_ALPHA
        )
    )

    private fun isRow(parent: RecyclerView, position: Int): Boolean {
        val adapter = parent.adapter as? PreferenceGroupAdapter ?: return false
        if (position !in 0 until adapter.itemCount) return false
        return adapter.getItem(position) !is PreferenceCategory
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        outRect.left = side
        outRect.right = side
        val pos = parent.getChildAdapterPosition(view)
        if (!isRow(parent, pos)) return
        val first = !isRow(parent, pos - 1)
        val last = !isRow(parent, pos + 1)
        if (last) outRect.bottom = gap
        val shape = (if (first) 1 else 0) + (if (last) 2 else 0)
        // Preference 重新绑定时会换回默认背景，所以同时比对背景对象
        val applied = view.getTag(R.id.tag_pref_card) as? Pair<*, *>
        if (applied?.first == shape && applied.second === view.background) return
        val bg = rowBackground(if (first) radius else 0f, if (last) radius else 0f)
        view.background = bg
        view.setTag(R.id.tag_pref_card, shape to bg)
    }

    private fun rowBackground(top: Float, bottom: Float) = RippleDrawable(
        ripple,
        GradientDrawable().apply {
            setColor(cardColor)
            cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
        },
        null
    )

    private companion object {
        const val RIPPLE_ALPHA = 28
    }
}
