package dev.polymatheiia.pigeon

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView

private const val PICK_PICTURE = 72
private const val ASK_SMS_ROLE = 73
private const val ASK_SMS_PERMISSIONS = 74

/** What being the SMS app needs. The role brings some of these with it; the rest are asked for. */
private val SMS_PERMISSIONS = listOf(
    Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS,
    Manifest.permission.RECEIVE_MMS, Manifest.permission.RECEIVE_WAP_PUSH, Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.READ_CONTACTS,
)

/**
 * The way to the accounts and to the screens about chats and data, then how the app looks: theme, accent, network colours, text size, bubble corners, list density, chat background and
 * launcher icon. Each choice is saved at once. A colour that would not stay readable is not saved, and the screen
 * says why. The screen is a column of sections, each its own class on [SettingsKit]; what one changes that another
 * shows (the accent reaches the buttons, the network marks, the bubbles and the background preview) is wired here.
 */
class SettingsActivity : Screen<NetworksState>() {
    private lateinit var background: BackgroundSection
    private lateinit var top: TopSection
    private lateinit var sms: SmsSection

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val settings = AppSettings(this)
        val kit = SettingsKit(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = kit.px(R.dimen.space_l)
            setPadding(pad, pad, pad, pad)
        }
        kit.text(column, kit.string(R.string.settings_open), R.style.TextAppearance_App_Title).isAccessibilityHeading = true

        lateinit var accent: AccentSection
        lateinit var bubbles: BubbleSection
        lateinit var networks: NetworkColoursSection
        accent = AccentSection(kit, settings) {
            accent.refresh()
            bubbles.refresh()
            // The buttons on this screen take the new accent at once.
            look.refresh()
            networks.refresh()
            background.refresh()
        }
        bubbles = BubbleSection(kit, settings) { bubbles.refresh(); accent.refresh() }
        networks = NetworkColoursSection(kit, settings)
        background = BackgroundSection(kit, settings, { startActivityForResult(it, PICK_PICTURE) }, ::recreate)
        top = TopSection(kit)
        sms = SmsSection(kit, ::pressSms)
        val sections = listOf(
            top, ThemeSection(kit, settings, ::recreate), accent, networks, TextSizeSection(kit, settings, ::recreate), bubbles,
            DensitySection(kit, settings), background, LockScreenSection(kit, settings), PrivacySection(kit, settings),
            MatrixSection(kit, settings), sms,
        )
        sections.forEach { it.build(column) }

        setContentView(ScrollView(this).apply {
            addView(column)
            fitSystemBars(this)
        })
        accent.refresh()
        background.refresh()
        networks.refresh()
    }

    override fun onResume() {
        super.onResume()
        sms.refresh()
    }

    /** Asks for the role, or, where an app cannot (it has it, or was refused), opens Android's default apps. */
    private fun pressSms() {
        if (SmsRole.held(this) || sms.refused) {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            // Back from there, asking is worth another try.
            sms.refused = false
        } else {
            startActivityForResult(getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS), ASK_SMS_ROLE)
        }
    }

    private fun answeredSmsRole() {
        sms.refused = !SmsRole.held(this)
        sms.refresh()
        if (sms.refused) return
        val missing = SMS_PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), ASK_SMS_PERMISSIONS)
        Engine.recheckSms(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != ASK_SMS_PERMISSIONS) return
        SmsContacts.forget()
        Engine.recheckSms(this)
    }

    override fun load(inbox: Inbox, halted: String) = NetworksState.load(applicationContext, inbox)

    override fun show(data: NetworksState) = top.show(data)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_PICTURE && resultCode == RESULT_OK) background.picked(data?.data)
        if (requestCode == ASK_SMS_ROLE) answeredSmsRole()
    }
}
