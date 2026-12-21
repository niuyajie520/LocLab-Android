package com.loclab.freelocation.ui.targeted

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.databinding.FragmentMockTargetedBinding
import com.loclab.freelocation.databinding.ItemInfoCardBinding
import com.loclab.freelocation.ui.MainFabHandler
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.AppIconCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MockTargetedFragment : Fragment(), MainFabHandler {

    private var _binding: FragmentMockTargetedBinding? = null
    private val binding get() = _binding!!
    private lateinit var app: LocLabApp
    private lateinit var adapter: TargetedAppAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMockTargetedBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        app = LocLabApp.from(requireContext())
        adapter = TargetedAppAdapter(viewLifecycleOwner.lifecycleScope) { pkg ->
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(AppDispatchers.io) { app.db.removeTargetApp(pkg) }
                app.controller.refreshTargetedCount()
                reload()
            }
        }
        binding.recyclerTargeted.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerTargeted.setHasFixedSize(true)
        binding.recyclerTargeted.adapter = adapter
        binding.btnClearTargeted.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(AppDispatchers.io) { app.db.clearTargetApps() }
                app.controller.refreshTargetedCount()
                reload()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            app.controller.snapshot.collect { snap ->
                _binding?.tvTargetedNotice?.visibility = if (snap.activeMode == RunMode.ROOT) View.GONE else View.VISIBLE
            }
        }
    }

    override fun onResume() {
        super.onResume()
        binding.tvTargetedNotice.visibility = if (app.prefs.runMode == RunMode.ROOT) View.GONE else View.VISIBLE
        reload()
    }

    override fun onMainFabClick() {
        startActivity(Intent(requireContext(), SelectAppsActivity::class.java))
    }

    private fun reload() {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = withContext(AppDispatchers.io) { app.db.getTargetApps() }
            val b = _binding ?: return@launch
            adapter.submitList(list)
            b.tvTargetedCount.text = getString(R.string.label_targeted_apps_count, list.size)
            b.tvEmptyTargeted.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

private class TargetedAppAdapter(
    private val scope: CoroutineScope,
    private val onRemove: (String) -> Unit
) : ListAdapter<TargetAppItem, TargetedAppAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemInfoCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.binding.ivIcon.tag = item.packageName
        holder.binding.ivIcon.setImageResource(R.drawable.ic_target)
        val pm = holder.itemView.context.packageManager
        scope.launch {
            val icon = AppIconCache.get(pm, item.packageName)
            if (icon != null && holder.binding.ivIcon.tag == item.packageName) {
                holder.binding.ivIcon.setImageDrawable(icon)
            }
        }
        holder.binding.tvTitle.text = item.appName
        holder.binding.tvSubtitle.text = item.packageName
        holder.binding.btnAction.visibility = View.VISIBLE
        holder.binding.btnAction.setOnClickListener { onRemove(item.packageName) }
    }

    class VH(val binding: ItemInfoCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TargetAppItem>() {
            override fun areItemsTheSame(a: TargetAppItem, b: TargetAppItem): Boolean = a.packageName == b.packageName
            override fun areContentsTheSame(a: TargetAppItem, b: TargetAppItem): Boolean = a == b
        }
    }
}
