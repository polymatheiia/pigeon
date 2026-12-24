package dev.polymatheiia.pigeon

import java.io.File

/**
 * Puts fakes behind the screens: one for Messenger and one for Instagram, which tags its events as the engine does.
 * Instagram counts as added, as it is when its engine opens at start.
 */
fun useInstagram(messenger: FakeEngineApi, instagram: FakeEngineApi? = null) {
    Engine.reset()
    Engine.open = { _, listener -> messenger.also { it.listener = listener } }
    if (instagram != null) {
        Accounts.mark(context, "instagram")
        Engine.instagramFactory = { _, _ ->
            { emit ->
                instagram.listener = emit
                instagram.network = "instagram"
                instagramSource(instagram)
            }
        }
    }
}

/** What the account left on this device, removed so that a test starts from a fresh install. */
fun wipeInstagram() {
    for (slot in Accounts.slots(NetworkKind.INSTAGRAM)) {
        Accounts.dir(context, slot).deleteRecursively()
        File(context.filesDir, "$slot.key").delete()
    }
    Accounts.reset()
}
