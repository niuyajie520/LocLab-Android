package com.loclab.freelocation.ui.settings

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.ActivitySetupGuideBinding
import com.loclab.freelocation.databinding.ItemSetupStepBinding
import com.loclab.freelocation.engine.LsposedScope
import com.loclab.freelocation.engine.NoRootMockEngine
import com.loclab.freelocation.engine.RootEnvironment
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.xposed.InjectionPolicy
import com.loclab.freelocation.xposed.LocLabXposedStatus
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置向导：把「能不能用」要满足的条件逐项检测出来，每项给一个一键处理的按钮。
 * 首次打开 App 自动弹出；之后可从右上角菜单或开始模拟时的提醒进入。
 */
class SetupGuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupGuideBinding
    private lateinit var app: LocLabApp
    private var appliedSkin: String = ""
    private var busy = false

    private enum class State { OK, TODO, OPTIONAL }

    private data class Step(
        val title: String,
        val desc: String,
        val state: State,
        val actionLabel: String? = null,
        val action: (() -> Unit)? = null
    )

    /** 检测结果（全部在 IO 线程上取，渲染在主线程）。 */
    private data class Facts(
        val env: RootEnvironment,
        val moduleActive: Boolean,
        val systemHooked: Boolean,
        val scope: Set<String>?,
        val cli: String?,
        val recommended: List<String>
    ) {
        /** 有 Vector 命令行，或能读到 LSPosed 数据库（官方 LSPosed 走直写数据库）都能一键配置。 */
        val canAutoScope: Boolean get() = cli != null || scope != null
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        app = LocLabApp.from(this)
        binding = ActivitySetupGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 返回键 = 「稍后」：记下向导已看过再关掉（走 dispatcher，兼容 Android 13+ 预测性返回）
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finishGuide()
        })
        SkinManager.applySystemBarAppearance(this, appliedSkin)
        SkinManager.styleToolbar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { finishGuide() }
        binding.btnRecheck.setOnClickListener { refresh() }
        binding.btnDone.setOnClickListener { finishGuide() }
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
            return
        }
        // 从系统设置、LSPosed 管理器回来时自动重新检测
        refresh()
    }


    private fun finishGuide() {
        app.prefs.setupGuideDone = true
        finish()
    }

    private fun refresh() {
        if (busy) return
        busy = true
        binding.progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val facts = withContext(AppDispatchers.io) { collectFacts() }
            busy = false
            if (isDestroyed) return@launch
            binding.progress.visibility = View.GONE
            app.controller.updateRootStatus(facts.env.summaryLine())
            render(buildSteps(facts))
        }
    }

    private fun collectFacts(): Facts {
        val env = RootShell.detectEnvironment()
        val xposedPossible = env.hasRootAccess && env.lsposedDetected
        return Facts(
            env = env,
            moduleActive = LocLabXposedStatus.isModuleActive(),
            systemHooked = LocLabXposedStatus.isSystemHookActive(this),
            scope = if (xposedPossible) LsposedScope.readScope(this) else null,
            cli = if (xposedPossible) LsposedScope.findCli() else null,
            recommended = LsposedScope.recommendedScope(this)
        )
    }

    private fun buildSteps(f: Facts): List<Step> {
        val steps = mutableListOf<Step>()
        val root = f.env.hasRootAccess
        val xposedInstalled = f.env.lsposedDetected || f.moduleActive

        // 1. 运行模式
        val mode = app.prefs.runMode
        val wantMode = if (root) RunMode.ROOT else RunMode.NOROOT
        steps += when {
            mode == null -> Step(
                getString(R.string.setup_mode_title),
                getString(if (root) R.string.setup_mode_desc_root else R.string.setup_mode_desc_noroot),
                State.TODO,
                getString(if (root) R.string.setup_mode_use_root else R.string.setup_mode_use_noroot)
            ) { setMode(wantMode) }
            mode == RunMode.NOROOT && root -> Step(
                getString(R.string.setup_mode_title),
                getString(R.string.setup_mode_desc_could_root),
                State.OPTIONAL,
                getString(R.string.setup_mode_use_root)
            ) { setMode(RunMode.ROOT) }
            mode == RunMode.ROOT && !root -> Step(
                getString(R.string.setup_mode_title),
                getString(R.string.setup_mode_desc_root_lost),
                State.TODO,
                getString(R.string.setup_mode_use_noroot)
            ) { setMode(RunMode.NOROOT) }
            else -> Step(
                getString(R.string.setup_mode_title),
                getString(R.string.setup_mode_desc_ok, getString(if (mode == RunMode.ROOT) R.string.mode_root_title else R.string.mode_noroot_title)),
                State.OK
            )
        }

        // 2. 定位 + 通知权限
        steps += if (hasLocationPermission() && hasNotificationPermission()) {
            Step(getString(R.string.setup_perm_title), getString(R.string.setup_perm_ok), State.OK)
        } else {
            Step(
                getString(R.string.setup_perm_title),
                getString(R.string.setup_perm_desc),
                State.TODO,
                getString(R.string.setup_action_grant)
            ) { requestRuntimePermissions() }
        }

        // 3. 模拟位置应用
        steps += if (NoRootMockEngine.isMockLocationPermitted(this)) {
            Step(getString(R.string.setup_mock_title), getString(R.string.setup_mock_ok), State.OK)
        } else if (root) {
            Step(
                getString(R.string.setup_mock_title),
                getString(R.string.setup_mock_desc_root),
                State.TODO,
                getString(R.string.setup_action_one_tap)
            ) { grantViaRoot() }
        } else {
            Step(
                getString(R.string.setup_mock_title),
                getString(R.string.setup_mock_desc),
                State.TODO,
                getString(R.string.setup_action_open_dev)
            ) { openDeveloperOptions() }
        }

        // 4. Xposed 模块 + 系统框架作用域
        if (!xposedInstalled) {
            steps += Step(
                getString(R.string.setup_xposed_title),
                getString(if (root) R.string.setup_xposed_desc_missing_root else R.string.setup_xposed_desc_missing),
                State.OPTIONAL
            )
        } else {
            steps += buildScopeStep(f)
            buildAppsStep(f)?.let { steps += it }
            buildUntickStep(f)?.let { steps += it }
        }

        // 5. 电池优化（可选）
        val pm = getSystemService(PowerManager::class.java)
        steps += if (pm == null || pm.isIgnoringBatteryOptimizations(packageName)) {
            Step(getString(R.string.setup_battery_title), getString(R.string.setup_battery_ok), State.OK)
        } else {
            Step(
                getString(R.string.setup_battery_title),
                getString(R.string.setup_battery_desc),
                State.OPTIONAL,
                getString(R.string.action_go_to_settings)
            ) { openBatterySettings() }
        }
        return steps
    }

    /** 系统框架这一步：已注入 / 已勾选待重启 / 可一键配置 / 只能去管理器手动勾。 */
    private fun buildScopeStep(f: Facts): Step {
        val title = getString(R.string.setup_scope_title)
        if (f.systemHooked) return Step(title, getString(R.string.setup_scope_ok), State.OK)
        val ticked = f.scope?.contains(LsposedScope.SYSTEM_SCOPE) == true
        return when {
            ticked && f.env.hasRootAccess -> Step(
                title, getString(R.string.setup_scope_desc_reboot), State.TODO,
                getString(R.string.setup_action_reboot)
            ) { confirmReboot() }
            ticked -> Step(title, getString(R.string.setup_scope_desc_reboot_manual), State.TODO)
            f.canAutoScope -> Step(
                title, getString(R.string.setup_scope_desc_auto, appLabels(f.recommended)), State.TODO,
                getString(R.string.setup_action_one_tap)
            ) { applyScope() }
            else -> Step(
                title, getString(R.string.setup_scope_desc_manual, appLabels(f.recommended)), State.TODO,
                getString(R.string.setup_action_open_manager)
            ) { openManager() }
        }
    }

    /** 常用 App 有没装进作用域（系统框架已注入后，才值得单独提醒）。 */
    private fun buildAppsStep(f: Facts): Step? {
        val scope = f.scope ?: return null
        if (!f.systemHooked) return null
        val missing = f.recommended.filter { it != LsposedScope.SYSTEM_SCOPE && it != packageName && it !in scope }
        if (missing.isEmpty()) return null
        return if (f.canAutoScope) {
            Step(
                getString(R.string.setup_apps_title),
                getString(R.string.setup_apps_desc_auto, appLabels(missing)),
                State.OPTIONAL,
                getString(R.string.setup_action_add_apps)
            ) { applyScope() }
        } else {
            Step(
                getString(R.string.setup_apps_title),
                getString(R.string.setup_apps_desc_manual, appLabels(missing)),
                State.OPTIONAL,
                getString(R.string.setup_action_open_manager)
            ) { openManager() }
        }
    }

    /** 勾进作用域会自检闪退的 App，提醒取消勾选（支持自动写作用域时提供一键取消勾选）。 */
    private fun buildUntickStep(f: Facts): Step? {
        val bad = InjectionPolicy.shouldUntick(f.scope)
        if (bad.isEmpty()) return null
        return if (f.canAutoScope) {
            Step(
                getString(R.string.setup_untick_title),
                getString(R.string.setup_untick_desc, appLabels(bad)),
                State.TODO,
                getString(R.string.setup_action_untick)
            ) { untickCrashingApps(bad) }
        } else {
            Step(
                getString(R.string.setup_untick_title),
                getString(R.string.setup_untick_desc, appLabels(bad)),
                State.TODO,
                getString(R.string.setup_action_open_manager)
            ) { openManager() }
        }
    }

    private fun render(steps: List<Step>) {
        val todo = steps.count { it.state == State.TODO }
        binding.tvSummary.text = if (todo == 0) getString(R.string.setup_summary_ready)
        else getString(R.string.setup_summary_todo, todo)
        binding.btnDone.setText(if (todo == 0) R.string.setup_done else R.string.setup_later)

        val container = binding.stepsContainer
        container.removeAllViews()
        steps.forEachIndexed { i, step ->
            val row = ItemSetupStepBinding.inflate(layoutInflater, container, false)
            row.tvTitle.text = step.title
            row.tvDesc.text = step.desc
            val (mark, color) = when (step.state) {
                State.OK -> "✓" to MaterialColors.getColor(row.root, R.attr.loclabPrimary)
                State.TODO -> "${i + 1}" to Color.parseColor("#E8833A")
                State.OPTIONAL -> "–" to Color.parseColor("#8A8F98")
            }
            row.tvState.text = mark
            ViewCompat.setBackgroundTintList(row.tvState, ColorStateList.valueOf(color))
            if (step.actionLabel != null && step.action != null) {
                row.btnAction.visibility = View.VISIBLE
                row.btnAction.text = step.actionLabel
                row.btnAction.setOnClickListener { step.action.invoke() }
            }
            container.addView(row.root)
        }
    }

    // ---------- 各项动作 ----------

    private fun setMode(mode: RunMode) {
        app.controller.setRunMode(mode)
        refresh()
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun grantViaRoot() {
        runRootTask {
            val res = RootShell.grantAllAppOpsViaRoot(packageName)
            if (res.isSuccess) null else getString(R.string.setup_msg_root_failed)
        }
    }

    private fun applyScope() {
        scopeTask = true
        runRootTask {
            val res = LsposedScope.applyRecommended(this)
            when {
                !res.ok -> getString(R.string.setup_msg_scope_failed)
                else -> {
                    // 系统框架是新勾上的、或走的是 LSPosed 直写数据库，都要重启才生效
                    pendingRebootPrompt = res.needsReboot || !LocLabXposedStatus.isSystemHookActive(this)
                    null
                }
            }
        }
    }

    private fun untickCrashingApps(packages: List<String>) {
        untickTask = true
        runRootTask {
            val res = LsposedScope.removeFromScope(this, packages)
            when {
                !res.ok -> getString(R.string.setup_msg_untick_failed)
                else -> {
                    pendingRebootPrompt = res.needsReboot
                    null
                }
            }
        }
    }

    private var pendingRebootPrompt = false
    private var scopeTask = false
    private var untickTask = false

    /** 在后台跑一个 root 操作，返回 null 表示成功，否则是要提示的错误。完成后自动重新检测。 */
    private fun runRootTask(task: suspend () -> String?) {
        if (busy) return
        busy = true
        binding.progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val error = withContext(AppDispatchers.io) { runCatching { task() }.getOrElse { it.message ?: "error" } }
            busy = false
            if (isDestroyed) return@launch
            binding.progress.visibility = View.GONE
            if (error != null) {
                Toast.makeText(this@SetupGuideActivity, error, Toast.LENGTH_LONG).show()
            } else if (pendingRebootPrompt) {
                confirmReboot()
            } else if (untickTask) {
                Toast.makeText(this@SetupGuideActivity, R.string.setup_msg_apps_removed, Toast.LENGTH_LONG).show()
            } else if (scopeTask) {
                // Vector 命令行立即生效：只补了几个 App 的话，重开那些 App 就行
                Toast.makeText(this@SetupGuideActivity, R.string.setup_msg_apps_added, Toast.LENGTH_LONG).show()
            }
            pendingRebootPrompt = false
            scopeTask = false
            untickTask = false
            refresh()
        }
    }

    private fun confirmReboot() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.setup_reboot_title)
            .setMessage(R.string.setup_reboot_msg)
            .setNegativeButton(R.string.setup_reboot_later, null)
            .setPositiveButton(R.string.setup_action_reboot) { _, _ ->
                app.prefs.setupGuideDone = true
                lifecycleScope.launch(AppDispatchers.io) { LsposedScope.rebootViaRoot() }
            }
            .show()
    }

    private fun openDeveloperOptions() {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) } }
    }

    private fun openBatterySettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }

    /** 打开 LSPosed / Vector 管理器：独立 App 优先，其次寄生在 Shell 里的管理器。 */
    private fun openManager() {
        if (openXposedManager(this)) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.setup_manager_not_found_title)
            .setMessage(R.string.setup_manager_not_found_msg)
            .setPositiveButton(R.string.action_confirm, null)
            .show()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun appLabels(pkgs: List<String>): String = pkgs.joinToString("、") { pkg ->
        when (pkg) {
            LsposedScope.SYSTEM_SCOPE -> getString(R.string.setup_system_framework)
            else -> runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
        }
    }

    companion object {
        private val MANAGER_PACKAGES = listOf("org.lsposed.manager", "org.matrix.vector.manager", "de.robv.android.xposed.installer")
        private val MANAGER_CATEGORIES = listOf("org.matrix.vector.manager.LAUNCH_MANAGER", "org.lsposed.manager.LAUNCH_MANAGER")

        fun open(context: Context) {
            context.startActivity(Intent(context, SetupGuideActivity::class.java))
        }

        fun openXposedManager(activity: Activity): Boolean {
            val pm = activity.packageManager
            for (pkg in MANAGER_PACKAGES) {
                val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
                if (runCatching { activity.startActivity(launch) }.isSuccess) return true
            }
            for (cat in MANAGER_CATEGORIES) {
                val intent = Intent(Intent.ACTION_MAIN)
                    .addCategory(cat)
                    .setComponent(ComponentName("com.android.shell", "com.android.shell.BugreportWarningActivity"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { activity.startActivity(intent) }.isSuccess) return true
            }
            return false
        }

        /**
         * 开始模拟前调用：LSPosed/Vector 已加载本模块、但系统框架没注入时提醒一次（作用域被清空的典型情况，
         * 例如卸载重装后）。返回 true 表示已弹出提醒，调用方不要继续；用户选「仍然开始」会回调 [onContinue]。
         */
        fun warnIfSystemHookMissing(activity: Activity, onContinue: () -> Unit): Boolean {
            if (!LocLabXposedStatus.isModuleActive()) return false
            if (LocLabXposedStatus.isSystemHookActive(activity)) return false
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.setup_warn_title)
                .setMessage(R.string.setup_warn_msg)
                .setNegativeButton(R.string.setup_warn_continue) { _, _ -> onContinue() }
                .setPositiveButton(R.string.setup_warn_fix) { _, _ -> open(activity) }
                .show()
            return true
        }
    }
}
