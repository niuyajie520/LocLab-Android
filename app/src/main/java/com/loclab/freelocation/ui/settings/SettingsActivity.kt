package com.loclab.freelocation.ui.settings

import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import com.loclab.freelocation.util.AppUpdater
import android.net.Uri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.databinding.ActivitySettingsBinding
import com.loclab.freelocation.device.DevicePresets
import com.loclab.freelocation.device.DeviceProfile
import com.loclab.freelocation.device.DeviceProfileStore
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.ui.sync.CellDataActivity
import com.loclab.freelocation.ui.sync.CloudSyncActivity
import com.loclab.freelocation.ui.sync.TrashActivity
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.CacheCategory
import com.loclab.freelocation.util.CacheManager
import com.loclab.freelocation.util.BugReport
import com.loclab.freelocation.util.DiagnosticLogger
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var appliedSkin: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)
        SkinManager.styleToolbar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { finish() }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
    }

    override fun onResume() {
        super.onResume()
        if (LocLabApp.from(this).prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        UpdateUi.resumePendingInstall(this)
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            val app = LocLabApp.from(requireContext())
            val resolver = requireContext().applicationContext.contentResolver
            lifecycleScope.launch {
                val res = withContext(AppDispatchers.io) {
                    runCatching {
                        val json = app.repo.exportJson()
                        resolver.openOutputStream(uri)?.use {
                            it.write(json.toByteArray(Charsets.UTF_8))
                        }
                    }
                }
                if (!isAdded) return@launch
                Toast.makeText(
                    requireContext(),
                    res.fold({ getString(R.string.msg_export_ok) }, { it.message ?: "Export failed" }),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val app = LocLabApp.from(requireContext())
            val resolver = requireContext().applicationContext.contentResolver
            lifecycleScope.launch {
                val res = withContext(AppDispatchers.io) {
                    runCatching {
                        val text = resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                        app.repo.importJson(text)
                    }
                }
                if (!isAdded) return@launch
                res.onSuccess { r ->
                    app.controller.refreshTargetedCount()
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.msg_import_backup_result, r.added, r.skipped),
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure {
                    Toast.makeText(requireContext(), it.message ?: "Import failed", Toast.LENGTH_SHORT).show()
                }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setDivider(null)
        listView.addItemDecoration(PreferenceCardDecoration(requireContext()))
        listView.clipToPadding = false
        listView.setPadding(0, 0, 0, (24 * resources.displayMetrics.density).toInt())
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = LocLabPrefs.PREFS_NAME
        setPreferencesFromResource(R.xml.preferences, rootKey)
        clearIconSpace(preferenceScreen)

        val app = LocLabApp.from(requireContext())

        findPreference<ListPreference>(LocLabPrefs.KEY_LANGUAGE)?.apply {
            // 用户可能在系统「应用语言」里改过，以实际生效的为准
            value = app.currentLanguage()
            setOnPreferenceChangeListener { _, newValue ->
                app.applyLanguage(newValue.toString())
                true
            }
        }

        findPreference<ListPreference>(LocLabPrefs.KEY_THEME_MODE)?.setOnPreferenceChangeListener { _, newValue ->
            app.applyTheme(newValue.toString())
            true
        }

        findPreference<ListPreference>(LocLabPrefs.KEY_APP_SKIN)?.setOnPreferenceChangeListener { _, newValue ->
            val next = newValue.toString()
            if (next != app.prefs.appSkin) {
                app.prefs.appSkin = next
                activity?.recreate()
            }
            true
        }

        // 这几个开关改了要立即写进桥接配置，正在模拟时马上生效
        listOf(
            LocLabPrefs.KEY_MOCK_BAROMETER,
            LocLabPrefs.KEY_MOCK_BLUETOOTH,
            LocLabPrefs.KEY_MOCK_ACCEL,
            LocLabPrefs.KEY_HIDE_VPN
        ).forEach { key ->
            findPreference<SwitchPreferenceCompat>(key)?.setOnPreferenceChangeListener { _, _ ->
                view?.post { app.controller.onCellConfigChanged() }
                true
            }
        }

        findPreference<ListPreference>(LocLabPrefs.KEY_ACCEL_POSE)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { app.controller.onCellConfigChanged() }
            true
        }

        findPreference<ListPreference>(LocLabPrefs.KEY_CHINA_CELL_CARRIER)?.setOnPreferenceChangeListener { _, newValue ->
            app.prefs.chinaCellCarrier = newValue.toString()
            app.controller.onCellConfigChanged()
            true
        }

        val customTilePref = findPreference<EditTextPreference>(LocLabPrefs.KEY_CUSTOM_TILE_URL)
        val defaultMapPref = findPreference<ListPreference>(LocLabPrefs.KEY_DEFAULT_MAP)
        fun updateCustomTileVisibility(mapKey: String?) {
            customTilePref?.isVisible = mapKey == "custom"
        }
        updateCustomTileVisibility(defaultMapPref?.value ?: app.prefs.defaultMapSetting)
        defaultMapPref?.setOnPreferenceChangeListener { _, newValue ->
            updateCustomTileVisibility(newValue.toString())
            true
        }

        findPreference<Preference>("version_info")?.summary =
            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        findPreference<Preference>("share_app")?.setOnPreferenceClickListener {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "LocLab v${BuildConfig.VERSION_NAME}\n${AppUpdater.RELEASES_URL}")
            }
            startActivity(Intent.createChooser(share, getString(R.string.menu_share_app)))
            true
        }
        findPreference<Preference>("open_repo")?.setOnPreferenceClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${AppUpdater.REPO}"))) }
            true
        }
        findPreference<Preference>("check_update")?.setOnPreferenceClickListener {
            (activity as? AppCompatActivity)?.let { UpdateUi.manualCheck(it) }
            true
        }

        findPreference<SwitchPreferenceCompat>(LocLabPrefs.KEY_LOGCAT_ENABLED)?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true) DiagnosticLogger.start(requireContext())
            else DiagnosticLogger.stop()
            true
        }

        findPreference<Preference>("selinux_status")?.let { pref ->
            lifecycleScope.launch {
                val mode = withContext(AppDispatchers.io) { RootShell.getSelinuxMode() }
                if (isAdded) pref.summary = mode
            }
        }

        findPreference<Preference>("device_model")?.let { pref ->
            fun refresh() {
                pref.summary = DeviceProfileStore.current(requireContext())?.let { "${it.name} (${it.model})" }
                    ?: getString(R.string.pref_device_model_summary)
            }
            refresh()
            pref.setOnPreferenceClickListener {
                val ctx = requireContext()
                val now = DeviceProfileStore.current(ctx)
                val choices: List<DeviceProfile?> =
                    (listOf<DeviceProfile?>(null) + DevicePresets.all + DeviceProfileStore.learned(ctx) + now).distinct()
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.pref_device_model)
                    .setSingleChoiceItems(
                        choices.map { it?.name ?: getString(R.string.device_model_real) }.toTypedArray(),
                        choices.indexOf(now)
                    ) { dialog, which ->
                        val saved = DeviceProfileStore.save(ctx, choices[which])
                        Toast.makeText(ctx, if (saved) R.string.msg_device_model_saved else R.string.msg_device_model_failed, Toast.LENGTH_LONG).show()
                        refresh()
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
                true
            }
        }

        findPreference<Preference>("cell_database")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), CellDataActivity::class.java))
            true
        }
        findPreference<Preference>("cloud_sync")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), CloudSyncActivity::class.java))
            true
        }
        findPreference<Preference>("trash")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), TrashActivity::class.java))
            true
        }

        findPreference<Preference>("bug_report")?.setOnPreferenceClickListener {
            val ctx = requireContext()
            lifecycleScope.launch {
                val text = BugReport.build(ctx) + "\n源码：https://github.com/${AppUpdater.REPO}（先读 AGENTS.md）\n"
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("LocLab", text))
                Toast.makeText(ctx, R.string.msg_bug_report_copied, Toast.LENGTH_LONG).show()
            }
            true
        }
        findPreference<Preference>("open_root_diag")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), RootDiagnosticsActivity::class.java))
            true
        }

        findPreference<Preference>("clearEnv")?.setOnPreferenceClickListener {
            app.controller.cleanupEnvironment()
            Toast.makeText(requireContext(), R.string.msg_env_cleaned, Toast.LENGTH_SHORT).show()
            true
        }

        val clearCachePref = findPreference<Preference>("clear_cache")
        fun refreshCacheSummary() {
            val ctx = context ?: return
            lifecycleScope.launch {
                val stats = CacheManager.measure(ctx)
                if (!isAdded) return@launch
                clearCachePref?.summary = getString(
                    R.string.pref_clear_cache_summary_fmt,
                    CacheManager.formatBytes(stats.mapTilesBytes),
                    CacheManager.formatBytes(stats.logsAndTempBytes),
                    stats.historyCount
                )
            }
        }
        refreshCacheSummary()
        clearCachePref?.setOnPreferenceClickListener {
            val ctx = requireContext()
            lifecycleScope.launch {
                val stats = CacheManager.measure(ctx)
                if (!isAdded) return@launch
                val categories = arrayOf(
                    CacheCategory.MAP_TILES,
                    CacheCategory.LOGS_AND_TEMP,
                    CacheCategory.SAVED_HISTORY,
                    CacheCategory.USAGE_TRACES
                )
                val labels = arrayOf<CharSequence>(
                    getString(R.string.cache_cat_map_tiles, CacheManager.formatBytes(stats.mapTilesBytes)),
                    getString(R.string.cache_cat_logs_temp, CacheManager.formatBytes(stats.logsAndTempBytes)),
                    getString(R.string.cache_cat_history, stats.historyCount),
                    getString(R.string.cache_cat_traces)
                )
                val checked = booleanArrayOf(true, true, false, false)
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.pref_clear_cache)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_clear_selected) { _, _ ->
                        val selected = categories.filterIndexed { i, _ -> checked[i] }.toSet()
                        if (selected.isEmpty()) {
                            Toast.makeText(ctx, R.string.msg_select_at_least_one, Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        lifecycleScope.launch {
                            val count = CacheManager.clear(ctx, selected)
                            if (!isAdded) return@launch
                            Toast.makeText(ctx, getString(R.string.msg_cache_cleared, count), Toast.LENGTH_SHORT).show()
                            refreshCacheSummary()
                        }
                    }
                    .show()
            }
            true
        }

        findPreference<Preference>("data_export")?.setOnPreferenceClickListener {
            exportLauncher.launch("loclab-backup.json")
            true
        }

        findPreference<Preference>("data_import")?.setOnPreferenceClickListener {
            importLauncher.launch(arrayOf("application/json", "*/*"))
            true
        }
    }

    private fun clearIconSpace(group: PreferenceGroup) {
        group.isIconSpaceReserved = false
        for (i in 0 until group.preferenceCount) {
            val pref = group.getPreference(i)
            pref.isIconSpaceReserved = false
            if (pref is PreferenceGroup) {
                clearIconSpace(pref)
            }
        }
    }
}
