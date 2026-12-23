package com.loclab.freelocation.ui.sync

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.ActivityCloudSyncBinding
import com.loclab.freelocation.sync.CloudDriveSafSync
import com.loclab.freelocation.sync.CloudSyncManager
import com.loclab.freelocation.sync.SyncBackend
import com.loclab.freelocation.sync.SyncError
import com.loclab.freelocation.sync.SyncErrorCode
import com.loclab.freelocation.sync.SyncOutcome
import com.loclab.freelocation.sync.WebDavSyncClient
import com.loclab.freelocation.ui.SkinManager
import kotlinx.coroutines.launch

/** 云同步：系统云盘（SAF）/ WebDAV / GitHub Gist，一键双向合并。 */
class CloudSyncActivity : AppCompatActivity() {

    private lateinit var b: ActivityCloudSyncBinding
    private lateinit var manager: CloudSyncManager
    private var busy = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { onSafPicked(it, isFolder = true) }
    }
    private val createFile = registerForActivityResult(ActivityResultContracts.CreateDocument(CloudDriveSafSync.MIME_JSON)) { uri ->
        uri?.let { onSafPicked(it, isFolder = false) }
    }
    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSafPicked(it, isFolder = false) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val skin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        b = ActivityCloudSyncBinding.inflate(layoutInflater)
        setContentView(b.root)
        SkinManager.applySystemBarAppearance(this, skin)
        SkinManager.styleToolbar(b.toolbar)
        b.toolbar.setNavigationOnClickListener { finish() }

        val app = LocLabApp.from(this)
        manager = CloudSyncManager(this, app.repo)
        val cfg = manager.config

        b.btnSafFolder.setOnClickListener { pickFolder.launch(null) }
        b.btnSafNewFile.setOnClickListener { createFile.launch(CloudDriveSafSync.DEFAULT_FILE_NAME) }
        b.btnSafOpenFile.setOnClickListener { openFile.launch(arrayOf(CloudDriveSafSync.MIME_JSON, "text/plain", "application/octet-stream")) }
        b.btnSafSync.setOnClickListener { runSync(SyncBackend.CLOUD_DRIVE_SAF) }
        b.btnSafTest.setOnClickListener { runTest(SyncBackend.CLOUD_DRIVE_SAF) }

        b.etWebDavUrl.setText(cfg.webDavUrl)
        b.etWebDavUser.setText(cfg.webDavUser)
        b.etWebDavPass.setText(cfg.webDavPassword)
        setupCollapse(b.headerWebDav, b.bodyWebDav, b.ivWebDavArrow, expanded = cfg.hasWebDav)
        b.btnWebDavTest.setOnClickListener { if (saveWebDav()) runTest(SyncBackend.WEBDAV) }
        b.btnWebDavSync.setOnClickListener { if (saveWebDav()) runSync(SyncBackend.WEBDAV) }

        b.etGistToken.setText(cfg.githubToken)
        b.etGistId.setText(cfg.gistId)
        setupCollapse(b.headerGist, b.bodyGist, b.ivGistArrow, expanded = cfg.hasGist)
        b.btnGistTest.setOnClickListener { saveGist(); runTest(SyncBackend.GITHUB_GIST) }
        b.btnGistSync.setOnClickListener { saveGist(); runSync(SyncBackend.GITHUB_GIST) }

        b.btnHistory.setOnClickListener { showHistory() }
        render()
    }

    private fun setupCollapse(header: View, body: View, arrow: ImageView, expanded: Boolean) {
        fun apply(open: Boolean) {
            body.visibility = if (open) View.VISIBLE else View.GONE
            arrow.rotation = if (open) 180f else 0f
        }
        apply(expanded)
        header.setOnClickListener { apply(body.visibility != View.VISIBLE) }
    }

    private fun onSafPicked(uri: Uri, isFolder: Boolean) {
        val cfg = manager.config
        if (!CloudDriveSafSync.persistPermission(this, uri)) {
            Toast.makeText(this, R.string.sync_err_no_permission, Toast.LENGTH_LONG).show()
            return
        }
        val old = cfg.safUri
        if (old.isNotBlank() && old != uri.toString()) CloudDriveSafSync.releasePermission(this, Uri.parse(old))
        cfg.safUri = uri.toString()
        cfg.safIsFolder = isFolder
        cfg.safDisplayName = CloudDriveSafSync.displayName(this, uri, isFolder)
        render()
    }

    private fun saveWebDav(): Boolean {
        val cfg = manager.config
        val url = b.etWebDavUrl.text?.toString().orEmpty()
        val (_, err) = WebDavSyncClient.parseBaseUrl(url)
        if (err != null) {
            b.tilWebDavUrl.error = getString(if (err == SyncErrorCode.INSECURE_URL) R.string.sync_err_insecure_url else R.string.sync_err_bad_url)
            return false
        }
        b.tilWebDavUrl.error = null
        cfg.webDavUrl = url
        cfg.webDavUser = b.etWebDavUser.text?.toString().orEmpty()
        cfg.webDavPassword = b.etWebDavPass.text?.toString().orEmpty()
        render()
        return true
    }

    private fun saveGist() {
        val cfg = manager.config
        cfg.githubToken = b.etGistToken.text?.toString().orEmpty()
        cfg.gistId = b.etGistId.text?.toString().orEmpty()
        render()
    }

    private fun render() {
        val cfg = manager.config
        b.tvSafStatus.text = if (!cfg.hasSaf) {
            getString(R.string.sync_not_set)
        } else {
            val uri = Uri.parse(cfg.safUri)
            val provider = CloudDriveSafSync.providerLabel(uri) ?: getString(R.string.sync_saf_provider_other)
            val kind = getString(if (cfg.safIsFolder) R.string.sync_saf_kind_folder else R.string.sync_saf_kind_file)
            getString(R.string.sync_saf_status, provider, kind, cfg.safDisplayName)
        }
        setEnabled(b.btnSafSync, cfg.hasSaf && !busy)
        setEnabled(b.btnSafTest, cfg.hasSaf && !busy)
        b.tvWebDavStatus.text = statusLine(SyncBackend.WEBDAV, cfg.hasWebDav)
        b.tvGistStatus.text = statusLine(SyncBackend.GITHUB_GIST, cfg.hasGist)
        listOf(b.btnWebDavSync, b.btnWebDavTest, b.btnGistSync, b.btnGistTest).forEach { setEnabled(it, !busy) }
        b.progress.visibility = if (busy) View.VISIBLE else View.INVISIBLE
    }

    /** 填充色按钮禁用时颜色不变，用透明度区分。 */
    private fun setEnabled(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        v.alpha = if (enabled) 1f else 0.4f
    }

    private fun statusLine(kind: SyncBackend, configured: Boolean): String {
        if (!configured) return getString(R.string.sync_not_set)
        val last = manager.config.log().firstOrNull { it.backend == kind } ?: return getString(R.string.sync_configured)
        val ago = DateUtils.getRelativeTimeSpanString(last.at).toString()
        return getString(if (last.ok) R.string.sync_last_ok else R.string.sync_last_failed, ago)
    }

    private fun runTest(kind: SyncBackend) {
        if (busy) return
        busy = true
        render()
        lifecycleScope.launch {
            val err = runCatching { manager.test(kind) }.getOrElse { SyncError(SyncErrorCode.IO, it.javaClass.simpleName) }
            busy = false
            render()
            if (err == null) Toast.makeText(this@CloudSyncActivity, R.string.sync_test_ok, Toast.LENGTH_SHORT).show()
            else showError(err)
        }
    }

    private fun runSync(kind: SyncBackend) {
        if (busy) return
        busy = true
        render()
        lifecycleScope.launch {
            val outcome = runCatching { manager.sync(kind) }
                .getOrElse { SyncOutcome.Failure(SyncError(SyncErrorCode.IO, it.javaClass.simpleName)) }
            busy = false
            render()
            when (outcome) {
                is SyncOutcome.Success -> {
                    LocLabApp.from(this@CloudSyncActivity).controller.refreshTargetedCount()
                    val msg = if (outcome.firstSync) getString(R.string.sync_ok_first, outcome.mergedTotal)
                    else getString(R.string.sync_ok, outcome.addedLocally, outcome.mergedTotal)
                    MaterialAlertDialogBuilder(this@CloudSyncActivity)
                        .setTitle(R.string.sync_done_title)
                        .setMessage(msg)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
                is SyncOutcome.Failure -> showError(outcome.error, outcome.addedLocally)
            }
        }
    }

    private fun showError(err: SyncError, addedLocally: Int = 0) {
        val sb = StringBuilder(errorText(err.code))
        if (err.detail.isNotBlank()) sb.append(" (").append(err.detail).append(')')
        if (addedLocally > 0) sb.append("\n\n").append(getString(R.string.sync_err_partial, addedLocally))
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sync_failed_title)
            .setMessage(sb.toString())
            .setPositiveButton(android.R.string.ok, null)
        if (err.code == SyncErrorCode.NO_PERMISSION || (err.code == SyncErrorCode.NOT_FOUND && manager.config.hasSaf)) {
            dlg.setNeutralButton(R.string.sync_repick) { _, _ ->
                if (manager.config.safIsFolder) pickFolder.launch(null)
                else openFile.launch(arrayOf(CloudDriveSafSync.MIME_JSON, "text/plain", "application/octet-stream"))
            }
        }
        dlg.show()
    }

    private fun errorText(code: SyncErrorCode): String = getString(
        when (code) {
            SyncErrorCode.NOT_CONFIGURED -> R.string.sync_err_not_configured
            SyncErrorCode.NO_PERMISSION -> R.string.sync_err_no_permission
            SyncErrorCode.INSECURE_URL -> R.string.sync_err_insecure_url
            SyncErrorCode.AUTH -> R.string.sync_err_auth
            SyncErrorCode.NOT_FOUND -> R.string.sync_err_not_found
            SyncErrorCode.NOT_A_BACKUP -> R.string.sync_err_not_backup
            SyncErrorCode.HTTP -> R.string.sync_err_http
            SyncErrorCode.NETWORK -> R.string.sync_err_network
            SyncErrorCode.IO -> R.string.sync_err_io
        }
    )

    private fun backendName(kind: SyncBackend): String = getString(
        when (kind) {
            SyncBackend.CLOUD_DRIVE_SAF -> R.string.sync_saf_short
            SyncBackend.WEBDAV -> R.string.sync_webdav_title
            SyncBackend.GITHUB_GIST -> R.string.sync_gist_short
        }
    )

    /** 同步历史：本机最近 20 次记录 + 当前云盘/WebDAV/Gist 上的历史版本。 */
    private fun showHistory() {
        val cfg = manager.config
        lifecycleScope.launch {
            val sb = StringBuilder()
            val log = cfg.log()
            sb.append(getString(R.string.sync_history_local)).append('\n')
            if (log.isEmpty()) sb.append(getString(R.string.sync_history_empty)).append('\n')
            log.forEach { e ->
                val time = DateUtils.formatDateTime(this@CloudSyncActivity, e.at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                val result = if (e.ok) getString(R.string.sync_history_ok, e.added, e.total)
                else errorText(e.error ?: SyncErrorCode.IO)
                sb.append("• ").append(time).append("  ").append(backendName(e.backend)).append("  ").append(result).append('\n')
            }
            SyncBackend.entries.forEach { kind ->
                val configured = when (kind) {
                    SyncBackend.CLOUD_DRIVE_SAF -> cfg.hasSaf
                    SyncBackend.WEBDAV -> cfg.hasWebDav
                    SyncBackend.GITHUB_GIST -> cfg.hasGist
                }
                if (!configured) return@forEach
                val files = manager.listHistory(kind).getOrNull() ?: return@forEach
                if (files.isEmpty()) return@forEach
                sb.append('\n').append(getString(R.string.sync_history_remote, backendName(kind))).append('\n')
                files.take(15).forEach { f ->
                    sb.append("• ").append(f.name)
                    if (f.updatedAt > 0) {
                        sb.append("  ").append(
                            DateUtils.formatDateTime(this@CloudSyncActivity, f.updatedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                        )
                    }
                    if (f.sizeBytes > 0) sb.append("  ").append(Formatter.formatShortFileSize(this@CloudSyncActivity, f.sizeBytes))
                    sb.append('\n')
                }
            }
            MaterialAlertDialogBuilder(this@CloudSyncActivity)
                .setTitle(R.string.sync_history)
                .setMessage(sb.toString().trimEnd())
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.sync_history_clear) { _, _ -> cfg.clearLog(); render() }
                .show()
        }
    }
}
