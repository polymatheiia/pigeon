package dev.polymatheiia.pigeon

import android.content.Context

/** Where the link of the Signal account by QR code is. */
sealed interface SignalLinking {
    object Idle : SignalLinking

    /** A code was asked for and has not come. */
    object Starting : SignalLinking

    /** The code to show, drawn as a PNG. */
    class Code(val png: ByteArray) : SignalLinking

    object Done : SignalLinking

    /** [halted]: the engine's stop, "" when the failure stopped nothing. */
    class Failed(val error: Throwable, val halted: String) : SignalLinking
}

/**
 * The one link that can run. It belongs to no screen, so that a screen that is built again finds the same code and the
 * same wait. The engine wants a wait at once after every step: a scan that finds none is dropped by Signal. [state]
 * and [listener] are the main thread's.
 */
object SignalLink {
    var state: SignalLinking = SignalLinking.Idle
        private set
    var listener: (SignalLinking) -> Unit = {}

    /** Counts the links: one that was cancelled, or replaced, says nothing more. */
    @Volatile private var current = 0

    val running get() = state is SignalLinking.Starting || state is SignalLinking.Code

    /** Starts a link and waits for the scan. [again]: it is to end a stop, with the chats kept. */
    fun start(context: Context, again: Boolean) {
        if (running) return
        val mine = ++current
        publish(SignalLinking.Starting)
        Engine.call(context, { api ->
            val account = Engine.engineOf(Engine.inbox(api), NetworkKind.SIGNAL.id)
            try {
                link(account, again, mine)
                null
            } catch (e: Exception) {
                SignalLinking.Failed(e, runCatching { account.halted() }.getOrDefault(""))
            }
        }) { result ->
            if (mine != current) return@call
            publish(result.fold({ it ?: SignalLinking.Done }, { SignalLinking.Failed(it, "") }))
        }
    }

    private fun link(account: EngineNetwork, again: Boolean, mine: Int) {
        if (mine != current) return
        var step = parseStep(if (again) account.logInAgain(CHECKED_ACCOUNT, FLOW) else account.startLogin(FLOW))
        while (step.type != "complete") {
            // Given up while the step was asked for: the cancel found no login to drop yet.
            if (mine != current) return account.cancelLogin()
            check(step.type == "display_and_wait" && step.display == "qr") { "unsupported login step ${step.type}" }
            val png = SignalBuild.qr(step.displayData)
            Engine.onMain { if (mine == current) publish(SignalLinking.Code(png)) }
            step = parseStep(account.waitLogin())
        }
    }

    /** Gives up the link that runs, if one does: the owner left. */
    fun cancel(context: Context) {
        if (!running) return
        current++
        publish(SignalLinking.Idle)
        // Waits until the engine has let go, so off the main thread.
        Engine.call(context, { api -> Engine.engineOf(Engine.inbox(api), NetworkKind.SIGNAL.id).cancelLogin() }) {}
    }

    /** The screen has taken in how it ended. */
    fun clear() {
        if (!running) state = SignalLinking.Idle
    }

    fun reset() {
        current++
        state = SignalLinking.Idle
        listener = {}
    }

    private fun publish(next: SignalLinking) {
        state = next
        listener(next)
    }

    private const val FLOW = "qr"
}
