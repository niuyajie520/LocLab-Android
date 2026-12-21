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

        applyLanguage(prefs.defaultLanguage)
        if (prefs.logcatEnabled) {
            DiagnosticLogger.start(this)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            AppIconCache.clear()
            OsmHelper.trimMemory()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppIconCache.clear()
        OsmHelper.trimMemory()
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
