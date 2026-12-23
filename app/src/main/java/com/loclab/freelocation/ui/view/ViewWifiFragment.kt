package com.loclab.freelocation.ui.view

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.FragmentViewListBinding
import com.loclab.freelocation.ui.MainFabHandler

class ViewWifiFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentViewListBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: SimpleInfoAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentViewListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = SimpleInfoAdapter(R.drawable.ic_wifi_nearby)
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter
        refreshWifi()
    }

    override fun onMainFabClick() {
        refreshWifi()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun refreshWifi() {
        val wm = requireContext().applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val rows = mutableListOf<Pair<String, String>>()
        runCatching {
            val info = wm?.connectionInfo
            if (info != null && !info.ssid.isNullOrBlank() && info.ssid != "<unknown ssid>") {
                rows += info.ssid.trim('"') to "${getString(R.string.label_connected)} • ${info.bssid ?: "-"} • ${info.rssi} dBm • ${info.frequency} MHz"
            }
        }
        runCatching {
            wm?.scanResults.orEmpty()
                .sortedByDescending { it.level }
                .forEach { sr ->
                    val name = sr.SSID.orEmpty().ifBlank { getString(R.string.label_hidden_wifi) }
                    rows += name to "${sr.BSSID} • ${sr.level} dBm • ${sr.frequency} MHz"
                }
        }
        adapter.submitList(rows)
        binding.tvEmpty.setText(R.string.msg_no_wifi)
        binding.tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
