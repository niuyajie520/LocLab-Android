package com.loclab.freelocation.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.google.android.material.card.MaterialCardView
import com.loclab.freelocation.databinding.ActivityRootDiagnosticsBinding
import com.loclab.freelocation.databinding.ItemReportRowBinding
import com.loclab.freelocation.engine.NoRootMockEngine
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.xposed.LocLabXposedStatus
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RootDiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRootDiagnosticsBinding
    private lateinit var app: LocLabApp
    private var appliedSkin: String = ""
    private var latestReport = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        app = LocLabApp.from(this)
        binding = ActivityRootDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)
        SkinManager.styleToolbar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnRefresh.setOnClickListener { runProbe(testGrant = true) }
        binding.btnCopyReport.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocLab", latestReport))
            Toast.makeText(this, R.string.msg_copied, Toast.LENGTH_SHORT).show()
        }

        runProbe(testGrant = false)
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
        }
    }

    /** 报告按空行分组，每组一张卡片；「复制报告」复制的仍是原始文本。 */
    private fun renderReport(report: String) {
        val box = binding.reportContainer
        box.removeAllViews()
        val density = resources.displayMetrics.density
        report.split(Regex("\\n\\s*\\n")).filter { it.isNotBlank() }.forEach { group ->
            val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            group.lines().filter { it.isNotBlank() }.forEach { line ->
                val row = ItemReportRowBinding.inflate(layoutInflater, rows, false)
                val key = line.substringBefore(": ", line).trim()
                row.tvReportKey.text = REPORT_LABELS[key]?.let(::getString) ?: key
                row.tvReportValue.text = displayValue(line.substringAfter(": ", "").trim())
                rows.addView(row.root)
            }
            val card = MaterialCardView(this).apply {
                radius = 24f * density
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(SkinManager.resolveColor(context, R.attr.loclabCardBg, R.color.cardBackground))
                setContentPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                addView(rows)
            }
            box.addView(
                card,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = (12 * density).toInt() }
            )
        }
    }

    /** 只翻译界面上的固定取值；复制出去的报告保持英文，方便排查。 */
    private fun displayValue(value: String): String = when (value) {
        "true", "Yes" -> getString(R.string.diag_yes)
        "false", "No" -> getString(R.string.diag_no)
        "Unavailable" -> getString(R.string.diag_unavailable)
        "Unknown" -> getString(R.string.diag_unknown)
        "Not found" -> getString(R.string.diag_not_found)
        "Installed" -> getString(R.string.diag_installed)
        "UNSET" -> getString(R.string.diag_not_set)
        "NOROOT" -> getString(R.string.mode_noroot_title)
        "ROOT" -> getString(R.string.mode_root_title)
        "", "-" -> "–"
        else -> value
    }

    private fun runProbe(testGrant: Boolean) {
        lifecycleScope.launch {
            val (env, targetCount, grantStatus) = withContext(AppDispatchers.io) {
                val e = RootShell.detectEnvironment()
                val count = app.repo.targetApps().size
                val grant = if (testGrant && e.hasRootAccess) {
                    val res = RootShell.grantAllAppOpsViaRoot(packageName)
                    if (res.isSuccess) "OK" else "Failed (${res.exitCode})"
                } else null
                Triple(e, count, grant)
            }
            if (isDestroyed) return@launch
            val report = buildString {
                appendLine(env.formatReport(packageName))
                appendLine("Xposed Active: ${LocLabXposedStatus.isModuleActive()}")
                appendLine("Mode: ${app.prefs.runMode?.name ?: "UNSET"}")
                appendLine("Mock Permission: ${NoRootMockEngine.isMockLocationPermitted(this@RootDiagnosticsActivity)}")
                appendLine("Usage Access: ${NoRootMockEngine.hasUsageAccess(this@RootDiagnosticsActivity)}")
                appendLine("Targeted Apps: $targetCount")
                appendLine("Simulated Steps: ${app.prefs.dailyStepsCount}")
                appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}")
                if (grantStatus != null) appendLine("Authorize: $grantStatus")
            }.trimEnd()
            latestReport = report
            renderReport(report)
            app.controller.updateRootStatus(env.summaryLine())
        }
    }

    private companion object {
        val REPORT_LABELS = mapOf(
            "Package" to R.string.diag_package,
            "Root" to R.string.diag_root,
            "Xposed Active" to R.string.diag_xposed_active,
            "Mode" to R.string.diag_mode,
            "Mock Permission" to R.string.diag_mock_permission,
            "Usage Access" to R.string.diag_usage_access,
            "Targeted Apps" to R.string.diag_target_apps,
            "Simulated Steps" to R.string.diag_steps,
            "Version" to R.string.diag_version,
            "Device" to R.string.diag_device,
            "Authorize" to R.string.diag_authorize,
        )
    }
}
