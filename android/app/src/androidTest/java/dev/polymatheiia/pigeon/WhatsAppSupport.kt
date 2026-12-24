package dev.polymatheiia.pigeon

import java.io.File

/**
 * Puts fakes behind the screens: one for Messenger and one for each WhatsApp account, which tags its events
 * with the account's slot as the engine does.
 */
fun useWhatsApp(messenger: FakeEngineApi, vararg accounts: Pair<String, FakeEngineApi>) {
    Engine.reset()
    Engine.open = { _, listener -> messenger.also { it.listener = listener } }
    // As on a phone: each account is marked, and opened by the factory.
    wipeWhatsApp()
    accounts.forEach { (slot, _) -> Accounts.mark(context, slot) }
    val fakes = accounts.toMap()
    Engine.whatsAppFactory = { _, slot ->
        { emit ->
            val api = fakes.getValue(slot)
            api.listener = emit
            api.network = slot
            whatsAppSource(slot, api)
        }
    }
}

/** What the accounts left on this device, removed so that a test starts from a fresh install. */
fun wipeWhatsApp() {
    for (slot in Accounts.slots(NetworkKind.WHATSAPP)) {
        Accounts.dir(context, slot).deleteRecursively()
        File(context.filesDir, "$slot.key").delete()
    }
    Accounts.reset()
}
