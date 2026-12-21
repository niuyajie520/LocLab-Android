package com.loclab.freelocation.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.ActivityRootDiagnosticsBinding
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

    private fun runProbe(testGrant: Boolean) {
        lifecycleScope.launch {
            val (env, targetCount, grantStatus) = withContext(AppDispatchers.io) {
                val e = RootShell.detectEnvironment()
                val count = app.db.getTargetApps().size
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
            binding.tvReport.text = report
            app.controller.updateRootStatus(env.summaryLine())
        }
    }
}
