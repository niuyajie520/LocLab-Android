package com.loclab.freelocation.ui.dialogs

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/** 弹窗里的单个输入框：统一的描边样式和左右边距。把 [view] 交给 setView，从 [input] 取值。 */
class DialogField(
    context: Context,
    hint: CharSequence?,
    value: CharSequence = "",
    inputType: Int = InputType.TYPE_CLASS_TEXT,
) {
    private val layout = TextInputLayout(context).apply { this.hint = hint }

    val input: EditText = TextInputEditText(layout.context).apply {
        this.inputType = inputType
        isSingleLine = true
        setText(value)
        setSelection(text?.length ?: 0)
    }

    val view: View = FrameLayout(context).apply {
        val side = (24 * resources.displayMetrics.density).toInt()
        setPadding(side, side / 3, side, 0)
        layout.addView(input)
        addView(layout)
    }
}
