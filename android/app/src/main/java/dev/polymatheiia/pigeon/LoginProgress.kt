package dev.polymatheiia.pigeon

import java.util.concurrent.ConcurrentHashMap

/**
 * Where each login is, for a screen that was left and is opened again: the step a network's login was at, the code a
 * WhatsApp account showed, and the accounts whose engine is waiting for that code to be entered. It belongs to no screen.
 */
object LoginProgress {
    /** The step each network's login is at ("messenger" for Messenger's). */
    private val steps = ConcurrentHashMap<String, Step>()

    /** Messenger's. */
    var pendingStep: Step?
        get() = steps[Accounts.HOME]
        set(step) = pendingStepFor(Accounts.HOME, step)

    /** Whether any account's login waits for a step. */
    val anyPendingStep: Boolean get() = steps.isNotEmpty()

    fun pendingStepFor(network: String): Step? = steps[network]

    fun pendingStepFor(network: String, step: Step?) {
        if (step == null) steps.remove(network) else steps[network] = step
    }

    /** The display_and_wait step each WhatsApp account's login is at, so that a screen left can be opened again. */
    private val codes = ConcurrentHashMap<String, Step>()

    /** The accounts whose engine is waiting for the code to be entered. Only one such wait runs at a time. */
    private val waiting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The code of a WhatsApp link that was asked for and not yet entered, kept for a screen that comes back. */
    fun pendingStep(slot: String): Step? = codes[slot]
    fun keepPendingStep(slot: String, step: Step) { codes[slot] = step }
    fun dropPendingStep(slot: String) { codes.remove(slot) }
    fun waitingForCode(slot: String): Boolean = slot in waiting

    /** False when a wait for this account is already running. */
    fun startWaiting(slot: String): Boolean = waiting.add(slot)

    /** The wait is over, and so is the code. */
    fun endWaiting(slot: String) {
        waiting.remove(slot)
        codes.remove(slot)
    }

    /** The network was logged out of. */
    fun forget(network: String) {
        steps.remove(network)
        codes.remove(network)
    }

    fun reset() {
        steps.clear()
        codes.clear()
        waiting.clear()
    }
}
