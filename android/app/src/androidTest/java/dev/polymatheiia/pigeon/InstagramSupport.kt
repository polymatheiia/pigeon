package dev.polymatheiia.pigeon


/**
 * Puts fakes behind the screens: one for Messenger and one for Instagram. Instagram counts as added, as it is when its
 * engine opens at start.
 */
fun useInstagram(messenger: FakeEngineApi, instagram: FakeEngineApi? = null) =
    useAccounts(messenger, *listOfNotNull(instagram?.let { "instagram" to it }).toTypedArray())
