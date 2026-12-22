package com.loclab.freelocation.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.navigation.NavigationView
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.ActivityMainBinding
import com.loclab.freelocation.databinding.DialogRunModeBinding
import com.loclab.freelocation.ui.ai.AiChatActivity
import com.loclab.freelocation.ui.env.EnvironmentFragment
import com.loclab.freelocation.ui.home.MockLocationFragment
import com.loclab.freelocation.ui.route.MockRouteFragment
import com.loclab.freelocation.ui.run.CampusRunActivity
import com.loclab.freelocation.ui.settings.RootDiagnosticsActivity
import com.loclab.freelocation.ui.settings.SettingsActivity
import com.loclab.freelocation.ui.settings.SetupGuideActivity
import com.loclab.freelocation.ui.settings.UpdateUi
import com.loclab.freelocation.ui.sync.CellDataActivity
import com.loclab.freelocation.ui.sync.CloudSyncActivity
import com.loclab.freelocation.ui.sync.TrashActivity
import com.loclab.freelocation.ui.targeted.MockTargetedFragment
import com.loclab.freelocation.ui.view.ViewCellFragment
import com.loclab.freelocation.ui.view.ViewGpsFragment
import com.loclab.freelocation.ui.view.ViewWifiFragment
import com.loclab.freelocation.ui.wifi.MockWifiFragment
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.AppUpdater
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

interface MainFabHandler {
    fun onMainFabClick()
}

