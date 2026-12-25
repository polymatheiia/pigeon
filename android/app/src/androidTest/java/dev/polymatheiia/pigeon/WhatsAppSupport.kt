package dev.polymatheiia.pigeon


/** Messenger's fake and one for each WhatsApp account, on a fresh install as far as WhatsApp goes. */
fun useWhatsApp(messenger: FakeEngineApi, vararg accounts: Pair<String, FakeEngineApi>) {
    Engine.reset()
    wipeAccounts(NetworkKind.WHATSAPP)
    useAccounts(messenger, *accounts)
}
