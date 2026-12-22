package com.loclab.freelocation.ui.nav

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.databinding.FragmentNavListBinding
import com.loclab.freelocation.databinding.ItemNavRowBinding
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.ui.settings.RootDiagnosticsActivity
import com.loclab.freelocation.ui.settings.SettingsActivity
import com.loclab.freelocation.ui.sync.CloudSyncActivity
import com.loclab.freelocation.ui.sync.TrashActivity
import com.loclab.freelocation.ui.settings.SetupGuideActivity
import com.loclab.freelocation.ui.settings.UpdateUi
import com.loclab.freelocation.util.AppUpdater
import kotlinx.coroutines.launch

/** 「我的」标签：运行模式、设置向导、设置、更新、诊断、备份、分享和关于。 */
class MeFragment : Fragment() {

    private var _binding: FragmentNavListBinding? = null
    private var modeRow: ItemNavRowBinding? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val b = FragmentNavListBinding.inflate(inflater, container, false)
        _binding = b
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = _binding ?: return
        val inflater = layoutInflater
        val main = activity as? MainActivity
        val app = LocLabApp.from(requireContext())

        NavSection.add(b.listContainer, inflater, null).apply {
            modeRow = row(R.drawable.ic_swap, getString(R.string.menu_run_mode), null) {
                main?.showRunModeDialog { renderMode() }
            }
            row(R.drawable.ic_guide, getString(R.string.title_setup_guide), getString(R.string.sum_setup_guide)) {
                SetupGuideActivity.open(requireActivity())
            }
            row(R.drawable.ic_settings, getString(R.string.menu_settings), getString(R.string.sum_settings)) {
                startActivity(Intent(requireContext(), SettingsActivity::class.java))
            }
        }
        NavSection.add(b.listContainer, inflater, getString(R.string.section_app)).apply {
            row(R.drawable.ic_update, getString(R.string.update_check), getString(R.string.update_check_summary)) {
                (activity as? androidx.appcompat.app.AppCompatActivity)?.let { UpdateUi.manualCheck(it) }
            }
            row(R.drawable.ic_root_diag, getString(R.string.menu_root_diagnostics), getString(R.string.pref_open_root_diag_summary)) {
                startActivity(Intent(requireContext(), RootDiagnosticsActivity::class.java))
            }
            row(R.drawable.ic_backup, getString(R.string.menu_data_backup), getString(R.string.pref_data_export_summary)) {
                main?.exportBackup()
            }
            row(R.drawable.ic_cloud, getString(R.string.pref_cloud_sync), getString(R.string.pref_cloud_sync_summary)) {
                startActivity(Intent(requireContext(), CloudSyncActivity::class.java))
            }
            row(R.drawable.ic_delete, getString(R.string.pref_trash), getString(R.string.pref_trash_summary)) {
                startActivity(Intent(requireContext(), TrashActivity::class.java))
            }
            row(R.drawable.ic_share, getString(R.string.menu_share_app), null) {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "LocLab v${BuildConfig.VERSION_NAME}\n${AppUpdater.RELEASES_URL}")
                }
                startActivity(Intent.createChooser(share, getString(R.string.menu_share_app)))
            }
            row(R.drawable.ic_info, getString(R.string.me_about), getString(R.string.me_about_summary, BuildConfig.VERSION_NAME)) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${AppUpdater.REPO}"))) }
            }
        }
        renderMode()
        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect { renderMode() }
        }
    }

    private fun renderMode() {
        val row = modeRow ?: return
        val ctx = context ?: return
        val summary = when (LocLabApp.from(ctx).prefs.runMode) {
            RunMode.ROOT -> getString(R.string.me_run_mode_current, getString(R.string.mode_root_title))
            RunMode.NOROOT -> getString(R.string.me_run_mode_current, getString(R.string.mode_noroot_title))
            null -> getString(R.string.me_run_mode_unset)
        }
        NavSection.setSummary(row, summary)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        modeRow = null
        _binding = null
    }
}
