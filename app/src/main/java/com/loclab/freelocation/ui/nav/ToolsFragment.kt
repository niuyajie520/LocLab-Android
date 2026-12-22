package com.loclab.freelocation.ui.nav

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.FragmentNavListBinding
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.ui.ai.AiChatActivity
import com.loclab.freelocation.ui.run.CampusRunActivity

/** 「环境与工具」标签：校园跑、环境快照、Wi‑Fi 模拟、独立模拟、查看类页面和 AI 助手的入口。 */
class ToolsFragment : Fragment() {

    private var _binding: FragmentNavListBinding? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val b = FragmentNavListBinding.inflate(inflater, container, false)
        _binding = b
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = _binding ?: return
        val inflater = layoutInflater
        val main = activity as? MainActivity

        NavSection.add(b.listContainer, inflater, null).apply {
            row(R.drawable.ic_run, getString(R.string.nav_campus_run), getString(R.string.nav_campus_run_desc)) {
                startActivity(Intent(requireContext(), CampusRunActivity::class.java))
            }
            row(R.drawable.ic_environment, getString(R.string.menu_environment), getString(R.string.sum_environment)) {
                main?.openSubPage(R.id.nav_environment)
            }
            row(R.drawable.ic_wifi, getString(R.string.menu_mock_wifi), getString(R.string.sum_mock_wifi)) {
                main?.openSubPage(R.id.nav_mock_wifi)
            }
            row(R.drawable.ic_target, getString(R.string.menu_mock_targeted), getString(R.string.sum_targeted)) {
                main?.openSubPage(R.id.nav_mock_targeted)
            }
        }
        NavSection.add(b.listContainer, inflater, getString(R.string.menu_section_view)).apply {
            row(R.drawable.ic_satellite, getString(R.string.menu_gps_location), getString(R.string.sum_view_gps)) {
                main?.openSubPage(R.id.nav_view_gps)
            }
            row(R.drawable.ic_cell, getString(R.string.menu_nearby_cell), getString(R.string.sum_view_cell)) {
                main?.openSubPage(R.id.nav_view_cell)
            }
            row(R.drawable.ic_wifi_nearby, getString(R.string.menu_nearby_wifi), getString(R.string.sum_view_wifi)) {
                main?.openSubPage(R.id.nav_view_wifi)
            }
        }
        NavSection.add(b.listContainer, inflater, getString(R.string.menu_section_ai)).apply {
            row(R.drawable.ic_ai, getString(R.string.title_ai_assistant), getString(R.string.sum_ai)) {
                startActivity(Intent(requireContext(), AiChatActivity::class.java))
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
