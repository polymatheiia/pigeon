package dev.polymatheiia.pigeon

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Goes on with a kept login, and tries again while the server cannot be reached: after a pause that doubles, and at
 * once when a network returns or [now] is called. A login the server ended is left alone: [MatrixSession.resume] does.
 */
class MatrixConnector(
    private val session: MatrixSession,
    private val changed: () -> Unit,
    private val firstPauseMS: Long = 5_000,
    private val longestPauseMS: Long = 10 * 60_000,
) {
    private val worker = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "matrix-connect").apply { isDaemon = true } }
    private val queued = AtomicBoolean()
    private var pause = firstPauseMS
    private var next: ScheduledFuture<*>? = null
    private var watched: ConnectivityManager.NetworkCallback? = null

    @Volatile private var failed = false

    /** The last try did not get through, and there is still a login to try. */
    val unreached: Boolean get() = failed && session.gateway == null && session.kept && session.stoppedReason().isEmpty()

    /** Tries now, off the caller's thread. Calls that come while one waits to run are one. */
    fun now() {
        if (worker.isShutdown || !queued.compareAndSet(false, true)) return
        try {
            worker.execute {
                queued.set(false)
                next?.cancel(false)
                try {
                    attempt()
                } catch (e: Exception) {
                    next = worker.schedule(::now, pause, TimeUnit.MILLISECONDS)
                    pause = minOf(pause * 2, longestPauseMS)
                }
            }
        } catch (e: RejectedExecutionException) {
            // Closed since the check above.
        }
    }

    /** One try on the caller's thread; it throws what stopped it. */
    fun attempt() {
        try {
            session.resume()
        } catch (e: Exception) {
            val first = !failed
            failed = true
            watch()
            if (first) changed()
            throw e
        }
        val was = failed
        failed = false
        pause = firstPauseMS
        unwatch()
        if (was) changed()
    }

    fun close() {
        worker.shutdownNow()
        unwatch()
    }

    private val connectivity get() = session.context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** Once for an outage: registering says at once that a network is there, which is one try and no more. */
    @Synchronized
    private fun watch() {
        if (watched != null || worker.isShutdown) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                pause = firstPauseMS
                now()
            }
        }
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }.onSuccess { watched = callback }
    }

    @Synchronized
    private fun unwatch() {
        watched?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        watched = null
    }
}
