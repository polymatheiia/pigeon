package dev.polymatheiia.pigeon

import android.content.Context

// The accounts that are added while the app runs, and the wait for a WhatsApp code: moved out of the Engine object, called as before.

/** Adds the account and opens its engine now, as a start would. */
fun Engine.addWhatsApp(context: Context, slot: String) = synchronized(this) {
    val application = context.applicationContext
    // The session first: a failure to open it stays.
    api(application)
    WhatsAppAccounts.add(application, slot)
    if (others.none { it.network == slot }) {
        others = others + whatsAppFactory(application, slot)(emit).also { inForeground(it); restoreOwed(application, it) }
    }
}

/** Adds the Instagram account and opens its engine now, as a start would. */
fun Engine.addInstagram(context: Context) = synchronized(this) {
    val application = context.applicationContext
    // The session first: a failure to open it stays.
    api(application)
    InstagramAccount.add(application)
    if (others.none { it.network == InstagramAccount.NETWORK }) {
        others = others + instagramFactory(application)(emit).also { inForeground(it); restoreOwed(application, it) }
    }
}

/**
 * A source's backup scope belongs to its account: when its engine is made, what a restore owed it is restored, off
 * the caller's thread, and the screens are told the account's chats changed.
 */
internal fun Engine.restoreOwed(application: Context, source: Source) {
    val engine = source.engine ?: return
    if (source.network !in BackupSettings(application).owed) return
    calls.execute {
        if (runCatching { Backup.restoreOwed(application, source.network, engine) }.getOrDefault(false)) {
            emit(org.json.JSONObject().put("type", "state").put("network", source.network).put("chatID", "").toString())
        }
    }
}

/**
 * Waits for the code that an account shows to be entered on the phone. The wait belongs to no screen: leaving
 * one does not end it, and ending it would end the link. Screens are told when it is over, whatever its result.
 * Only one wait runs for an account; a second call does nothing.
 */
fun Engine.waitWhatsApp(context: Context, slot: String, done: (Result<Step>) -> Unit) {
    if (!LoginProgress.startWaiting(slot)) return
    call(context, { api -> parseStep(engineOf(inbox(api), slot).waitLogin()) }) { result ->
        // The code is spent, entered or not.
        LoginProgress.endWaiting(slot)
        done(result)
        emit(org.json.JSONObject().put("type", "state").put("network", slot).put("chatID", "").toString())
    }
}

/** Adds the account of a slot, of any kind, and opens its engine now, as a start would. */
fun Engine.addAccount(context: Context, slot: String) = when (Accounts.kindOf(slot)) {
    NetworkKind.WHATSAPP -> addWhatsApp(context, slot)
    NetworkKind.INSTAGRAM -> addInstagram(context)
    NetworkKind.SIMPLEX -> addSimplex(context, slot)
    else -> throw IllegalArgumentException("unknown account")
}
