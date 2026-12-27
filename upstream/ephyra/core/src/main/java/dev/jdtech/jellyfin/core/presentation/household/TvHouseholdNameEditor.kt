package dev.jdtech.jellyfin.core.presentation.household

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.widget.doAfterTextChanged
import dev.jdtech.jellyfin.core.R

/** TV-only editor: native input and explicit save share one Android focus graph. */
private class TvNameForm(context: Context) : LinearLayout(context) {
    val input = EditText(context)
    val save = Button(context)
    val cancel = Button(context)
    var changed: (String) -> Unit = {}
    var submitted: () -> Unit = {}
    var cancelled: () -> Unit = {}
    private var syncing = false
    private var busy = true

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun leaveInput(): Boolean {
        if (!save.isEnabled) return false
        val manager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.hideSoftInputFromWindow(input.windowToken, 0)
        return save.requestFocus()
    }

    private fun focusStyle(view: View) {
        fun background(fill: Int, stroke: Int) = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(8).toFloat()
            setStroke(dp(2), stroke)
        }
        view.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled),
                background(Color.rgb(22, 23, 26), Color.rgb(65, 65, 69)))
            addState(intArrayOf(android.R.attr.state_focused),
                background(Color.rgb(64, 53, 36), Color.rgb(216, 187, 131)))
            addState(intArrayOf(),
                background(Color.rgb(41, 42, 45), Color.rgb(140, 137, 131)))
        }
        view.setPadding(dp(16), dp(10), dp(16), dp(10))
    }

    init {
        orientation = VERTICAL
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        input.id = View.generateViewId()
        save.id = View.generateViewId()
        cancel.id = View.generateViewId()
        input.setSingleLine(true)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        input.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        input.filters = arrayOf(InputFilter.LengthFilter(80))
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(Color.LTGRAY)
        input.nextFocusDownId = save.id
        input.nextFocusForwardId = save.id
        save.nextFocusUpId = input.id
        cancel.nextFocusUpId = input.id
        save.nextFocusRightId = cancel.id
        cancel.nextFocusLeftId = save.id
        for (button in listOf(save, cancel)) {
            button.isAllCaps = false
            button.setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Color.rgb(125, 125, 125), Color.rgb(230, 228, 224)),
            ))
            button.isFocusable = true
            button.minHeight = dp(48)
            focusStyle(button)
        }
        focusStyle(input)
        addView(input, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(save, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            addView(cancel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        input.doAfterTextChanged { editable ->
            val value = editable?.toString().orEmpty()
            save.isEnabled = !busy && value.isNotBlank()
            if (!syncing) changed(value)
        }
        input.setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && save.isEnabled) {
                if (event.action == KeyEvent.ACTION_DOWN) leaveInput()
                true
            } else false
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) leaveInput() else false
        }
        save.setOnClickListener { if (save.isEnabled) submitted() }
        cancel.setOnClickListener { if (cancel.isEnabled) cancelled() }
    }

    fun bind(name: String, isBusy: Boolean, editing: Boolean, hint: String, saveLabel: String, cancelLabel: String, handoffFocus: Boolean) {
        // During a committed TV return, keep the native form from reclaiming
        // focus when its previous save button becomes disabled or text clears.
        // Re-enable ordinary native focus as soon as Compose handoff completes.
        if (handoffFocus) {
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            for (view in listOf(input, save, cancel)) view.isFocusable = false
            if (hasFocus()) clearFocus()
        }
        busy = isBusy
        input.hint = hint
        save.text = saveLabel
        cancel.text = cancelLabel
        if (input.text.toString() != name) {
            syncing = true
            input.setText(name)
            input.setSelection(input.text.length)
            syncing = false
        }
        input.isEnabled = !busy
        save.isEnabled = !busy && name.isNotBlank()
        cancel.isEnabled = !busy && editing
        if (!handoffFocus) {
            descendantFocusability = FOCUS_AFTER_DESCENDANTS
            input.isFocusableInTouchMode = true
            save.isFocusable = true
            cancel.isFocusable = true
        }
    }
}

@Composable
internal fun TvHouseholdNameEditor(
    name: String,
    busy: Boolean,
    editing: Boolean,
    handoffFocus: Boolean,
    onNameChange: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val changed by rememberUpdatedState(onNameChange)
    val saved by rememberUpdatedState(onSave)
    val cancelled by rememberUpdatedState(onCancel)
    val hint = stringResource(R.string.erk_household_name)
    val saveLabel = stringResource(if (editing) R.string.erk_household_save else R.string.erk_household_add)
    val cancelLabel = stringResource(R.string.erk_household_cancel)
    AndroidView(
        factory = { TvNameForm(it) },
        modifier = Modifier.fillMaxWidth(),
        update = { form ->
            form.changed = { changed(it) }
            form.submitted = { saved() }
            form.cancelled = { cancelled() }
            form.bind(name, busy, editing, hint, saveLabel, cancelLabel, handoffFocus)
        },
    )
}
