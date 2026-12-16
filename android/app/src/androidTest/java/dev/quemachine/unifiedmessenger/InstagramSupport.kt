package dev.quemachine.unifiedmessenger

import java.io.File

/**
 * Puts fakes behind the screens: one for Messenger and one for Instagram, which tags its events as the engine does.
 * Instagram counts as added, as it is when its engine opens at start.
 */
fun useInstagram(messenger: FakeEngineApi, instagram: FakeEngineApi? = null) {
    Engine.reset()
    Engine.open = { _, listener -> messenger.also { it.listener = listener } }
    if (instagram != null) {
        InstagramAccount.add(context)
        Engine.instagramFactory = { _ ->
            { emit ->
                instagram.listener = emit
                instagram.network = InstagramAccount.NETWORK
                InstagramSource(instagram)
            }
        }
    }
}

/** What the account left on this device, removed so that a test starts from a fresh install. */
fun wipeInstagram() {
    InstagramAccount.dir(context).deleteRecursively()
    File(context.filesDir, "${InstagramAccount.NETWORK}.key").delete()
}
