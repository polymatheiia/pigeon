package dev.polymatheiia.pigeon

import android.app.NotificationManager
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The phone's texts, as the store has them: nothing is copied. [link] tells the engine of a chat, for merged threads. */
class SmsSource(private val context: Context, private val link: (chatID: String, isGroup: Boolean) -> Unit) : Source, Searchable {
    override val network = NetworkKind.SMS.id
    override val label: String get() = Accounts.label(network)
    override val groupNotice: String get() = context.getString(R.string.sms_group_notice)

    /** Pictures are made small enough when sent; what else is too large for the carrier is refused then. */
    override val maxFileBytes = 50L * 1024 * 1024

    /** Where this source's events go. */
    var emit: (SourceEvent) -> Unit = {}

    private val linked = ConcurrentHashMap.newKeySet<String>()

    /** The threads whose oldest message was in a page. */
    private val read = ConcurrentHashMap.newKeySet<String>()

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = emit(SourceEvent("state", ChatKey(network, "")))
    }.also { context.contentResolver.registerContentObserver(Uri.parse("content://mms-sms/"), true, it) }

    /** A contact saved or renamed shows. Null without the permission to see the contacts, which this needs too. */
    private val contacts = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            SmsContacts.forget()
            emit(SourceEvent("state", ChatKey(network, "")))
        }
    }.takeIf {
        SmsContacts.allowed(context) && runCatching { context.contentResolver.registerContentObserver(ContactsContract.AUTHORITY_URI, true, it) }.isSuccess
    }

    /** False for a source made before the contacts were allowed: it does not hear them change. */
    val watchesContacts get() = contacts != null

    /** None without the role: a load that still holds this source must not tell the engine of texts again. */
    override fun chats(): List<Chat> = if (!SmsRole.held(context)) emptyList() else SmsStore.threads(context).onEach {
        if (linked.add(it.key.id)) runCatching { link(it.key.id, it.isGroup) }
    }

    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> =
        SmsStore.page(context, chatID, beforeMS, beforeID, PAGE).also { if (it.size < PAGE) read += chatID }

    /** The store is all there is. */
    override fun loadOlder(chatID: String) = true
    override fun nothingOlder(chatID: String) = chatID in read

    override fun markRead(chatID: String) = SmsStore.markRead(context, chatID)

    override val searches get() = this
    override fun searchMessages(query: String) = SmsStore.search(context, query)

    override fun state() = SourceState()
    override fun canStartChat() = SmsRole.held(context)
    override fun reconnect() {}
    override fun close() {
        context.contentResolver.unregisterContentObserver(observer)
        contacts?.let(context.contentResolver::unregisterContentObserver)
    }

    override fun profilePicture(chatID: String): String =
        if (SmsStore.isGroup(context, chatID)) "" else SmsContacts.picture(context, SmsStore.addressOf(context, chatID))

    private fun notYet(): Nothing = throw UnsupportedOperationException(context.getString(R.string.sms_cannot_send))

    override fun send(chatID: String, text: String): String =
        if (SmsStore.isGroup(context, chatID)) MmsSend.send(context, groupOf(chatID), text, null, null, chatID)
        else SmsSend.send(context, SmsStore.addressOf(context, chatID), text)

    override fun sendFile(chatID: String, path: String, kind: MediaKind, mime: String, name: String, width: Int, height: Int, durationMS: Long): String {
        val to = if (SmsStore.isGroup(context, chatID)) groupOf(chatID) else listOf(SmsStore.addressOf(context, chatID))
        return MmsSend.send(context, to, "", File(path), mime, chatID)
    }

    /** Whom a message to the group goes to: everyone in it but the owner. */
    private fun groupOf(chatID: String): List<String> {
        val members = SmsStore.membersOf(context, chatID)
        val own = MmsReceive.ownNumbers(context, SmsSend.subFor(context, chatID))
        // A message that came to the group counts its receivers, the owner too where the own number was unknown.
        check(own.isNotEmpty() || !MmsStore.hasIncoming(context, chatID)) { context.getString(R.string.mms_group_own_unknown) }
        return members.filter { member -> own.none { MmsReceive.same(it, member) } }
    }

    override fun retry(messageID: String): String = when {
        !MmsStore.isMms(messageID) -> SmsSend.retry(context, messageID)
        MmsStore.find(context, MmsStore.rowOf(messageID))?.fromMe == true -> MmsSend.retry(context, messageID)
        else -> MmsReceive.retry(context, messageID)
    }

    override fun fetch(messageID: String): String = if (MmsStore.isMms(messageID)) MmsStore.fetch(context, messageID) else notYet()

    override fun deleteMessage(messageID: String) {
        if (MmsStore.isMms(messageID)) {
            MmsSend.forget(context, MmsStore.rowOf(messageID))
            return MmsReceive.delete(context, messageID)
        }
        SmsSend.forget(context, messageID)
        SmsStore.delete(context, messageID)
    }

    override fun deleteChat(chatID: String) {
        SmsStore.deleteThread(context, chatID).forEach {
            if (MmsStore.isMms(it)) {
                MmsReceive.forget(context, MmsStore.rowOf(it))
                MmsSend.forget(context, MmsStore.rowOf(it))
            } else {
                SmsSend.forget(context, it)
            }
        }
        // Its notification would open an empty thread.
        context.getSystemService(NotificationManager::class.java)
            .cancel(notificationTag(context, slotUri(Slot.Chat(ChatKey(network, chatID)))), Notifier.CHAT_NOTIFICATION)
    }
    override fun cancel(messageID: String) {}
    override fun touch(messageIDs: List<String>) {}
    /** Contacts, and a number that was typed: it can be written to whether it is anybody's or not. */
    override fun search(query: String): List<Person> {
        val found = SmsContacts.find(context, query)
        val typed = query.trim()
        if (!SmsStore.isNumber(typed) || typed.count(Char::isDigit) < 3) return found
        return if (found.any { it.id.filter(Char::isDigit) == typed.filter(Char::isDigit) }) found else listOf(Person(typed, typed)) + found
    }
    override fun startChat(personID: String): String = SmsStore.start(context, personID)
    /** A group of numbers has no name of its own. */
    override fun createGroup(name: String, personIDs: List<String>): String = SmsStore.startGroup(context, personIDs)
    override fun acceptRequest(chatID: String) {}
    override fun deleteRequest(chatID: String) {}

    private companion object {
        const val PAGE = 50
    }
}

