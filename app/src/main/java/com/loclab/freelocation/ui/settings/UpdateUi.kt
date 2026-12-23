package com.loclab.freelocation.ui.settings

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.engine.LsposedScope
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.AppUpdater
import com.loclab.freelocation.xposed.LocLabXposedStatus
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** 「检查更新」的界面流程：检查 → 提示新版本 → 下载（进度）→ 校验 → 安装。 */
object UpdateUi {

    private const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** 启动时静默检查：一天一次，只有发现新版本（且没被跳过）才弹窗。 */
    fun autoCheck(activity: AppCompatActivity) {
        val prefs = LocLabApp.from(activity).prefs
        if (!prefs.autoUpdateCheck || !prefs.setupGuideDone) return
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheckMs < AUTO_CHECK_INTERVAL_MS) return
        prefs.lastUpdateCheckMs = now
        activity.lifecycleScope.launch {
            val res = withContext(AppDispatchers.io) { AppUpdater.check(BuildConfig.VERSION_NAME) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (res is AppUpdater.CheckResult.NewVersion && res.info.versionName != prefs.skippedUpdateVersion) {
                showNewVersion(activity, res.info)
            }
        }
    }

    /** 手动检查（菜单 / 设置页）：无论结果都给反馈。 */
    fun manualCheck(activity: AppCompatActivity) {
        val prefs = LocLabApp.from(activity).prefs
        val checking = MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.update_checking)
            .setCancelable(true)
            .show()
        activity.lifecycleScope.launch {
            val res = withContext(AppDispatchers.io) { AppUpdater.check(BuildConfig.VERSION_NAME) }
            prefs.lastUpdateCheckMs = System.currentTimeMillis()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val wasCancelled = !checking.isShowing
            checking.dismiss()
            if (wasCancelled) return@launch
            when (res) {
                is AppUpdater.CheckResult.NewVersion -> showNewVersion(activity, res.info)
                is AppUpdater.CheckResult.UpToDate -> Toast.makeText(
                    activity, activity.getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME), Toast.LENGTH_SHORT
                ).show()
                is AppUpdater.CheckResult.Failed -> MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.update_failed_title)
                    .setMessage(activity.getString(R.string.update_failed_msg, res.reason))
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.update_open_github) { _, _ -> openReleasesPage(activity) }
                    .show()
            }
        }
    }

    private fun showNewVersion(activity: AppCompatActivity, info: AppUpdater.ReleaseInfo) {
        val prefs = LocLabApp.from(activity).prefs
        val size = if (info.apkSize > 0) String.format(Locale.US, "%.1f MB", info.apkSize / 1048576.0) else "?"
        val mocking = LocLabApp.from(activity).controller.snapshot.value.isAnyMocking
        val msg = buildString {
            append(activity.getString(R.string.update_new_msg, BuildConfig.VERSION_NAME, info.versionName, size))
            if (mocking) append("\n\n").append(activity.getString(R.string.update_mocking_warn))
            val notes = plainNotes(info.notes)
            if (notes.isNotBlank()) append("\n\n").append(notes)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_new_title, info.versionName))
            .setView(scrollingMessage(activity, msg))
            .setNeutralButton(R.string.update_skip) { _, _ -> prefs.skippedUpdateVersion = info.versionName }
            .setNegativeButton(R.string.update_later, null)
            .setPositiveButton(R.string.update_download) { _, _ -> download(activity, info) }
            .show()
    }

    /** 更新日志可能很长：放进限高的滚动区，保证底部三个按钮始终完整可见。 */
    private fun scrollingMessage(activity: AppCompatActivity, text: String): View {
        val density = activity.resources.displayMetrics.density
        val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.45f).toInt()
        val textView = TextView(activity).apply {
            this.text = text
            textSize = 15f
            setLineSpacing(0f, 1.15f)
            setTextColor(MaterialColors.getColor(activity, android.R.attr.textColorSecondary, Color.GRAY))
            setTextIsSelectable(false)
        }
        return object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            setPadding((24 * density).toInt(), (12 * density).toInt(), (24 * density).toInt(), 0)
            addView(textView)
        }
    }

    /** Release 说明是 Markdown，弹窗里去掉标记、限制长度。 */
    private fun plainNotes(md: String): String {
        val text = md.lines()
            .map { it.trimEnd() }
            .filterNot { it.contains("SHA-256", ignoreCase = true) }
            .joinToString("\n") { line ->
                line.replace(Regex("^#{1,6}\\s*"), "")
                    .replace(Regex("^[-*]\\s+"), "• ")
                    .replace("`", "")
                    .replace("**", "")
            }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        return if (text.length > 1200) text.take(1200).trimEnd() + "…" else text
    }

    private fun download(activity: AppCompatActivity, info: AppUpdater.ReleaseInfo) {
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val bar = LinearProgressIndicator(activity).apply { isIndeterminate = true; max = 1000 }
        val label = TextView(activity).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, (10 * density).toInt(), 0, 0)
            text = activity.getString(R.string.update_downloading_start)
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            addView(bar)
            addView(label)
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_downloading_title, info.versionName))
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancelled.set(true) }
            .show()

        activity.lifecycleScope.launch {
            val result = withContext(AppDispatchers.io) {
                runCatching {
                    AppUpdater.download(activity.applicationContext, info, onProgress = { done, total ->
                        activity.runOnUiThread {
                            if (total > 0) {
                                bar.isIndeterminate = false
                                bar.progress = (done * 1000 / total).toInt()
                                label.text = String.format(
                                    Locale.US, "%.1f / %.1f MB", done / 1048576.0, total / 1048576.0
                                )
                            } else {
                                label.text = String.format(Locale.US, "%.1f MB", done / 1048576.0)
                            }
                        }
                    }, isCancelled = { cancelled.get() })
                }
            }
            dialog.dismiss()
            if (cancelled.get() || activity.isFinishing || activity.isDestroyed) return@launch
            result.fold(
                onSuccess = { apk -> verifyAndInstall(activity, info, apk) },
                onFailure = { e ->
                    val reason = if (e is AppUpdater.ChecksumException) activity.getString(R.string.update_checksum_failed)
                    else (e.message ?: e.javaClass.simpleName)
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.update_failed_title)
                        .setMessage(activity.getString(R.string.update_download_failed_msg, reason))
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.update_open_github) { _, _ -> openReleasesPage(activity, info.htmlUrl) }
                        .show()
                }
            )
        }
    }

    private fun verifyAndInstall(activity: AppCompatActivity, info: AppUpdater.ReleaseInfo, apk: File) {
        when (AppUpdater.checkSignature(activity, apk)) {
            AppUpdater.SignatureCheck.MISMATCH -> {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.update_sig_mismatch_title)
                    .setMessage(R.string.update_sig_mismatch_msg)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.update_open_github) { _, _ -> openReleasesPage(activity, info.htmlUrl) }
                    .show()
            }
            else -> install(activity, apk)
        }
    }

    private fun install(activity: AppCompatActivity, apk: File) {
        val app = LocLabApp.from(activity)
        activity.lifecycleScope.launch {
            // 有 root 就静默覆盖安装，装完自动重新打开；否则交给系统安装器
            val hasRoot = withContext(AppDispatchers.io) { RootShell.detectEnvironment().hasRootAccess }
            if (hasRoot) {
                if (app.controller.snapshot.value.isAnyMocking) app.controller.stopMock()
                Toast.makeText(activity, R.string.update_installing, Toast.LENGTH_LONG).show()
                val ok = withContext(AppDispatchers.io) { AppUpdater.installWithRoot(activity, apk) }
                // 成功时进程会被系统结束、随后自动重开；能走到这里通常说明失败了
                if (!ok && !activity.isFinishing) launchSystemInstaller(activity, apk)
                return@launch
            }
            launchSystemInstaller(activity, apk)
        }
    }

    private fun launchSystemInstaller(activity: AppCompatActivity, apk: File) {
        if (!AppUpdater.canUseSystemInstaller(activity)) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_unknown_sources_title)
                .setMessage(R.string.update_unknown_sources_msg)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_go_to_settings) { _, _ ->
                    LocLabApp.from(activity).prefs.pendingUpdateApk = apk.absolutePath
                    runCatching { activity.startActivity(AppUpdater.unknownSourcesSettingsIntent(activity)) }
                }
                .show()
            return
        }
        runCatching { activity.startActivity(AppUpdater.systemInstallIntent(activity, apk)) }
            .onFailure { Toast.makeText(activity, it.message ?: "install failed", Toast.LENGTH_LONG).show() }
    }

    /**
     * 从「安装未知应用」设置页回来时继续安装刚下载好的 APK（不用重新下载）。
     * 系统在这个权限变化时会杀掉 App 进程，所以待装路径记在 prefs 里，由各界面的 onResume 调用。
     */
    fun resumePendingInstall(activity: AppCompatActivity) {
        val prefs = LocLabApp.from(activity).prefs
        val path = prefs.pendingUpdateApk ?: return
        prefs.pendingUpdateApk = null
        val apk = File(path)
        if (apk.exists() && AppUpdater.canUseSystemInstaller(activity)) launchSystemInstaller(activity, apk)
    }

    private fun openReleasesPage(activity: AppCompatActivity, url: String = AppUpdater.RELEASES_URL) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    /**
     * 刚升级完的第一次启动：LSPosed 在 system_server 里加载的还是旧版模块，要重启手机才换成新版。
     * 只在模块已生效（用了 LSPosed）时提醒；首次安装不提醒。
     */
    fun maybeShowPostUpdateHint(activity: AppCompatActivity) {
        val prefs = LocLabApp.from(activity).prefs
        val last = prefs.lastRunVersionCode
        prefs.lastRunVersionCode = BuildConfig.VERSION_CODE
        if (last == 0 || last >= BuildConfig.VERSION_CODE) return
        if (!LocLabXposedStatus.isModuleActive()) return
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_done_title, BuildConfig.VERSION_NAME))
            .setMessage(R.string.update_done_reboot_msg)
            .setNegativeButton(R.string.setup_reboot_later, null)
            .setPositiveButton(R.string.setup_action_reboot) { _, _ ->
                activity.lifecycleScope.launch(AppDispatchers.io) { LsposedScope.rebootViaRoot() }
            }
            .show()
    }
}