class MainActivity : AppCompatActivity(), NavigationView.OnNavigationItemSelectedListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: LocLabApp
    private var currentPage: Int = R.id.nav_mock_location
    private var lastFabIconRes: Int = 0
    private var appliedSkin: String = ""

    private var tvDrawerMode: TextView? = null
    private var tvDrawerStatus: TextView? = null
    private var dotDrawerStatus: View? = null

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

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.setNavigationOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.navigationView.setNavigationItemSelectedListener(this)
        bindDrawerHeader()
        SkinManager.applyPixelPolishToMain(this, binding, appliedSkin)
        applyEdgeToEdgeInsets()

        binding.fabMain.setOnClickListener {
            val frag = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
            if (frag is MainFabHandler) frag.onMainFabClick()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) ->
                        binding.drawerLayout.closeDrawer(GravityCompat.START)
                    currentPage != R.id.nav_mock_location ->
                        selectPage(R.id.nav_mock_location)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        lifecycleScope.launch {
            app.controller.snapshot.collect { snap ->
                renderStatusPills(snap.isMockingLocation, snap.isMockingRoute)
            }
        }

        if (savedInstanceState == null) {
            selectPage(navFromIntent(intent) ?: R.id.nav_mock_location)
            if (!app.prefs.setupGuideDone) SetupGuideActivity.open(this)
            UpdateUi.maybeShowPostUpdateHint(this)
            UpdateUi.autoCheck(this)
        } else {
            currentPage = savedInstanceState.getInt(STATE_PAGE, R.id.nav_mock_location)
            updateChrome()
        }
    }

    private fun bindDrawerHeader() {
        val header = binding.navigationView.getHeaderView(0) ?: return
        header.findViewById<TextView>(R.id.tvDrawerVersion)?.text =
            "v${BuildConfig.VERSION_NAME}"
        tvDrawerMode = header.findViewById(R.id.tvDrawerMode)
        tvDrawerStatus = header.findViewById(R.id.tvDrawerStatus)
        dotDrawerStatus = header.findViewById(R.id.dotDrawerStatus)
        header.findViewById<View>(R.id.btnDrawerRunMode)?.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            showRunModeDialog { renderDrawerMode() }
        }
        renderDrawerMode()
    }

    private fun renderDrawerMode() {
        val modeLabel = when (app.prefs.runMode) {
            RunMode.ROOT -> getString(R.string.mode_root_title)
            RunMode.NOROOT -> getString(R.string.mode_noroot_title)
            null -> getString(R.string.menu_run_mode)
        }
        tvDrawerMode?.text = modeLabel
    }

    private fun renderStatusPills(isMockingLoc: Boolean, isMockingRoute: Boolean) {
        val isActive = isMockingLoc || isMockingRoute
        val statusRes = when {
            isMockingRoute -> R.string.status_mocking_route
            isMockingLoc -> R.string.status_mocking_loc
            else -> R.string.status_idle
        }
        val bgColor = if (isActive) {
            ContextCompat.getColor(this, R.color.successBg)
        } else {
            SkinManager.resolveColor(this, R.attr.loclabSurfaceMuted, R.color.surfaceMuted)
        }
        val fgColor = if (isActive) {
            ContextCompat.getColor(this, R.color.successText)
        } else {
            SkinManager.resolveColor(this, R.attr.loclabTextSecondary, R.color.textSecondary)
        }
        val dotColor = if (isActive) {
            ContextCompat.getColor(this, R.color.successText)
        } else {
            SkinManager.resolveColor(this, R.attr.loclabTextMuted, R.color.textMuted)
        }

        binding.tvGlobalStatus.setText(statusRes)
        binding.tvGlobalStatus.setTextColor(fgColor)
        binding.pillGlobalStatus.backgroundTintList = ColorStateList.valueOf(bgColor)
        (binding.dotGlobalStatus.background?.mutate() as? GradientDrawable)?.setColor(dotColor)

        tvDrawerStatus?.setText(statusRes)
        tvDrawerStatus?.setTextColor(fgColor)
        (dotDrawerStatus?.background?.mutate() as? GradientDrawable)?.setColor(dotColor)
        renderDrawerMode()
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
        outState.putInt(STATE_PAGE, currentPage)
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        renderDrawerMode()
        UpdateUi.resumePendingInstall(this)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main_overflow, menu)
        SkinManager.styleMenuIcons(this, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_ai_assistant -> {
                startActivity(Intent(this, AiChatActivity::class.java))
                true
            }
            R.id.action_run_mode -> {
                showRunModeDialog { renderDrawerMode() }
                true
            }
            R.id.action_root_diag -> {
                startActivity(Intent(this, RootDiagnosticsActivity::class.java))
                true
            }
            R.id.action_setup_guide -> {
                SetupGuideActivity.open(this)
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        binding.drawerLayout.closeDrawer(GravityCompat.START)
        when (item.itemId) {
            R.id.nav_mock_location,
            R.id.nav_mock_route,
            R.id.nav_environment,
            R.id.nav_mock_wifi,
            R.id.nav_mock_targeted,
            R.id.nav_view_gps,
            R.id.nav_view_cell,
            R.id.nav_view_wifi -> {
                selectPage(item.itemId)
                return true
            }
            R.id.nav_campus_run -> {
                startActivity(Intent(this, CampusRunActivity::class.java))
                return false
            }
            R.id.nav_ai_assistant -> {
                startActivity(Intent(this, AiChatActivity::class.java))
                return false
            }
            R.id.nav_cloud_sync -> {
                startActivity(Intent(this, CloudSyncActivity::class.java))
                return false
            }
            R.id.nav_cell_data -> {
                startActivity(Intent(this, CellDataActivity::class.java))
                return false
            }
            R.id.nav_trash -> {
                startActivity(Intent(this, TrashActivity::class.java))
                return false
            }
            R.id.nav_root_diagnostics -> {
                startActivity(Intent(this, RootDiagnosticsActivity::class.java))
                return false
            }
            R.id.nav_setup_guide -> {
                SetupGuideActivity.open(this)
                return false
            }
            R.id.nav_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                return false
            }
            R.id.nav_check_update -> {
                UpdateUi.manualCheck(this)
                return false
            }
            R.id.nav_data_backup -> {
                exportBackup()
                return false
            }
            R.id.nav_share_app -> {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "LocLab v${BuildConfig.VERSION_NAME}\n${AppUpdater.RELEASES_URL}")
                }
                startActivity(Intent.createChooser(share, getString(R.string.menu_share_app)))
                return false
            }
            R.id.nav_about -> {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${AppUpdater.REPO}"))) }
                return false
            }
            else -> return false
        }
    }

    /** 切到「定位」页面并对当前选中的位置走一遍正常的开始流程。 */
    fun openLocationAndStart() {
        selectPage(R.id.nav_mock_location, autoStart = true)
    }

    fun exportBackup() {
        exportBackupLauncher.launch("loclab-backup.json")
    }

    fun openSubPage(pageId: Int) {
        selectPage(pageId)
    }

    private fun selectPage(navId: Int, autoStart: Boolean = false) {
        val target = if (navId in FRAGMENT_PAGES) navId else R.id.nav_mock_location
        val isSwitch = supportFragmentManager.findFragmentById(R.id.fragmentContainer) != null && currentPage != target
        currentPage = target
        val tx = supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
        if (isSwitch) {
            tx.setCustomAnimations(R.anim.frag_enter, R.anim.frag_exit)
        }
        tx.replace(R.id.fragmentContainer, fragmentFor(target, autoStart))
            .commit()
        updateChrome()
    }

    private fun fragmentFor(pageId: Int, autoStart: Boolean): Fragment = when (pageId) {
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

    private fun updateChrome() {
        val (titleRes, fabIconRes) = when (currentPage) {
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
        val newTitle = getString(titleRes)
        if (binding.tvHeaderTitle.text.toString() != newTitle) {
            binding.tvHeaderTitle.animate().cancel()
            binding.tvHeaderTitle.alpha = 0f
            binding.tvHeaderTitle.translationY = 6f
            binding.tvHeaderTitle.text = newTitle
            binding.tvHeaderTitle.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200L)
                .start()
        }
        binding.fabMain.isVisible = fabIconRes != 0
        if (fabIconRes != 0 && fabIconRes != lastFabIconRes) {
            val firstBind = lastFabIconRes == 0
            lastFabIconRes = fabIconRes
            binding.fabMain.setImageResource(fabIconRes)
            if (!firstBind) {
                binding.fabMain.animate().cancel()
                binding.fabMain.scaleX = 0.72f
                binding.fabMain.scaleY = 0.72f
                binding.fabMain.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(OvershootInterpolator(2.0f))
                    .start()
            }
        }
        binding.navigationView.setCheckedItem(currentPage)
        SkinManager.styleToolbar(binding.toolbar)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseFabBottom = (binding.fabMain.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
        val headerView = binding.navigationView.getHeaderView(0)
        val baseDrawerHeaderTop = headerView?.paddingTop ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, 0, bars.right, 0)
            binding.headerContainer.setPadding(0, bars.top, 0, 0)
            binding.fragmentContainer.setPadding(0, 0, 0, bars.bottom)
            binding.fabMain.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = baseFabBottom + bars.bottom
            }
            headerView?.setPadding(
                headerView.paddingLeft,
                baseDrawerHeaderTop + bars.top,
                headerView.paddingRight,
                headerView.paddingBottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootLayout)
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
                Toast.makeText(this, getString(R.string.msg_mode_switched, mode.name), Toast.LENGTH_SHORT).show()
                onSelected?.invoke(mode)
            }
            .show()
    }

    companion object {
        private const val STATE_PAGE = "page_id"
        const val EXTRA_NAV = "nav"
        private val FRAGMENT_PAGES = setOf(
            R.id.nav_mock_location,
            R.id.nav_mock_route,
            R.id.nav_environment,
            R.id.nav_mock_wifi,
            R.id.nav_mock_targeted,
            R.id.nav_view_gps,
            R.id.nav_view_cell,
            R.id.nav_view_wifi
        )
    }
}
