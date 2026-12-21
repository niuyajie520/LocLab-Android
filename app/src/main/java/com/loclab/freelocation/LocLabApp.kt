package com.loclab.freelocation

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.loclab.freelocation.data.store.LocLabDatabase
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.engine.MockEngineController
import com.loclab.freelocation.util.AppIconCache
import com.loclab.freelocation.util.DiagnosticLogger
import com.loclab.freelocation.util.OsmHelper
import com.loclab.freelocation.util.TileHttp

class LocLabApp : Application() {

    lateinit var prefs: LocLabPrefs
        private set
    lateinit var db: LocLabDatabase
        private set
    lateinit var controller: MockEngineController
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = LocLabPrefs(this)
        db = LocLabDatabase(this)
        controller = MockEngineController(this, prefs, db)

        applyTheme(prefs.themeMode)
        applyLanguage(prefs.defaultLanguage)
        if (prefs.logcatEnabled) {
            DiagnosticLogger.start(this)
        }
        // Open TLS/HTTP2 connections to the AMap tile hosts while the UI is still inflating,
        // so the first map screen does not pay DNS + handshake for every tile.
        OsmHelper.ensureInitialized(this)
        TileHttp.prewarm(prefs.defaultMap)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            AppIconCache.clear()
            OsmHelper.trimMemory()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppIconCache.clear()
        OsmHelper.trimMemory()
    }

    fun applyTheme(mode: String) {
        val nightMode = when (mode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    fun applyLanguage(langCode: String) {
        val locales = when (langCode) {
            "en" -> LocaleListCompat.forLanguageTags("en")
            "zh" -> LocaleListCompat.forLanguageTags("zh-CN")
            else -> LocaleListCompat.getEmptyLocaleList()
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }

    companion object {
        lateinit var instance: LocLabApp
            private set

        fun from(context: Context): LocLabApp = context.applicationContext as LocLabApp
    }
}
