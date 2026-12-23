package com.loclab.freelocation.ui.sync

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.ActivityTrashBinding
import com.loclab.freelocation.databinding.ItemTrashBinding
import com.loclab.freelocation.trash.TrashEntry
import com.loclab.freelocation.trash.TrashPolicy
import com.loclab.freelocation.trash.TrashTable
import com.loclab.freelocation.ui.SkinManager
import kotlinx.coroutines.launch

/** 回收站：删掉的地点/路线/Wi-Fi/环境快照保留 7 天，可恢复或彻底删除。 */
class TrashActivity : AppCompatActivity() {

    private lateinit var b: ActivityTrashBinding
    private val adapter = TrashAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        val skin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        b = ActivityTrashBinding.inflate(layoutInflater)
        setContentView(b.root)
        SkinManager.applySystemBarAppearance(this, skin)
        SkinManager.styleToolbar(b.toolbar)
        b.toolbar.setNavigationOnClickListener { finish() }
        b.toolbar.inflateMenu(R.menu.menu_trash)
        b.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_empty_trash) {
                confirmEmpty()
                true
            } else {
                false
            }
        }
        b.tvTrashHint.text = getString(R.string.trash_hint, TrashPolicy.RETENTION_DAYS)
        b.rvTrash.layoutManager = LinearLayoutManager(this)
        b.rvTrash.adapter = adapter
        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            val items = LocLabApp.from(this@TrashActivity).repo.trashEntries()
            adapter.submit(items)
            b.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            b.toolbar.menu.findItem(R.id.action_empty_trash)?.isEnabled = items.isNotEmpty()
        }
    }

    private fun restore(e: TrashEntry) {
        lifecycleScope.launch {
            val app = LocLabApp.from(this@TrashActivity)
            if (app.repo.restoreFromTrash(e.table, e.id)) {
                Toast.makeText(this@TrashActivity, getString(R.string.trash_restored, e.title), Toast.LENGTH_SHORT).show()
            }
            reload()
        }
    }

    private fun confirmDelete(e: TrashEntry) {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.trash_delete_confirm, e.title))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.trash_delete_forever) { _, _ ->
                lifecycleScope.launch {
                    LocLabApp.from(this@TrashActivity).repo.deleteFromTrash(e.table, e.id)
                    reload()
                }
            }
            .show()
    }

    private fun confirmEmpty() {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.trash_empty_confirm, adapter.itemCount))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.trash_empty_all) { _, _ ->
                lifecycleScope.launch {
                    val n = LocLabApp.from(this@TrashActivity).repo.emptyTrash()
                    Toast.makeText(this@TrashActivity, getString(R.string.trash_emptied, n), Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .show()
    }

    private inner class TrashAdapter : RecyclerView.Adapter<TrashAdapter.VH>() {
        private var items: List<TrashEntry> = emptyList()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(list: List<TrashEntry>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(val v: ItemTrashBinding) : RecyclerView.ViewHolder(v.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemTrashBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val e = items[position]
            val ctx = holder.itemView.context
            val (icon, kind) = when (e.table) {
                TrashTable.LOCATIONS -> R.drawable.ic_pin to R.string.trash_kind_location
                TrashTable.ROUTES -> R.drawable.ic_route to R.string.trash_kind_route
                TrashTable.WIFIS -> R.drawable.ic_wifi to R.string.trash_kind_wifi
                TrashTable.SNAPSHOTS -> R.drawable.ic_environment to R.string.trash_kind_snapshot
            }
            holder.v.ivKind.setImageResource(icon)
            holder.v.tvTitle.text = e.title.ifBlank { ctx.getString(kind) }
            val days = TrashPolicy.remainingDays(e.deletedAt)
            val parts = mutableListOf(ctx.getString(kind), ctx.resources.getQuantityString(R.plurals.trash_days_left, days, days))
            if (e.subtitle.isNotBlank() && e.subtitle != e.title) parts.add(1, e.subtitle)
            holder.v.tvSub.text = parts.joinToString(" · ")
            holder.v.btnRestore.setOnClickListener { restore(e) }
            holder.v.btnDelete.setOnClickListener { confirmDelete(e) }
        }
    }
}
