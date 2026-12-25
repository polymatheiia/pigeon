package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent

/**
 * What the Accounts screen does with a slot of each kind: add it, remove it and open its login. Here and nowhere else,
 * so that a kind gets its calls in one place. Adding and removing run off the main thread; tests put fakes on them.
 */
internal object AccountSteps {
    var add: (Context, String) -> Unit = Engine::addAccount
    var remove: (Context, String) -> Unit = Engine::removeAccount

    fun login(context: Context, slot: String): Intent = when (Accounts.kindOf(slot)) {
        NetworkKind.WHATSAPP -> WhatsAppLoginActivity.intent(context, slot)
        NetworkKind.TELEGRAM -> TelegramLoginActivity.intent(context, slot)
        NetworkKind.MATRIX -> MatrixLoginActivity.intent(context, slot)
        NetworkKind.SIMPLEX -> SimplexLoginActivity.intent(context, slot)
        NetworkKind.SIGNAL -> SignalLoginActivity.intent(context)
        else -> LoginActivity.intent(context, slot)
    }
}
