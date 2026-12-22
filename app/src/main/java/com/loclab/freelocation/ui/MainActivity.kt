package com.loclab.freelocation.ui

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.navigation.NavigationView
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.ActivityMainBinding
import com.loclab.freelocation.databinding.DialogRunModeBinding
import com.loclab.freelocation.ui.env.EnvironmentFragment
import com.loclab.freelocation.ui.home.MockLocationFragment
import com.loclab.freelocation.ui.route.MockRouteFragment
import com.loclab.freelocation.ui.settings.RootDiagnosticsActivity
import com.loclab.freelocation.ui.settings.SettingsActivity
import com.loclab.freelocation.ui.settings.SetupGuideActivity
import com.loclab.freelocation.ui.settings.UpdateUi
import com.loclab.freelocation.ui.targeted.MockTargetedFragment
import com.loclab.freelocation.ui.view.ViewCellFragment
import com.loclab.freelocation.ui.view.ViewGpsFragment
import com.loclab.freelocation.ui.view.ViewWifiFragment
import com.loclab.freelocation.ui.wifi.MockWifiFragment
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.loclab.freelocation.ui.ai.AiChatActivity

interface MainFabHandler {
    fun onMainFabClick()
}

class MainActivity : AppCompatActivity(), NavigationView.OnNavigationItemSelectedListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: LocLabApp
    private var currentNavId: Int = R.id.nav_mock_location
    private var appliedSkin: String = ""

    private val exportBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                val res = withContext(AppDispatchers.io) {
                    runCatching {
                        val json = app.repo.exportJson()
                        contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    res.fold({ getString(R.string.msg_export_ok) }, { it.message ?: "Export failed" }),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        app = LocLabApp.from(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)
        applyEdgeToEdgeInsets()

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.setNavigationOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        SkinManager.applyPixelPolishToMain(this, binding, appliedSkin)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        binding.navigationView.setNavigationItemSelectedListener(this)
        binding.fabMain.setOnClickListener {
            val frag = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
            if (frag is MainFabHandler) frag.onMainFabClick()
        }

        updateDrawerModeSubtitle()
        lifecycleScope.launch {
            app.controller.snapshot.collect { updateDrawerModeSubtitle() }
        }

        if (savedInstanceState == null) {
            selectPage(navFromIntent(intent) ?: R.id.nav_mock_location)
            // 第一次打开：先走一遍设置向导，把权限、模拟位置、LSPosed 作用域一次配好
            if (!app.prefs.setupGuideDone) SetupGuideActivity.open(this)
            UpdateUi.maybeShowPostUpdateHint(this)
            UpdateUi.autoCheck(this)
        } else {
            currentNavId = savedInstanceState.getInt(STATE_NAV_ID, R.id.nav_mock_location)
            updateHeaderAndFab(currentNavId)
        }
    }

    /** AI 助手的「在主界面打开」会带上要切到的页面。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        navFromIntent(intent)?.let { selectPage(it) }
    }

    private fun navFromIntent(intent: Intent?): Int? =
        intent?.getIntExtra(EXTRA_NAV, 0)?.takeIf { it != 0 }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_NAV_ID, currentNavId)
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        UpdateUi.resumePendingInstall(this)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main_overflow, menu)
        SkinManager.styleMenuIcons(this, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_run_mode -> {
                showRunModeDialog(onSelected = null)
                true
            }
            R.id.action_root_diagnostics -> {
                startActivity(Intent(this, RootDiagnosticsActivity::class.java))
                true
            }
            R.id.action_setup_guide -> {
                SetupGuideActivity.open(this)
                true
            }
            R.id.action_check_update -> {
                UpdateUi.manualCheck(this)
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            R.id.action_ai_assistant -> {
                startActivity(Intent(this, AiChatActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        binding.drawerLayout.closeDrawer(GravityCompat.START)
        return when (item.itemId) {
            R.id.nav_mock_location,
            R.id.nav_mock_route,
            R.id.nav_mock_wifi,
            R.id.nav_environment,
            R.id.nav_mock_targeted,
            R.id.nav_view_gps,
            R.id.nav_view_cell,
            R.id.nav_view_wifi -> {
                selectPage(item.itemId)
                true
            }
            R.id.nav_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                false
            }
            R.id.nav_ai_assistant -> {
                startActivity(Intent(this, AiChatActivity::class.java))
                false
            }
            R.id.nav_root_diagnostics -> {
                startActivity(Intent(this, RootDiagnosticsActivity::class.java))
                false
            }
            R.id.nav_data_backup -> {
                exportBackupLauncher.launch("loclab-backup.json")
                false
            }
            R.id.nav_share_app -> {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "LocLab v${BuildConfig.VERSION_NAME}")
                }
                startActivity(Intent.createChooser(share, getString(R.string.menu_share_app)))
                false
            }
            else -> false
        }
    }

    /** 切到「模拟定位」页并对当前选中的位置走一遍正常的开始流程（权限、模式检查都照旧）。 */
    fun openLocationAndStart() {
        selectPage(R.id.nav_mock_location, autoStart = true)
    }

    private fun selectPage(navId: Int, autoStart: Boolean = false) {
        currentNavId = navId
        binding.navigationView.setCheckedItem(navId)
        val fragment: Fragment = when (navId) {
            R.id.nav_mock_location -> MockLocationFragment.newInstance(autoStart)
            R.id.nav_mock_route -> MockRouteFragment()
            R.id.nav_mock_wifi -> MockWifiFragment()
            R.id.nav_environment -> EnvironmentFragment()
            R.id.nav_mock_targeted -> MockTargetedFragment()
            R.id.nav_view_gps -> ViewGpsFragment()
            R.id.nav_view_cell -> ViewCellFragment()
            R.id.nav_view_wifi -> ViewWifiFragment()
            else -> MockLocationFragment()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
        updateHeaderAndFab(navId)
    }

    private fun updateHeaderAndFab(navId: Int) {
        val (titleRes, fabIconRes) = when (navId) {
            R.id.nav_mock_location -> R.string.app_name to R.drawable.ic_add
            R.id.nav_mock_route -> R.string.menu_mock_route to R.drawable.ic_add
            R.id.nav_mock_wifi -> R.string.menu_mock_wifi to R.drawable.ic_add
            R.id.nav_environment -> R.string.menu_environment to R.drawable.ic_add
            R.id.nav_mock_targeted -> R.string.menu_mock_targeted to R.drawable.ic_add
            R.id.nav_view_gps -> R.string.menu_gps_location to R.drawable.ic_refresh
            R.id.nav_view_cell -> R.string.menu_nearby_cell to R.drawable.ic_refresh
            R.id.nav_view_wifi -> R.string.menu_nearby_wifi to R.drawable.ic_refresh
            else -> R.string.app_name to R.drawable.ic_add
        }
        binding.tvHeaderTitle.setText(titleRes)
        binding.fabMain.setImageResource(fabIconRes)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseHeaderHeight = binding.headerContainer.layoutParams.height
        val baseToolbarTop = (binding.toolbar.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val baseFragTop = (binding.fragmentContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val baseFragBottomPad = binding.fragmentContainer.paddingBottom
        val baseFabTop = (binding.fabMain.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val baseNavBottomPad = binding.navigationView.paddingBottom
        val navHeader = binding.navigationView.getHeaderView(0)
        val baseNavHeaderTopPad = navHeader?.paddingTop ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            if (baseHeaderHeight > 0) {
                binding.headerContainer.layoutParams = binding.headerContainer.layoutParams.apply {
                    height = baseHeaderHeight + bars.top
                }
            }
            (binding.toolbar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = baseToolbarTop + bars.top
                binding.toolbar.layoutParams = lp
            }
            (binding.fragmentContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = baseFragTop + bars.top
                binding.fragmentContainer.layoutParams = lp
            }
            binding.fragmentContainer.setPadding(
                binding.fragmentContainer.paddingLeft,
                binding.fragmentContainer.paddingTop,
                binding.fragmentContainer.paddingRight,
                baseFragBottomPad + bars.bottom
            )
            (binding.fabMain.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = baseFabTop + bars.top
                binding.fabMain.layoutParams = lp
            }
            binding.navigationView.setPadding(
                binding.navigationView.paddingLeft,
                binding.navigationView.paddingTop,
                binding.navigationView.paddingRight,
                baseNavBottomPad + bars.bottom
            )
            navHeader?.setPadding(
                navHeader.paddingLeft,
                baseNavHeaderTopPad + bars.top,
                navHeader.paddingRight,
                navHeader.paddingBottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.drawerLayout)
    }

    private fun updateDrawerModeSubtitle() {
        val header = binding.navigationView.getHeaderView(0) ?: return
        val tv = header.findViewById<TextView>(R.id.tvDrawerMode) ?: return
        tv.text = when (app.prefs.runMode) {
            RunMode.ROOT -> "ROOT"
            RunMode.NOROOT -> "NOROOT"
            null -> getString(R.string.app_subtitle)
        }
    }

    fun showRunModeDialog(onSelected: ((RunMode) -> Unit)?) {
        val dialogBinding = DialogRunModeBinding.inflate(layoutInflater)
        if (app.prefs.runMode == RunMode.ROOT) dialogBinding.rbRoot.isChecked = true
        else dialogBinding.rbNoRoot.isChecked = true

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_run_mode_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val mode = if (dialogBinding.rbRoot.isChecked) RunMode.ROOT else RunMode.NOROOT
                app.controller.setRunMode(mode)
                updateDrawerModeSubtitle()
                Toast.makeText(this, getString(R.string.msg_mode_switched, mode.name), Toast.LENGTH_SHORT).show()
                onSelected?.invoke(mode)
            }
            .show()
    }

    companion object {
        private const val STATE_NAV_ID = "nav_id"
        const val EXTRA_NAV = "nav"
    }
}
