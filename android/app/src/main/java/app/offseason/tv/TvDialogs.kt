package app.offseason.tv

import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import app.offseason.R

/* The TV's dialogs: every one opens with the focus somewhere harmless. */

private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/** A readable width, rather than as wide as the longest line. */
private fun AlertDialog.fitTv(): AlertDialog = apply {
    window?.setLayout(context.dp(DIALOG_WIDTH_DP), WRAP_CONTENT)
    // The message's text appearance would otherwise bring back the system font.
    findViewById<TextView>(android.R.id.message)?.typeface = ResourcesCompat.getFont(context, R.font.jakarta_regular)
}

/** Shows a dialog holding [form], with the first field focused. */
fun AlertDialog.Builder.showForm(form: TvForm): AlertDialog = show().fitTv().also { form.focusFirst() }

private const val DIALOG_WIDTH_DP = 600

private fun View.takeFocus() {
    requestFocus()
    // The dialog's own scroll view grabs the focus on the first layout otherwise.
    post { requestFocus() }
}

/** [focus] picks the button that gets the remote first; [danger] is the one that destroys. */
fun AlertDialog.Builder.showOnTv(
    focus: Int = DialogInterface.BUTTON_NEGATIVE,
    danger: Int? = null,
): AlertDialog {
    val dialog = show().fitTv()
    danger?.let { dialog.getButton(it) }?.apply {
        setBackgroundResource(R.drawable.tv_button_danger)
        setTextColor(ContextCompat.getColorStateList(context, R.color.tv_button_danger_text))
    }
    dialog.getButton(focus)?.takeFocus()
    return dialog
}

private fun Context.column(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(24), dp(8), dp(24), dp(8))
    clipToPadding = false
}

private fun Context.scrolling(content: View): ScrollView = ScrollView(this).apply {
    clipToPadding = false
    addView(content)
}

private fun Context.note(text: String): TextView = TextView(this).apply {
    this.text = text
    textSize = 16f
    setTextColor(ContextCompat.getColor(context, R.color.text_muted))
}

/** A list to pick from, as full buttons so the focused one is unmistakable. */
fun AlertDialog.Builder.showChoices(
    context: Context,
    message: String?,
    labels: List<String>,
    chosen: (Int) -> Unit,
): AlertDialog {
    val column = context.column()
    message?.let { column.addView(context.note(it)) }
    lateinit var dialog: AlertDialog
    val rows = labels.mapIndexed { index, label ->
        Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.tv_row)
            setTextColor(ContextCompat.getColorStateList(context, R.color.tv_row_text))
            setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
            setOnClickListener {
                dialog.dismiss()
                chosen(index)
            }
            column.addView(
                this,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
            )
        }
    }
    dialog = setView(context.scrolling(column)).show().fitTv()
    rows.firstOrNull()?.takeFocus()
    return dialog
}

/** A long report: up and down scroll it from the button underneath. */
fun AlertDialog.Builder.showReport(context: Context, text: String): AlertDialog {
    val column = context.column()
    column.addView(context.note(text))
    val scroll = context.scrolling(column).apply { isFocusable = true }
    return setView(scroll)
        .setPositiveButton("OK", null)
        .showOnTv(focus = DialogInterface.BUTTON_POSITIVE)
}

/** Labelled text fields, in order. Call the result to read what is in them. */
class TvForm(private val context: Context) {
    private val column = context.column()
    val view: View = context.scrolling(column)
    private var first: View? = null

    fun focusFirst() {
        first?.takeFocus()
    }

    fun note(text: String) {
        column.addView(context.note(text))
    }

    fun field(label: String, value: String, type: Int = InputType.TYPE_TEXT_VARIATION_URI, lines: Int = 1): () -> String {
        column.addView(
            context.note(label),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        val edit = EditText(context).apply {
            setText(value)
            textSize = 16f
            setTextColor(ContextCompat.getColor(context, R.color.text))
            setBackgroundResource(R.drawable.tv_field)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            minLines = lines
            inputType = when {
                type == InputType.TYPE_CLASS_NUMBER -> type
                lines > 1 -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT or type
            }
        }
        column.addView(edit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        if (first == null) first = edit
        return { edit.text.toString() }
    }
}
