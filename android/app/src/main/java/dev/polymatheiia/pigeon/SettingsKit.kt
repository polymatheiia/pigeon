package dev.polymatheiia.pigeon

import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView

/**
 * The building blocks of the settings screen, made on one screen's look: sizes are dimens (so they follow the font
 * size), text uses the type scale, buttons and choices take the accent. A section is built from these and keeps its
 * own views, so it can be built alone into any column.
 */
internal class SettingsKit(val screen: ThemedActivity) {
    val look get() = screen.look
    val palette get() = look.palette
    val dark get() = look.dark

    fun string(@androidx.annotation.StringRes id: Int, vararg args: Any): String = screen.getString(id, *args)

    fun px(dimen: Int) = screen.resources.getDimensionPixelSize(dimen)
    fun dp(value: Int) = Math.round(value * screen.resources.displayMetrics.density)

    fun text(parent: ViewGroup, value: String, appearance: Int = R.style.TextAppearance_App_Body) =
        TextView(screen).also {
            it.text = value
            it.setTextAppearance(appearance)
            it.setPadding(0, px(R.dimen.space_xs), 0, px(R.dimen.space_xs))
            parent.addView(it)
        }

    /** Where a screen says why something failed, hidden until then. */
    fun errorBanner() = TextView(screen, null, 0, R.style.App_Banner_Danger).also {
        it.id = R.id.error
        it.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        it.setTextIsSelectable(true)
        it.visibility = View.GONE
    }

    fun heading(parent: ViewGroup, title: String) {
        text(parent, title, R.style.TextAppearance_App_Heading).apply {
            isAccessibilityHeading = true
            setPadding(0, px(R.dimen.space_xl), 0, px(R.dimen.space_s))
        }
    }

    fun button(parent: ViewGroup, label: String, id: Int = 0, description: String? = null, kind: Look.Kind = Look.Kind.TONAL, onClick: () -> Unit) =
        look.button(kind).also {
            it.text = label
            if (id != 0) it.id = id
            description?.let { d -> it.contentDescription = d }
            it.setOnClickListener { onClick() }
            parent.addView(it)
            // Side by side, two buttons of the same colour would read as one.
            if ((parent as? android.widget.LinearLayout)?.orientation == android.widget.LinearLayout.HORIZONTAL) {
                (it.layoutParams as ViewGroup.MarginLayoutParams).marginEnd = px(R.dimen.space_s)
            }
        }

    fun field(parent: ViewGroup, id: Int, hint: String, value: String) =
        EditText(screen).also {
            it.id = id
            it.hint = hint
            it.setText(value)
            it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            it.setSingleLine()
            // Passwords and keys are among what is typed here, and none of it is a password manager's to keep.
            it.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            parent.addView(it)
        }

    /** A line that says what was done, read out when it changes. */
    fun note(parent: ViewGroup, id: Int) = text(parent, "", R.style.TextAppearance_App_Secondary).also {
        it.id = id
        it.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    /** One choice out of several. Each is a row at least 48 dp high; the chosen one is marked by more than colour. */
    fun radios(parent: ViewGroup, labels: List<String>, selected: Int, onPick: (Int) -> Unit): RadioGroup =
        RadioGroup(screen).also { group ->
            labels.forEachIndexed { index, label ->
                group.addView(
                    look.paint(RadioButton(screen), Look.Kind.CONTROL).also {
                        it.id = View.generateViewId()
                        it.text = label
                        it.setTextAppearance(R.style.TextAppearance_App_Body)
                        it.minHeight = px(R.dimen.touch_min)
                        it.minimumHeight = px(R.dimen.touch_min)
                        it.isChecked = index == selected
                        it.setOnClickListener { onPick(index) }
                    },
                )
            }
            group.contentDescription = null
            parent.addView(group)
        }

    fun switch(parent: ViewGroup, id: Int, label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
        look.paint(Switch(screen), Look.Kind.CONTROL).also {
            it.id = id
            it.text = label
            it.setTextAppearance(R.style.TextAppearance_App_Body)
            it.minHeight = px(R.dimen.touch_min)
            it.isChecked = checked
            it.setOnCheckedChangeListener { _, on -> onChange(on) }
            parent.addView(it)
        }

    /** A sample bubble: the colours and the corners it will have in a thread. */
    fun bubble(view: TextView, background: Int, foreground: Int, radiusDp: Int) {
        view.background = GradientDrawable().apply {
            setColor(background)
            cornerRadius = dp(radiusDp).toFloat()
        }
        view.setTextColor(foreground)
        val pad = px(R.dimen.space_m)
        view.setPadding(pad, pad, pad, pad)
    }
}

/** One area of the settings screen: it builds its own heading and controls, and repaints them when another area changed what they show. */
internal interface SettingsSection {
    fun build(column: android.widget.LinearLayout)

    /** What this section shows follows the saved settings again (an accent changed, say). */
    fun refresh() {}
}
