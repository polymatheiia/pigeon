package dev.quemachine.unifiedmessenger

import org.json.JSONObject

/** What the message actions of [TelegramSource] need from it. */
internal interface TelegramHost {
    val session: TelegramSession
    val network: String
    fun <T> locked(block: () -> T): T
    fun mayAct(chat: Long)
    fun mayWriteTo(chat: Long)
    fun outcomeOf(chat: Long, sent: JSONObject): String
    fun announce(type: String, chatID: String, messageID: String)
    fun nameOf(message: JSONObject): String
}

/** Reacting, replying, editing and unsending on Telegram, and the quote a reply shows. */
internal class TelegramActions(private val host: TelegramHost, private val gone: MutableSet<String>) {
    /** What a reply points at, read from the phone's own copy of the original, never a stored copy. */
    fun quoteOf(message: JSONObject): Quote? {
        val target = tgReplyTarget(message)
        if (target == 0L) return null
        val chat = message.optLong("chat_id")
        val id = tgMessageID(chat, target)
        if (host.locked { id in gone }) return Quote(id, unsent = true)
        val original = try {
            host.session.td.call(obj("getMessageLocally", "chat_id" to chat, "message_id" to target))
        } catch (e: TdError) {
            return Quote(id, missing = true)
        }
        val body = tgBody(original.optJSONObject("content"))
        return Quote(id, host.nameOf(original), if (body.length > QUOTE_LENGTH) body.take(QUOTE_LENGTH) + "\u2026" else body)
    }

    /** What the owner's own reaction to a message is now, as emoji. */
    private fun chosen(chat: Long, number: Long): List<String> {
        val message = try {
            host.session.td.call(obj("getMessageLocally", "chat_id" to chat, "message_id" to number))
        } catch (e: TdError) {
            return emptyList()
        }
        return tgReactions(message).filter { it.mine }.map { it.emoji }
    }

    private fun reactionType(emoji: String) = obj("reactionTypeEmoji", "emoji" to emoji)

    private fun target(messageID: String) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")

    /** Reacts, and so replaces an earlier reaction of the owner's, as on the other networks. */
    fun react(messageID: String, emoji: String) {
        val (chat, number) = target(messageID)
        host.mayAct(chat)
        for (earlier in chosen(chat, number).filter { it != emoji }) {
            host.session.td.call(obj("removeMessageReaction", "chat_id" to chat, "message_id" to number, "reaction_type" to reactionType(earlier)))
        }
        host.session.td.call(
            obj(
                "addMessageReaction",
                "chat_id" to chat,
                "message_id" to number,
                "reaction_type" to reactionType(emoji),
                "is_big" to false,
                "update_recent_reactions" to true,
            ),
        )
        host.announce("reaction", chat.toString(), messageID)
    }

    fun unreact(messageID: String, emoji: String) {
        val (chat, number) = target(messageID)
        host.mayAct(chat)
        host.session.td.call(obj("removeMessageReaction", "chat_id" to chat, "message_id" to number, "reaction_type" to reactionType(emoji)))
        host.announce("reaction", chat.toString(), messageID)
    }

    fun reply(messageID: String, text: String): String {
        val (chat, number) = target(messageID)
        host.mayWriteTo(chat)
        val sent = host.session.td.call(
            obj(
                "sendMessage",
                "chat_id" to chat,
                "reply_to" to obj("inputMessageReplyToMessage", "chat_id" to chat, "message_id" to number),
                "input_message_content" to obj(
                    "inputMessageText",
                    "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
                    "clear_draft" to false,
                ),
            ),
        )
        return host.outcomeOf(chat, sent)
    }

    fun edit(messageID: String, text: String) {
        val (chat, number) = target(messageID)
        host.mayWriteTo(chat)
        host.session.td.call(
            obj(
                "editMessageText",
                "chat_id" to chat,
                "message_id" to number,
                "input_message_content" to obj(
                    "inputMessageText",
                    "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
                    "clear_draft" to false,
                ),
            ),
        )
        host.announce("message", chat.toString(), messageID)
    }

    /** Takes the message back for everyone: Telegram then removes it, with no line. */
    fun unsend(messageID: String) {
        val (chat, number) = target(messageID)
        host.mayAct(chat)
        host.session.td.call(obj("deleteMessages", "chat_id" to chat, "message_ids" to listOf(number), "revoke" to true))
        host.locked { gone.add(messageID) }
        host.announce("message", chat.toString(), messageID)
    }

    private companion object {
        const val QUOTE_LENGTH = 200
    }
}
