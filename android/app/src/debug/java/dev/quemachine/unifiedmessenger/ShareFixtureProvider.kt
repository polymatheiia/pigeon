package dev.quemachine.unifiedmessenger

import androidx.core.content.FileProvider

/**
 * A second provider over the same files, for the tests of the share screen: what another app
 * shares comes from a provider that is not ours. Debug builds only.
 */
class ShareFixtureProvider : FileProvider()
