package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent

/**
 * What the Accounts screen does with a slot of each kind: add it, remove it and open its login. Here and nowhere else,
 * so that a kind gets its calls in one place. Adding and removing run off the main thread; tests put fakes on them.
 */
internal object AccountSteps {
    var add: (Context, String) -> Unit = ::addNow
    var remove: (Context, String) -> Unit = ::removeNow

    private fun addNow(context: Context, slot: String) {
        // TODO when the parts are joined: Engine.addTelegram(context, slot).
        check(Accounts.kindOf(slot) != NetworkKind.TELEGRAM) { "Adding a Telegram account is not built yet." }
        Engine.addAccount(context, slot)
    }

    private fun removeNow(context: Context, slot: String) {
        // TODO when the parts are joined: Engine.removeTelegram(context, slot) for Telegram, else Engine.removeAccount(context, slot).
        error("Removing an account is not built yet.")
    }

    fun login(context: Context, slot: String): Intent = when (Accounts.kindOf(slot)) {
        NetworkKind.WHATSAPP -> WhatsAppLoginActivity.intent(context, slot)
        NetworkKind.TELEGRAM -> {
            // TODO when the parts are joined: TelegramLoginActivity.intent(context, slot), for every slot.
            check(slot == NetworkKind.TELEGRAM.id) { "Logging in to a further Telegram account is not built yet." }
            Intent(context, TelegramLoginActivity::class.java)
        }
        else -> LoginActivity.intent(context, slot)
    }
}
