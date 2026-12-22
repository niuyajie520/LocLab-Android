package com.loclab.freelocation.ui

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.ActivityMainBinding
import com.loclab.freelocation.databinding.DialogRunModeBinding
import com.loclab.freelocation.ui.env.EnvironmentFragment
import com.loclab.freelocation.ui.home.MockLocationFragment
import com.loclab.freelocation.ui.nav.MeFragment
import com.loclab.freelocation.ui.nav.ToolsFragment
import com.loclab.freelocation.ui.route.MockRouteFragment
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: LocLabApp
    /** 底部当前选中的标签。 */
    private var currentTab: Int = R.id.nav_mock_location
    /** 当前显示的页面：标签本身，或「工具」里打开的子页面。 */
    private var currentPage: Int = R.id.nav_mock_location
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
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        SkinManager.applyPixelPolishToMain(this, binding, appliedSkin)

        binding.bottomNav.setOnItemSelectedListener { item ->
            if (item.itemId != currentTab || currentPage != currentTab) selectPage(item.itemId)
            true
        }
        binding.bottomNav.setOnItemReselectedListener { item ->
            // 在「工具」子页面里再点一次「工具」，回到工具列表
            if (currentPage != currentTab) selectPage(item.itemId)
        }
        binding.fabMain.setOnClickListener {
            val frag = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
            if (frag is MainFabHandler) frag.onMainFabClick()
        }
        supportFragmentManager.addOnBackStackChangedListener {
            if (supportFragmentManager.backStackEntryCount == 0 && currentPage != currentTab) {
                currentPage = currentTab
                updateChrome()
            }
        }

        if (savedInstanceState == null) {
            selectPage(navFromIntent(intent) ?: R.id.nav_mock_location)
            // 第一次打开：先走一遍设置向导，把权限、模拟位置、LSPosed 作用域一次配好
            if (!app.prefs.setupGuideDone) SetupGuideActivity.open(this)
            UpdateUi.maybeShowPostUpdateHint(this)
            UpdateUi.autoCheck(this)
        } else {
            currentTab = savedInstanceState.getInt(STATE_TAB, R.id.nav_mock_location)
            currentPage = savedInstanceState.getInt(STATE_PAGE, currentTab)
            updateChrome()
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
        outState.putInt(STATE_TAB, currentTab)
        outState.putInt(STATE_PAGE, currentPage)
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
            R.id.action_ai_assistant -> {
                startActivity(Intent(this, AiChatActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** 切到「定位」标签并对当前选中的位置走一遍正常的开始流程（权限、模式检查都照旧）。 */
    fun openLocationAndStart() {
        selectPage(R.id.nav_mock_location, autoStart = true)
    }

    fun exportBackup() {
        exportBackupLauncher.launch("loclab-backup.json")
    }

    /** 「工具」里的子页面：压进返回栈，返回键或再点「工具」回到列表。 */
    fun openSubPage(pageId: Int) {
        currentTab = R.id.nav_tab_tools
        currentPage = pageId
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.fragmentContainer, fragmentFor(pageId, autoStart = false))
            .addToBackStack(null)
            .commit()
        updateChrome()
    }

    private fun selectPage(navId: Int, autoStart: Boolean = false) {
        val tab = tabOf(navId)
        val page = if (navId == tab || navId in TOOL_PAGES) navId else tab
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStackImmediate(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
        }
        currentTab = tab
        currentPage = tab
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.fragmentContainer, fragmentFor(tab, autoStart))
            .commit()
        updateChrome()
        if (page != tab) openSubPage(page)
    }

    private fun tabOf(navId: Int): Int = when (navId) {
        R.id.nav_mock_location, R.id.nav_mock_route, R.id.nav_tab_tools, R.id.nav_tab_me -> navId
        in TOOL_PAGES -> R.id.nav_tab_tools
        else -> R.id.nav_mock_location
    }

    private fun fragmentFor(pageId: Int, autoStart: Boolean): Fragment = when (pageId) {
        R.id.nav_mock_location -> MockLocationFragment.newInstance(autoStart)
        R.id.nav_mock_route -> MockRouteFragment()
        R.id.nav_tab_tools -> ToolsFragment()
        R.id.nav_tab_me -> MeFragment()
        R.id.nav_mock_wifi -> MockWifiFragment()
        R.id.nav_environment -> EnvironmentFragment()
        R.id.nav_mock_targeted -> MockTargetedFragment()
        R.id.nav_view_gps -> ViewGpsFragment()
        R.id.nav_view_cell -> ViewCellFragment()
        R.id.nav_view_wifi -> ViewWifiFragment()
        else -> MockLocationFragment()
    }

    /** 标题、返回箭头、FAB 和底部选中项跟着当前页面走。 */
    private fun updateChrome() {
        val (titleRes, fabIconRes) = when (currentPage) {
            R.id.nav_mock_location -> R.string.app_name to R.drawable.ic_add
            R.id.nav_mock_route -> R.string.menu_mock_route to R.drawable.ic_add
            R.id.nav_tab_tools -> R.string.title_tools to 0
            R.id.nav_tab_me -> R.string.tab_me to 0
            R.id.nav_mock_wifi -> R.string.menu_mock_wifi to R.drawable.ic_add
            R.id.nav_environment -> R.string.menu_environment to R.drawable.ic_add
            R.id.nav_mock_targeted -> R.string.menu_mock_targeted to R.drawable.ic_add
            R.id.nav_view_gps -> R.string.menu_gps_location to R.drawable.ic_refresh
            R.id.nav_view_cell -> R.string.menu_nearby_cell to R.drawable.ic_refresh
            R.id.nav_view_wifi -> R.string.menu_nearby_wifi to R.drawable.ic_refresh
            else -> R.string.app_name to R.drawable.ic_add
        }
        binding.tvHeaderTitle.setText(titleRes)
        binding.fabMain.isVisible = fabIconRes != 0
        if (fabIconRes != 0) binding.fabMain.setImageResource(fabIconRes)
        val isSubPage = currentPage != currentTab
        binding.toolbar.navigationIcon = if (isSubPage) AppCompatResources.getDrawable(this, R.drawable.ic_back) else null
        binding.toolbar.navigationContentDescription = if (isSubPage) getString(R.string.ai_back) else null
        if (isSubPage) SkinManager.styleToolbar(binding.toolbar)
        if (binding.bottomNav.selectedItemId != currentTab) binding.bottomNav.menu.findItem(currentTab)?.isChecked = true
    }

    private fun applyEdgeToEdgeInsets() {
        val baseHeaderHeight = binding.headerContainer.layoutParams.height
        val baseToolbarTop = (binding.toolbar.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val baseFragTop = (binding.fragmentContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val baseFabTop = (binding.fabMain.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0

        // 底部导航自己处理底部手势条的 inset（Material 默认行为），这里只管顶部状态栏和左右
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, 0, bars.right, 0)
            if (baseHeaderHeight > 0) {
                binding.headerContainer.updateLayoutParams { height = baseHeaderHeight + bars.top }
            }
            binding.toolbar.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = baseToolbarTop + bars.top }
            binding.fragmentContainer.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = baseFragTop + bars.top }
            binding.fabMain.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = baseFabTop + bars.top }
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
        private const val STATE_TAB = "tab_id"
        private const val STATE_PAGE = "page_id"
        const val EXTRA_NAV = "nav"
        private val TOOL_PAGES = setOf(
            R.id.nav_environment, R.id.nav_mock_wifi, R.id.nav_mock_targeted,
            R.id.nav_view_gps, R.id.nav_view_cell, R.id.nav_view_wifi
        )
    }
}
