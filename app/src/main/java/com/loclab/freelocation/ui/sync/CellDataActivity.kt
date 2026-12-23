package com.loclab.freelocation.ui.sync

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.cell.CellDataConfig
import com.loclab.freelocation.cell.CellDataImporter
import com.loclab.freelocation.cell.CellTowerResolver
import com.loclab.freelocation.cell.OpenCellIdClient
import com.loclab.freelocation.databinding.ActivityCellDataBinding
import com.loclab.freelocation.ui.SkinManager
import kotlinx.coroutines.launch
import java.text.NumberFormat

/** 基站数据源：离线 OpenCelliD CSV 导入/清空 + 可选的在线查询 Key。 */
class CellDataActivity : AppCompatActivity() {

    private lateinit var b: ActivityCellDataBinding
    private lateinit var cfg: CellDataConfig

    private val pickCsv = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            saveMcc()
            CellDataImporter.import(this, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val skin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        b = ActivityCellDataBinding.inflate(layoutInflater)
        setContentView(b.root)
        SkinManager.applySystemBarAppearance(this, skin)
        SkinManager.styleToolbar(b.toolbar)
        b.toolbar.setNavigationOnClickListener { finish() }

        cfg = CellDataConfig(this)
        b.etMcc.setText(cfg.mccFilter)
        b.btnImport.setOnClickListener {
            pickCsv.launch(arrayOf("text/csv", "text/comma-separated-values", "application/gzip", "application/x-gzip", "application/octet-stream", "*/*"))
        }
        b.btnClear.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage(R.string.cell_clear_confirm)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.cell_clear) { _, _ -> CellDataImporter.clear(this) { renderOffline() } }
                .show()
        }

        b.swOnline.isChecked = cfg.openCellIdEnabled
        b.etKey.setText(cfg.openCellIdKey)
        b.swOnline.setOnCheckedChangeListener { _, on ->
            cfg.openCellIdEnabled = on
            CellTowerResolver.reload()
            onCellSourceChanged()
        }
        b.btnSaveKey.setOnClickListener { saveAndTestKey() }

        lifecycleScope.launch {
            CellDataImporter.state.collect { st -> renderImport(st) }
        }
        renderOffline()
    }

    override fun onPause() {
        super.onPause()
        saveMcc()
    }

    private fun saveMcc() {
        cfg.mccFilter = b.etMcc.text?.toString().orEmpty()
    }

    private fun onCellSourceChanged() {
        LocLabApp.from(this).controller.onCellConfigChanged()
    }

    private fun renderOffline() {
        val n = cfg.offlineCount
        b.tvOfflineStatus.text = if (n > 0) getString(R.string.cell_offline_count, NumberFormat.getIntegerInstance().format(n))
        else getString(R.string.cell_offline_none)
        b.btnClear.isEnabled = n > 0
    }

    private fun renderImport(st: CellDataImporter.State) {
        val running = st is CellDataImporter.State.Running
        b.importProgress.visibility = if (running) View.VISIBLE else View.GONE
        b.btnImport.isEnabled = !running
        b.btnImport.alpha = if (running) 0.4f else 1f
        when (st) {
            is CellDataImporter.State.Running ->
                b.tvOfflineStatus.text = getString(R.string.cell_importing, NumberFormat.getIntegerInstance().format(st.imported))
            is CellDataImporter.State.Done -> {
                renderOffline()
                Toast.makeText(this, getString(R.string.cell_import_done, st.imported), Toast.LENGTH_LONG).show()
                onCellSourceChanged()
            }
            is CellDataImporter.State.Failed -> {
                renderOffline()
                Toast.makeText(this, getString(R.string.cell_import_failed, st.reason), Toast.LENGTH_LONG).show()
            }
            CellDataImporter.State.Idle -> renderOffline()
        }
    }

    private fun saveAndTestKey() {
        val key = b.etKey.text?.toString().orEmpty().trim()
        cfg.openCellIdKey = key
        CellTowerResolver.reload()
        if (key.isEmpty()) {
            onCellSourceChanged()
            return
        }
        b.btnSaveKey.isEnabled = false
        lifecycleScope.launch {
            // 用当前模拟位置测试；没有就用一个公开地标（杭州西湖）
            val loc = LocLabApp.from(this@CellDataActivity).controller.snapshot.value.currentLocation
            val res = OpenCellIdClient(key).query(loc?.latitude ?: 30.2431, loc?.longitude ?: 120.1495)
            b.btnSaveKey.isEnabled = true
            val msg = when (res) {
                is OpenCellIdClient.Result.Ok -> getString(R.string.cell_online_ok, res.cells.size)
                is OpenCellIdClient.Result.Failed -> getString(R.string.cell_online_failed, res.detail)
            }
            Toast.makeText(this@CellDataActivity, msg, Toast.LENGTH_LONG).show()
            onCellSourceChanged()
        }
    }
}
