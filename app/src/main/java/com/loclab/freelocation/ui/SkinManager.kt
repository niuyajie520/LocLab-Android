package com.loclab.freelocation.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.view.Menu
import android.widget.ImageView
import androidx.annotation.AttrRes
import androidx.annotation.ColorRes
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.MenuItemCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.shape.ShapeAppearanceModel
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.databinding.ActivityMainBinding

object SkinManager {

    fun isPixelSkin(skin: String): Boolean =
        skin == LocLabPrefs.SKIN_PIXEL || skin == LocLabPrefs.SKIN_PIXEL_DYNAMIC

    fun themeResId(skin: String): Int =
        if (isPixelSkin(skin)) R.style.Theme_LocLab_Pixel else R.style.Theme_LocLab

    fun applyToActivity(activity: Activity): String {
        val skin = LocLabApp.from(activity).prefs.appSkin
        activity.setTheme(themeResId(skin))
        if (skin == LocLabPrefs.SKIN_PIXEL_DYNAMIC) {
            DynamicColors.applyToActivityIfAvailable(activity)
        }
        return skin
    }

    fun resolveColor(context: Context, @AttrRes attr: Int, @ColorRes fallback: Int): Int =
        MaterialColors.getColor(context, attr, ContextCompat.getColor(context, fallback))

    fun applySystemBarAppearance(activity: Activity, skin: String) {
        val isNight = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val pixel = isPixelSkin(skin)
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = pixel && !isNight
        controller.isAppearanceLightNavigationBars = pixel && !isNight
        @Suppress("DEPRECATION")
        run {
            activity.window.statusBarColor = if (pixel) {
                resolveColor(activity, R.attr.loclabHeaderBg, R.color.colorPrimaryDark)
            } else {
                ContextCompat.getColor(activity, R.color.colorPrimaryDark)
            }
            activity.window.navigationBarColor = if (pixel) {
                resolveColor(activity, R.attr.loclabWindowBg, R.color.black)
            } else {
                ContextCompat.getColor(activity, R.color.black)
            }
        }
    }

    fun styleToolbar(toolbar: Toolbar) {
        val tint = resolveColor(toolbar.context, R.attr.loclabHeaderText, R.color.white)
        val subTint = resolveColor(toolbar.context, R.attr.loclabHeaderSubText, R.color.textHeaderMuted)
        toolbar.setTitleTextColor(tint)
        toolbar.setSubtitleTextColor(subTint)
        toolbar.navigationIcon?.let { d ->
            val w = DrawableCompat.wrap(d.mutate())
            DrawableCompat.setTint(w, tint)
            toolbar.navigationIcon = w
        }
        toolbar.overflowIcon?.let { d ->
            val w = DrawableCompat.wrap(d.mutate())
            DrawableCompat.setTint(w, tint)
            toolbar.overflowIcon = w
        }
        styleMenuIcons(toolbar.context, toolbar.menu)
    }

    fun styleMenuIcons(context: Context, menu: Menu?) {
        menu ?: return
        val tint = resolveColor(context, R.attr.loclabHeaderText, R.color.white)
        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            item.icon?.let { d ->
                val w = DrawableCompat.wrap(d.mutate())
                DrawableCompat.setTint(w, tint)
                item.icon = w
            }
            MenuItemCompat.setIconTintList(item, ColorStateList.valueOf(tint))
        }
    }

    fun applyPixelPolishToMain(activity: MainActivity, binding: ActivityMainBinding, skin: String) {
        val pixel = isPixelSkin(skin)
        val density = activity.resources.displayMetrics.density
        binding.ivHeaderWatermark.isVisible = !pixel
        if (pixel) {
            binding.fabMain.shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setAllCornerSizes(16f * density)
                .build()
            binding.fabMain.compatElevation = 2f * density
            binding.tvHeaderTitle.setTextColor(
                resolveColor(activity, R.attr.loclabHeaderText, R.color.white)
            )
            binding.headerContainer.setBackgroundColor(
                resolveColor(activity, R.attr.loclabHeaderBg, R.color.colorPrimary)
            )
            binding.toolbar.setBackgroundColor(Color.TRANSPARENT)
        }
        binding.navigationView.getHeaderView(0)?.let { header ->
            header.findViewById<ImageView>(android.R.id.icon)?.isVisible = true
        }
        styleToolbar(binding.toolbar)
    }
}
