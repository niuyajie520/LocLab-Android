package com.loclab.freelocation.ui.nav

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.view.isVisible
import com.google.android.material.card.MaterialCardView
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.ItemNavRowBinding
import com.loclab.freelocation.ui.SkinManager

/** 「工具」「我的」两页共用的分组列表：小标题 + 圆角卡片 + 若干行。 */
internal class NavSection(private val card: LinearLayout, private val inflater: LayoutInflater) {

    fun row(
        @DrawableRes icon: Int,
        title: CharSequence,
        summary: CharSequence? = null,
        chevron: Boolean = true,
        onClick: () -> Unit
    ): ItemNavRowBinding {
        if (card.childCount > 0) card.addView(divider())
        val b = ItemNavRowBinding.inflate(inflater, card, false)
        b.ivRowIcon.setImageResource(icon)
        b.tvRowTitle.text = title
        setSummary(b, summary)
        b.ivRowChevron.isVisible = chevron
        b.root.setOnClickListener { onClick() }
        card.addView(b.root)
        return b
    }

    private fun divider(): View = View(card.context).apply {
        val density = resources.displayMetrics.density
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * density).toInt().coerceAtLeast(1)).apply {
            marginStart = (56 * density).toInt()
        }
        setBackgroundColor(SkinManager.resolveColor(context, R.attr.loclabDivider, R.color.textMuted))
    }

    companion object {
        private fun themeDimension(ctx: android.content.Context, attr: Int, fallback: Float): Float {
            val tv = android.util.TypedValue()
            if (!ctx.theme.resolveAttribute(attr, tv, true)) return fallback
            return if (tv.type == android.util.TypedValue.TYPE_DIMENSION) tv.getDimension(ctx.resources.displayMetrics) else fallback
        }

        fun setSummary(b: ItemNavRowBinding, summary: CharSequence?) {
            b.tvRowSummary.text = summary
            b.tvRowSummary.isVisible = !summary.isNullOrBlank()
        }

        fun add(container: LinearLayout, inflater: LayoutInflater, header: CharSequence?): NavSection {
            val ctx = container.context
            val density = ctx.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            if (header != null) {
                container.addView(TextView(ctx).apply {
                    text = header
                    textSize = 13f
                    setTextColor(SkinManager.resolveColor(ctx, R.attr.loclabTextMuted, R.color.textMuted))
                    setPadding(dp(16), dp(14), dp(16), dp(6))
                })
            }
            val card = MaterialCardView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(12); marginEnd = dp(12)
                }
                radius = themeDimension(ctx, R.attr.loclabCardRadius, dp(12).toFloat())
                cardElevation = themeDimension(ctx, R.attr.loclabCardElevation, 0f)
                setCardBackgroundColor(SkinManager.resolveColor(ctx, R.attr.loclabCardBg, R.color.white))
                strokeWidth = 0
            }
            val inner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            card.addView(inner)
            container.addView(card)
            return NavSection(inner, inflater)
        }
    }
}
