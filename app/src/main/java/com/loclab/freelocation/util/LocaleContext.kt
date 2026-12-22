package com.loclab.freelocation.util

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate

/**
 * AppCompat 的应用内语言只作用于 Activity；Android 12 及以下，Service 里的通知和 Toast 仍是系统语言。
 * 服务在 attachBaseContext 里用它包一层，通知文字就和界面语言一致了。13+ 由系统处理，原样返回。
 */
object LocaleContext {
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return base
        val locale = locales[0] ?: return base
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }
}
