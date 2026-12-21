package com.loclab.freelocation.ui.settings

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.databinding.ActivitySettingsBinding
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.DiagnosticLogger
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            val app = LocLabApp.from(requireContext())
            lifecycleScope.launch {
                val res = withContext(AppDispatchers.io) {
                    runCatching {
                        val json = app.db.exportAllToJson()
                        requireContext().contentResolver.openOutputStream(uri)?.use {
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
            lifecycleScope.launch {
                val res = withContext(AppDispatchers.io) {
                    runCatching {
                        val text = requireContext().contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.readText().orEmpty()
                        app.db.importAllFromJson(text, app.prefs.historySize)
                    }
                }
                if (!isAdded) return@launch
                res.onSuccess { count ->
                    app.controller.refreshTargetedCount()
                    Toast.makeText(requireContext(), getString(R.string.msg_import_backup_ok, count), Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(requireContext(), it.message ?: "Import failed", Toast.LENGTH_SHORT).show()
                }
            }
        }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = LocLabPrefs.PREFS_NAME
        setPreferencesFromResource(R.xml.preferences, rootKey)

        val app = LocLabApp.from(requireContext())

        findPreference<ListPreference>(LocLabPrefs.KEY_LANGUAGE)?.setOnPreferenceChangeListener { _, newValue ->
            app.applyLanguage(newValue.toString())
            true
        }

        findPreference<ListPreference>(LocLabPrefs.KEY_THEME_MODE)?.setOnPreferenceChangeListener { _, newValue ->
            app.applyTheme(newValue.toString())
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
        updateCustomTileVisibility(defaultMapPref?.value ?: app.prefs.defaultMap)
        defaultMapPref?.setOnPreferenceChangeListener { _, newValue ->
            updateCustomTileVisibility(newValue.toString())
            true
        }

        findPreference<Preference>("version_info")?.summary =
            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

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

        findPreference<Preference>("open_root_diag")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), RootDiagnosticsActivity::class.java))
            true
        }

        findPreference<Preference>("clearEnv")?.setOnPreferenceClickListener {
            app.controller.cleanupEnvironment()
            Toast.makeText(requireContext(), R.string.msg_env_cleaned, Toast.LENGTH_SHORT).show()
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
}
