package com.loclab.freelocation.ui.dialogs

import android.content.Context
import android.view.LayoutInflater
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.databinding.DialogImportLocationBinding
import java.util.Locale

object ImportLocationDialog {

    fun show(
        context: Context,
        onImportFromFile: (() -> Unit)? = null,
        onConfirmed: (MockLocationItem) -> Unit
    ) {
        val binding = DialogImportLocationBinding.inflate(LayoutInflater.from(context))
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_import_title)
            .setView(binding.root)
            .setNeutralButton(R.string.action_import_from_file) { _, _ ->
                onImportFromFile?.invoke()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_parse, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = binding.etImportText.text?.toString().orEmpty()
                val parsed = CoordinateParser.parse(raw)
                if (parsed == null) {
                    Toast.makeText(context, R.string.msg_import_parse_failed, Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    showConfirm(context, parsed, onConfirmed)
                }
            }
        }
        dialog.show()
    }

    fun showConfirm(
        context: Context,
        item: MockLocationItem,
        onConfirmed: (MockLocationItem) -> Unit
    ) {
        val msg = String.format(
            Locale.US,
            "%s\n%s %.6f, %.6f\n%s: %.1f m\nCells(0) / WIFI(0)",
            item.name,
            context.getString(R.string.label_lat_lng),
            item.latitude,
            item.longitude,
            context.getString(R.string.field_altitude),
            item.altitude
        )
        AlertDialog.Builder(context)
            .setTitle(R.string.dialog_import_confirm_title)
            .setMessage(msg)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                onConfirmed(item)
            }
            .show()
    }
}
