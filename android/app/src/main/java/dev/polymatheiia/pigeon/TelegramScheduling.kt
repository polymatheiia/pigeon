package dev.polymatheiia.pigeon

/** Telegram keeps its scheduled messages and sends them with the phone off. */
internal class TelegramScheduling(private val host: TelegramHost, private val withScheduled: MutableSet<Long>) {
    private fun chatNumber(chatID: String) = chatID.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram chat")

    /** Writes the message now and has Telegram send it at [atMS]. A time Telegram would refuse is refused here. */
    fun schedule(chatID: String, text: String, atMS: Long): ScheduledMessage {
        val chat = chatNumber(chatID)
        host.mayWriteTo(chat)
        if (text.isBlank()) throw IllegalArgumentException("There is nothing to send")
        mayScheduleAt(atMS)
        val sent = host.session.td.call(
            obj(
                "sendMessage",
                "chat_id" to chat,
                "options" to sendAt(atMS),
                "input_message_content" to textContent(text),
            ),
        )
        host.locked { withScheduled.add(chat) }
        return ScheduledMessage(ChatKey(host.network, chatID), tgMessageID(chat, sent.optLong("id")), text, atMS, ScheduleState.SCHEDULED)
    }

    private fun mayScheduleAt(atMS: Long) {
        if (atMS - System.currentTimeMillis() < MIN_SCHEDULE_MS) throw IllegalArgumentException("Telegram needs a time a little further on")
    }

    private fun sendAt(atMS: Long) = obj(
        "messageSendOptions",
        "scheduling_state" to obj("messageSchedulingStateSendAtDate", "send_date" to (atMS / 1000).toInt()),
    )

    private fun textContent(text: String) = obj(
        "inputMessageText",
        "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
        "clear_draft" to false,
    )

    /** Every chat Telegram says has scheduled messages, soonest first. */
    fun scheduled(): List<ScheduledMessage> {
        val found = mutableListOf<ScheduledMessage>()
        for (chat in host.locked { withScheduled.toList() }) {
            val messages = try {
                host.session.td.call(obj("getChatScheduledMessages", "chat_id" to chat)).optJSONArray("messages")
            } catch (e: TdError) {
                continue
            }
            if (messages == null || messages.length() == 0) {
                host.locked { withScheduled.remove(chat) }
                continue
            }
            for (i in 0 until messages.length()) {
                val raw = messages.optJSONObject(i) ?: continue
                val at = raw.optJSONObject("scheduling_state")?.optLong("send_date")?.times(1000) ?: 0L
                found += ScheduledMessage(
                    ChatKey(host.network, chat.toString()), tgMessageID(chat, raw.optLong("id")), tgBody(raw.optJSONObject("content")),
                    at, ScheduleState.SCHEDULED,
                )
            }
        }
        return found.sortedBy { it.sendAtMS }
    }

    /** A stopped session is refused here: TDLib closes a moment after the reason shows, and would still take the call. */
    private fun scheduledMessage(id: String): Pair<Long, Long> {
        val reason = host.session.stoppedReason()
        if (reason.isNotEmpty()) throw IllegalStateException("Telegram stopped: $reason")
        return parseTgMessageID(id) ?: throw IllegalArgumentException("Not a Telegram message")
    }

    fun editScheduled(id: String, text: String) {
        val (chat, number) = scheduledMessage(id)
        if (text.isBlank()) throw IllegalArgumentException("There is nothing to send")
        host.session.td.call(obj("editMessageText", "chat_id" to chat, "message_id" to number, "input_message_content" to textContent(text)))
    }

    fun moveScheduled(id: String, atMS: Long) {
        val (chat, number) = scheduledMessage(id)
        mayScheduleAt(atMS)
        host.session.td.call(
            obj(
                "editMessageSchedulingState", "chat_id" to chat, "message_id" to number,
                "scheduling_state" to sendAt(atMS).getJSONObject("scheduling_state"),
            ),
        )
    }

    fun cancelScheduled(id: String) {
        val (chat, number) = scheduledMessage(id)
        host.session.td.call(obj("deleteMessages", "chat_id" to chat, "message_ids" to listOf(number), "revoke" to true))
    }

    /** Without a scheduling state Telegram sends the message at once. Asked once: a second ask finds nothing to send. */
    fun sendScheduledNow(id: String): String {
        val (chat, number) = scheduledMessage(id)
        host.mayWriteTo(chat)
        host.session.td.call(obj("editMessageSchedulingState", "chat_id" to chat, "message_id" to number))
        return id
    }

    private companion object {
        /** Telegram refuses a scheduled time that is nearer than this. */
        const val MIN_SCHEDULE_MS = 15_000L
    }
}
