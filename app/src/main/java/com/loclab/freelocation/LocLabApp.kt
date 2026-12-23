package com.loclab.freelocation

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.loclab.freelocation.cell.CellTowerResolver
import com.loclab.freelocation.data.store.LocLabDatabase
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.data.store.LocLabRepository
import com.loclab.freelocation.engine.MockEngineController
import com.loclab.freelocation.env.ActiveEnvironment
import com.loclab.freelocation.util.BugReport
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.AppIconCache
import com.loclab.freelocation.util.DiagnosticLogger
import com.loclab.freelocation.util.LanguageTags
import com.loclab.freelocation.util.MapTileSources
import com.loclab.freelocation.util.TileHttp
import kotlinx.coroutines.launch

class LocLabApp : Application() {

    lateinit var prefs: LocLabPrefs
        private set
    lateinit var db: LocLabDatabase
        private set
    lateinit var repo: LocLabRepository
        private set
    lateinit var controller: MockEngineController
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = LocLabPrefs(this)
        db = LocLabDatabase(this)
        repo = LocLabRepository(db, prefs.backupExtras) { prefs.historySize }
        controller = MockEngineController(this, prefs, db)

        applyTheme(prefs.themeMode)
        migrateLegacyLanguage()
        if (prefs.logcatEnabled) {
            DiagnosticLogger.start(this)
        }
        BugReport.recordCrashes(this)
        // Open TLS/HTTP2 connections to the AMap tile hosts while the UI is still inflating,
        // so the first map screen does not pay DNS + handshake for every tile.
        MapTileSources.ensureInitialized(this)
        TileHttp.prewarm(prefs.defaultMap)
        restoreActiveEnvironment()
        CellTowerResolver.init(this)
        // Global tactile spring click animations for XML/View icons, buttons, and cards
        com.loclab.freelocation.ui.UiMotion.install(this)
        // 回收站里超过 7 天的条目彻底删除（IO 线程，不影响启动）
        AppDispatchers.appScope.launch { runCatching { repo.purgeExpiredTrash() } }
    }

    /** 进程重启（比如开机自动恢复模拟）后，把上次套用的环境快照读回内存。 */
    private fun restoreActiveEnvironment() {
        val id = prefs.activeSnapshotId
        if (id <= 0L) return
        AppDispatchers.appScope.launch {
            val snap = repo.snapshot(id)
            if (snap == null) prefs.activeSnapshotId = -1L
            if (ActiveEnvironment.get() == null) ActiveEnvironment.set(snap)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            AppIconCache.clear()
            MapTileSources.trimMemory()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppIconCache.clear()
        MapTileSources.trimMemory()
    }

    fun applyTheme(mode: String) {
        val nightMode = when (mode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    /**
     * 应用内语言：交给 AppCompat 保存（Android 12 及以下用 AppLocalesMetadataHolderService，
     * 13+ 由系统保存，用户也可以在系统「应用语言」里改），这里只负责设置，不在每次启动时覆盖。
     */
    fun applyLanguage(langCode: String) {
        prefs.defaultLanguage = langCode
        AppCompatDelegate.setApplicationLocales(LanguageTags.toLocales(langCode))
    }

    /** 当前实际生效的应用内语言（可能是用户在系统设置里改的），用于设置页显示。 */
    fun currentLanguage(): String = LanguageTags.fromLocales(AppCompatDelegate.getApplicationLocales())

    /** 2.0 以前语言只记在 prefs 里、每次启动重新设置；升级后把它交给 AppCompat 保存一次即可。 */
    private fun migrateLegacyLanguage() {
        if (prefs.languageMigrated) return
        prefs.languageMigrated = true
        val legacy = prefs.defaultLanguage
        if (legacy != LanguageTags.AUTO) AppCompatDelegate.setApplicationLocales(LanguageTags.toLocales(legacy))
    }

    companion object {
        lateinit var instance: LocLabApp
            private set

        fun from(context: Context): LocLabApp = context.applicationContext as LocLabApp
    }
}
