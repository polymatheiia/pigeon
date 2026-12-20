package dev.quemachine.unifiedmessenger

import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

private const val PIN_LENGTH = 6

/**
 * The form of a user_input step. It answers at most once: a second tap on a PIN
 * would spend a second attempt.
 */
fun stepForm(context: Context, step: Step, submit: (Map<String, String>) -> Unit): View {
    val gap = context.resources.getDimensionPixelSize(R.dimen.space_m)
    val form = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val side = context.resources.getDimensionPixelSize(R.dimen.space_l)
        setPadding(side, side, side, side)
    }
    fun place(view: View) {
        form.addView(view, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = gap })
    }
    place(Ui.label(context, step.instructions))

    val controls = mutableListOf<View>()
    var answered = false
    fun answer(input: Map<String, String>) {
        if (answered) return
        answered = true
        controls.forEach { it.isEnabled = false }
        submit(input)
    }
    fun button(label: String, kind: Look.Kind = Look.Kind.FILLED, onClick: () -> Unit) = Look.of(context).button(kind).apply {
        text = label
        setOnClickListener { onClick() }
        controls.add(this)
        place(this)
    }

    val field = step.fields.firstOrNull()
    when (field?.id) {
        "history" -> field.options.forEachIndexed { index, option ->
            // The first is the main one; the others sit beside it.
            button(option.replaceFirstChar(Char::uppercase), if (index == 0) Look.Kind.FILLED else Look.Kind.TONAL) { answer(mapOf("history" to option)) }
        }
        "pin" -> {
            val pin = EditText(context).apply {
                id = R.id.pin
                hint = context.getString(R.string.thread_pin)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                filters = arrayOf(InputFilter.LengthFilter(PIN_LENGTH))
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                controls.add(this)
                place(Ui.fieldLabel(context, context.getString(R.string.thread_pin), this))
                place(this)
            }
            val send = button(context.getString(R.string.thread_submit_pin)) {
                val entered = pin.text.toString()
                pin.text.clear()
                answer(mapOf("pin" to entered))
            }
            send.isEnabled = false
            pin.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(text: Editable) {
                    send.isEnabled = !answered && text.length == PIN_LENGTH && text.all(Char::isDigit)
                }
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            })
            button(context.getString(R.string.thread_skip_history), Look.Kind.TONAL) { answer(mapOf("history" to "skip")) }
        }
        else -> place(Ui.label(context, context.getString(R.string.thread_this_step_is_not_supported)))
    }
    return android.widget.ScrollView(context).apply {
        isFillViewport = true
        addView(form, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}
