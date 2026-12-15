package dev.quemachine.unifiedmessenger

import java.io.File

/**
 * Puts fakes behind the screens: one for Messenger and one for each WhatsApp account, which tags its events
 * with the account's slot as the engine does.
 */
fun useWhatsApp(messenger: FakeEngineApi, vararg accounts: Pair<String, FakeEngineApi>) {
    Engine.reset()
    Engine.open = { _, listener -> messenger.also { it.listener = listener } }
    Engine.extraSources = accounts.map { (slot, api) ->
        { emit ->
            api.listener = emit
            api.network = slot
            WhatsAppSource(slot, api)
        }
    }
}

/** What the accounts left on this device, removed so that a test starts from a fresh install. */
fun wipeWhatsApp() {
    for (slot in WhatsAppAccounts.slots) {
        WhatsAppAccounts.dir(context, slot).deleteRecursively()
        File(context.filesDir, "$slot.key").delete()
    }
}
