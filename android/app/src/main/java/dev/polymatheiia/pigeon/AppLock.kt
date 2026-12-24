package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The optional lock of the app: every screen is covered until the owner is known by fingerprint, face or the phone's own
 * PIN, and again as soon as the app has been left. It guards the screens. The databases stay open behind it, because
 * messages arrive all the time. [ThemedActivity] asks it what to show. Main thread only.
 */
object AppLock {
    /** Asks who is there and says whether it is the owner. Tests put their own here. */
    var prompt: (Activity, (Boolean) -> Unit) -> Unit = ::systemPrompt

    /** Whether the phone has a PIN, pattern or password. Without one nobody can be told from anybody. */
    var deviceSecure: (Context) -> Boolean = { it.getSystemService(KeyguardManager::class.java).isDeviceSecure }

    private val systemPrompt = prompt
    private val systemSecure = deviceSecure

    private val main = Handler(Looper.getMainLooper())
    private var open = false
    private var asking = false

    /** Whether the owner was asked since the app was locked: a refusal is not followed by the next prompt. */
    private var asked = false
    private var cancel: CancellationSignal? = null
    private val started = LinkedHashSet<ThemedActivity>()

    fun locked(context: Context) = !open && AppSettings(context).appLock

    /** Whether the screens are sealed (see [seal]). */
    fun hides(context: Context) = AppSettings(context).run { appLock || hideScreens }

    fun lock() {
        open = false
        // The phone's own PIN screen may be what the app was left for.
        if (!asking) asked = false
    }

    internal fun started(screen: ThemedActivity) {
        started += screen
    }

    internal fun stopped(screen: ThemedActivity, turning: Boolean) {
        started -= screen
        if (started.isNotEmpty()) return
        // A screen that is made again comes back at once. If it does not, the app was left.
        if (turning) main.postDelayed({ if (started.isEmpty()) lock() }, TURN_MS) else lock()
    }

    /** Asks by itself, once each time the app is locked. */
    internal fun askOnce(screen: ThemedActivity) {
        if (!asked) ask(screen)
    }

    internal fun ask(screen: ThemedActivity) {
        if (!deviceSecure(screen)) return
        asked = true
        confirm(screen) { if (it) opened() }
    }

    /** Whether it is the owner, whatever the lock is set to: also asked before the lock itself is changed. */
    fun confirm(screen: Activity, answer: (Boolean) -> Unit) {
        if (asking) return answer(false)
        asking = true
        prompt(screen) {
            asking = false
            answer(it)
        }
    }

    /** The owner is known until the app is left. */
    fun opened() {
        open = true
        started.toList().forEach { it.lockChanged() }
    }

    fun changed() = started.toList().forEach { it.lockChanged() }

    /** For tests. */
    fun reset() {
        prompt = systemPrompt
        deviceSecure = systemSecure
        open = false
        asking = false
        asked = false
        cancel?.cancel()
        cancel = null
    }

    private fun systemPrompt(screen: Activity, answer: (Boolean) -> Unit) {
        val builder = BiometricPrompt.Builder(screen).setTitle(screen.getString(R.string.lock_prompt))
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        val signal = CancellationSignal().also { cancel = it }
        // One answer: an error after a success, say, is not another.
        var said = false
        fun say(owner: Boolean) {
            if (said) return
            said = true
            cancel = null
            answer(owner)
        }
        try {
            builder.build().authenticate(signal, screen.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = say(true)

                // Also a cancel. A finger that did not match is no end: the prompt stays.
                override fun onAuthenticationError(code: Int, message: CharSequence) = say(false)
            })
        } catch (e: RuntimeException) {
            say(false)
        }
    }

    private const val TURN_MS = 2000L
}

/** What stands in front of a locked screen: the app's name, why, and one button. Taps do not reach what is behind. */
internal fun lockCover(screen: ThemedActivity): View {
    val p = screen.look.palette
    val pad = screen.resources.getDimensionPixelSize(R.dimen.space_xl)
    val secure = AppLock.deviceSecure(screen)
    fun line(words: Int, style: Int) = TextView(screen).apply {
        setText(words)
        setTextAppearance(style)
        setTextColor(p.onSurface)
        gravity = Gravity.CENTER
    }
    val column = LinearLayout(screen).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(pad, pad, pad, pad)
        addView(line(R.string.notify_pigeon, R.style.TextAppearance_App_Title).apply { isAccessibilityHeading = true })
        addView(line(if (secure) R.string.lock_note else R.string.lock_needs_screen_lock, R.style.TextAppearance_App_Body).apply {
            id = R.id.lock_note
            setPadding(0, pad / 2, 0, pad)
        })
        addView(screen.look.button(Look.Kind.TONAL).apply {
            id = R.id.lock_open
            setText(if (secure) R.string.lock_open else R.string.lock_open_settings)
            setOnClickListener {
                if (AppLock.deviceSecure(screen)) AppLock.ask(screen)
                else runCatching { screen.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    return FrameLayout(screen).apply {
        id = R.id.lock_cover
        setBackgroundColor(p.surface)
        isClickable = true
        addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}

/** The app lock, what notifications say, and the sealing against assistants. The lock is changed only by the owner. */
internal class PrivacySection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_privacy))
        kit.text(column, kit.string(R.string.settings_app_lock_note), R.style.TextAppearance_App_Secondary)
        lateinit var note: TextView
        lateinit var lock: android.widget.Switch
        // Set while the switch is put back, which is no choice of the owner's.
        var settling = false
        fun settle() {
            settling = true
            lock.isChecked = settings.appLock
            settling = false
        }
        lock = kit.switch(column, R.id.settings_app_lock, kit.string(R.string.settings_app_lock), settings.appLock) { on ->
            if (settling) return@switch
            note.text = ""
            if (!AppLock.deviceSecure(kit.screen)) {
                // Turning it off is refused too: nobody can say who asks.
                note.text = kit.string(R.string.lock_needs_screen_lock)
                settle()
                return@switch
            }
            // Until the owner is known the switch shows what is in force.
            settle()
            AppLock.confirm(kit.screen) { owner ->
                if (owner) {
                    settings.appLock = on
                    AppLock.opened()
                    if (settings.quietNotifications) Engine.notifier?.quieten()
                }
                settle()
            }
        }
        note = kit.note(column, R.id.settings_app_lock_note)
        kit.switch(column, R.id.settings_lock_notify, kit.string(R.string.settings_lock_notify), settings.lockedNotificationText) {
            settings.lockedNotificationText = it
            // The other switch of notifications, built above this one, only matters while there is text to show.
            column.findViewById<View>(R.id.settings_lock_text)?.isEnabled = it
            if (settings.quietNotifications) Engine.notifier?.quieten()
        }
        kit.text(column, kit.string(R.string.settings_lock_notify_note), R.style.TextAppearance_App_Secondary)
        kit.switch(column, R.id.settings_hide_screens, kit.string(R.string.settings_hide_screens), settings.hideScreens) {
            settings.hideScreens = it
            AppLock.changed()
        }
        kit.text(column, kit.string(R.string.settings_hide_screens_note), R.style.TextAppearance_App_Secondary)
    }
}
