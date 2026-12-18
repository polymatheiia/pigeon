package dev.quemachine.unifiedmessenger

import java.util.concurrent.ConcurrentHashMap

/**
 * Each network's chats as they were last read, kept until that network says something changed. A screen or the notifier
 * that asks gets the copy, so one event costs the network that sent it one read and no other network any.
 *
 * Events can be missed, so a copy is also dropped when it is [maxAgeMS] old: the next ask reads the network again.
 * A failed read is never kept.
 */
class Snapshot(private val maxAgeMS: Long = REFRESH_MS, private val clock: () -> Long = System::currentTimeMillis) {
    private class Kept(val chats: List<Chat>, val at: Long)

    private class Network {
        /** Held while the network is read, so that two askers make one read. */
        val reading = Any()

        /** Guards [version] and [kept], and is never held for long. */
        val state = Any()
        var version = 0
        var kept: Kept? = null
    }

    private val networks = ConcurrentHashMap<String, Network>()

    private fun of(network: String) = networks.getOrPut(network) { Network() }

    /** The network's chats have changed (or may have): its next read is a new one. */
    fun changed(network: String) {
        val of = of(network)
        synchronized(of.state) {
            of.version++
            of.kept = null
        }
    }

    /** Every network's next read is a new one. */
    fun changedAll() = networks.keys.forEach(::changed)

    fun reset() = networks.clear()

    /** The source's chats, from the copy when it is current. Throws what the source throws. */
    fun chats(source: Source): List<Chat> {
        val of = of(source.network)
        synchronized(of.reading) {
            val version = synchronized(of.state) {
                of.kept?.takeIf { clock() - it.at < maxAgeMS }?.let { return it.chats }
                of.version
            }
            val chats = source.chats()
            // An event that came while the network was being read may not be in what it gave: keep nothing then.
            synchronized(of.state) {
                if (of.version == version) of.kept = Kept(chats, clock())
            }
            return chats
        }
    }

    companion object {
        /** How old a copy may get when no event came. */
        const val REFRESH_MS = 60_000L

        /** Keeps nothing: every ask reads. For an inbox that nobody tells of events. */
        val NONE = Snapshot(maxAgeMS = 0)
    }
}
