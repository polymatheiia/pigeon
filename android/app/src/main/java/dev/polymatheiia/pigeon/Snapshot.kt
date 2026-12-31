package dev.polymatheiia.pigeon

import java.util.concurrent.ConcurrentHashMap

/**
 * Each network's chats as they were last read, kept until that network says something changed. A screen or the notifier
 * that asks gets the copy, so one event costs the network that sent it one read and no other network any.
 *
 * Events can be missed, so a copy is also dropped when it is [maxAgeMS] old: the next ask reads the network again.
 * A failed read is never kept.
 */
class Snapshot(private val maxAgeMS: Long = REFRESH_MS, private val clock: () -> Long = System::currentTimeMillis) {
    private class Kept(val chats: List<Chat>, val at: Long, var toldTo: Any? = null)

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

    /** Runs [work] once no read of the network is under way, so that what such a read tells comes before it. */
    fun afterReading(network: String, work: () -> Unit) = synchronized(of(network).reading) { work() }

    /**
     * The source's chats, from the copy when it is current. Throws what the source throws.
     *
     * [tell] says what the chats are to whoever [to] is: it is called once for each read, with the chats read, or with none
     * when the read failed, and for a copy that [to] was not told yet. A [tell] that throws is tried again by the next ask.
     */
    fun chats(source: Source, to: Any? = null, tell: (List<Chat>) -> Unit = {}): List<Chat> {
        val of = of(source.network)
        synchronized(of.reading) {
            var current: Kept? = null
            val version = synchronized(of.state) {
                current = of.kept?.takeIf { clock() - it.at < maxAgeMS }
                of.version
            }
            current?.let { kept ->
                // Outside [state]: what a tell does is not for an event to wait for. [reading] is still held, so
                // nothing else tells this copy meanwhile.
                if (to != null && kept.toldTo !== to) {
                    runCatching { tell(kept.chats) }.onSuccess { kept.toldTo = to }
                }
                return kept.chats
            }
            val chats = try {
                source.chats()
            } catch (e: Throwable) {
                if (to != null) runCatching { tell(emptyList()) }
                throw e
            }
            val told = to != null && runCatching { tell(chats) }.isSuccess
            // An event that came while the network was being read may not be in what it gave: keep nothing then.
            synchronized(of.state) {
                if (of.version == version) of.kept = Kept(chats, clock(), if (told) to else null)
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
