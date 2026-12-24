package dev.polymatheiia.pigeon

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView

/** Every account of every network: how it is, the step it asks for, logging out, and adding another one. */
class AccountsActivity : Screen<NetworksState>() {
    private lateinit var list: AccountsList

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val kit = SettingsKit(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = kit.px(R.dimen.space_l)
            setPadding(pad, pad, pad, pad)
        }
        kit.text(column, kit.string(R.string.accounts_open), R.style.TextAppearance_App_Title).isAccessibilityHeading = true
        column.addView(kit.errorBanner())
        list = AccountsList(kit, column, ::showError, ::refresh)
        setContentView(ScrollView(this).apply {
            addView(column)
            fitSystemBars(this)
        })
    }

    override fun load(inbox: Inbox, halted: String) = NetworksState.load(applicationContext, inbox)

    override fun show(data: NetworksState) = list.show(data)
}
