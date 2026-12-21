package com.loclab.freelocation.ui.targeted

import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.databinding.ActivitySelectAppsBinding
import com.loclab.freelocation.databinding.ItemAppSelectBinding
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.AppIconCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SelectAppsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySelectAppsBinding
    private lateinit var app: LocLabApp
    private var appliedSkin: String = ""
    private val allApps = mutableListOf<TargetAppItem>()
    private val selectedPackages = mutableSetOf<String>()
    private lateinit var adapter: SelectAppAdapter
    private var showSystemApps = false
    private var filterJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        app = LocLabApp.from(this)
        binding = ActivitySelectAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SkinManager.applySystemBarAppearance(this, appliedSkin)

        setSupportActionBar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { finish() }
        SkinManager.styleToolbar(binding.toolbar)

        adapter = SelectAppAdapter(lifecycleScope, selectedPackages)
        binding.recyclerApps.layoutManager = LinearLayoutManager(this)
        binding.recyclerApps.setHasFixedSize(true)
        binding.recyclerApps.adapter = adapter

        binding.etSearchApps.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterJob?.cancel()
                val q = s?.toString().orEmpty()
                filterJob = lifecycleScope.launch {
                    delay(120L)
                    filter(q)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.fabDoneApps.setOnClickListener {
            val chosen = allApps.filter { it.packageName in selectedPackages }
            lifecycleScope.launch {
                withContext(AppDispatchers.io) { app.db.replaceTargetApps(chosen) }
                app.controller.refreshTargetedCount()
                finish()
            }
        }

        loadApps()
    }

    override fun onResume() {
        super.onResume()
        if (app.prefs.appSkin != appliedSkin) {
            recreate()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_select_apps, menu)
        menu.findItem(R.id.action_show_system)?.isChecked = showSystemApps
        SkinManager.styleMenuIcons(this, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_show_system) {
            showSystemApps = !showSystemApps
            item.isChecked = showSystemApps
            loadApps()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun loadApps() {
        lifecycleScope.launch {
            val (existing, loaded) = withContext(AppDispatchers.io) {
                val sel = app.db.getTargetApps().map { it.packageName }.toSet()
                val pm = packageManager
                val apps = pm.getInstalledApplications(0)
                    .filter {
                        it.packageName != packageName &&
                            (showSystemApps || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0)
                    }
                    .map { TargetAppItem(it.packageName, pm.getApplicationLabel(it).toString(), it.packageName in sel) }
                    .sortedBy { it.appName.lowercase() }
                sel to apps
            }
            if (selectedPackages.isEmpty()) selectedPackages.addAll(existing)
            allApps.clear()
            allApps.addAll(loaded)
            filter(binding.etSearchApps.text?.toString().orEmpty())
        }
    }

    private fun filter(q: String) {
        val needle = q.trim().lowercase()
        val list = if (needle.isEmpty()) allApps.toList() else allApps.filter {
            it.appName.lowercase().contains(needle) || it.packageName.lowercase().contains(needle)
        }
        adapter.submitList(list)
    }
}

private class SelectAppAdapter(
    private val scope: CoroutineScope,
    private val selected: MutableSet<String>
) : ListAdapter<TargetAppItem, SelectAppAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAppSelectBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val pm = holder.itemView.context.packageManager
        holder.binding.ivAppIcon.tag = item.packageName
        holder.binding.ivAppIcon.setImageResource(R.drawable.ic_target)
        scope.launch {
            val icon = AppIconCache.get(pm, item.packageName)
            if (icon != null && holder.binding.ivAppIcon.tag == item.packageName) {
                holder.binding.ivAppIcon.setImageDrawable(icon)
            }
        }
        holder.binding.tvAppName.text = item.appName
        holder.binding.tvPackageName.text = item.packageName
        holder.binding.cbSelected.setOnCheckedChangeListener(null)
        holder.binding.cbSelected.isChecked = item.packageName in selected
        val toggle = {
            if (item.packageName in selected) selected.remove(item.packageName)
            else selected.add(item.packageName)
            holder.binding.cbSelected.isChecked = item.packageName in selected
        }
        holder.binding.root.setOnClickListener { toggle() }
        holder.binding.cbSelected.setOnClickListener {
            if (holder.binding.cbSelected.isChecked) selected.add(item.packageName)
            else selected.remove(item.packageName)
        }
    }

    class VH(val binding: ItemAppSelectBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TargetAppItem>() {
            override fun areItemsTheSame(a: TargetAppItem, b: TargetAppItem): Boolean = a.packageName == b.packageName
            override fun areContentsTheSame(a: TargetAppItem, b: TargetAppItem): Boolean = a == b
        }
    }
}