internal fun smsAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit ->
    val app = context.applicationContext
    SmsSource(app) { chatID, isGroup -> Engine.call(app, { api -> api.linkChat(slot, chatID, isGroup) }) {} }.also { it.emit = emit }
}

/** The texts while Pigeon is the phone's SMS app; no network otherwise. */
internal fun Engine.smsSources(context: Context): List<((SourceEvent) -> Unit) -> Source> =
    if (!SmsRole.held(context)) emptyList() else listOf(factoryOf(NetworkKind.SMS)(context, NetworkKind.SMS.id))

/** Whether the SMS network does not match the role and the contacts as they are now. */
private fun Engine.smsStale(context: Context): Boolean {
    val open = others.firstOrNull { it.network == NetworkKind.SMS.id }
    val held = SmsRole.held(context)
    if (held != (open != null)) return true
    return held && (open as? SmsSource)?.watchesContacts == false && SmsContacts.allowed(context)
}

/** Adds, remakes or removes the SMS network, to match what [smsStale] looks at. Off the main thread. */
fun Engine.refreshSms(context: Context) {
    val application = context.applicationContext
    val engine = api(application)
    val slot = NetworkKind.SMS.id
    synchronized(slotLock(slot)) {
        synchronized(this) {
            if (!smsStale(application)) return
            val open = others.firstOrNull { it.network == slot }
            if (open != null) {
                others = others - open
                runCatching { open.close() }
            }
            smsSources(application).firstOrNull()?.invoke(emit)?.let { source -> others = others + source.also(::inForeground) }
        }
        // The engine shows what it was last told: without this the texts stay in the list. Who is who is kept.
        // After any read under way, which may have the texts still and tells the engine of them.
        if (!SmsRole.held(application)) snapshot.afterReading(slot) { runCatching { engine.networkChanged(slot, "[]") } }
    }
    announce(slot)
}

/** As a screen starts: the role may have been given or taken in Android's settings. Nothing in a build without it. */
fun Engine.recheckSms(context: Context) {
    if (!SmsRole.offered(context)) return
    val application = context.applicationContext
    call(application, { if (smsStale(application)) refreshSms(application) }) {}
}
