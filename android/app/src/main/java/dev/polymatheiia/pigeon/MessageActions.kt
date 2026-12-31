package dev.polymatheiia.pigeon

/** What the long-press menu of a message offers, and the rules for replying in a merged thread. Pure, so it is tested alone. */
object MessageActions {
    val QUICK = listOf("\u2764\uFE0F", "\uD83D\uDC4D", "\uD83D\uDE02", "\uD83D\uDE2E", "\uD83D\uDE22", "\uD83D\uDE4F")
    val MORE = listOf(
        "\uD83D\uDD25", "\uD83C\uDF89", "\uD83D\uDE0D", "\uD83E\uDD14", "\uD83D\uDE21", "\uD83D\uDC4E",
        "\uD83D\uDC4F", "\uD83D\uDE4C", "\uD83D\uDE2D", "\uD83E\uDD23", "\uD83D\uDE0A", "\uD83D\uDCAF",
    )

    enum class Item { REPLY, COPY, EDIT, UNSEND, DELETE }

    /** The six quick reactions the chat takes; when it takes only others, those. */
    fun quick(allowed: Allowed): List<String> = when {
        !allowed.react -> emptyList()
        allowed.emoji.isEmpty() -> QUICK
        else -> QUICK.filter { it in allowed.emoji }.ifEmpty { allowed.emoji.take(QUICK.size) }
    }

    /** The rest of the choice, behind "more": nothing the chat does not take. */
    fun more(allowed: Allowed): List<String> = when {
        !allowed.react -> emptyList()
        allowed.emoji.isEmpty() -> MORE
        else -> allowed.emoji.filter { it !in quick(allowed) }
    }

    /** What the menu lists for a message: only what the network allows, and nothing for a line that says "unsent". */
    fun items(message: Message): List<Item> {
        if (message.unsent) return emptyList()
        val a = message.actions
        return buildList {
            if (a.reply) add(Item.REPLY)
            if (message.body.isNotEmpty()) add(Item.COPY)
            if (a.edit) add(Item.EDIT)
            if (a.unsend) add(Item.UNSEND)
            if (a.delete) add(Item.DELETE)
        }
    }

    /** The reaction of the owner's to take back when tapping [emoji] again, else null. */
    fun toggle(message: Message, emoji: String): Boolean = message.reactions.any { it.emoji == emoji && it.mine }

    /** In a thread that merges networks, replying to a message moves the chip to that message's network, draft or not. */
    fun chipAfterReply(target: ChatKey): String = target.network

    /** Switching the chip away from the network of the reply target drops the reply. */
    fun replyAfterChip(target: ChatKey?, chip: String): ChatKey? = target?.takeIf { it.network == chip }

    /**
     * The choice the chip moves to when replying to a message of [replyTarget]: that very chat when the chip offers
     * it, else a chat of the network [chipAfterReply] names; null when the chip offers none (the reply still goes to
     * the message's own chat).
     */
    fun chipForReply(choices: List<ChatKey>, replyTarget: ChatKey): ChatKey? =
        choices.firstOrNull { it == replyTarget }
            ?: choices.firstOrNull { it.network == chipAfterReply(replyTarget) }

    /** One line for a reaction row: "❤️ 2  👍". */
    fun summary(reactions: List<Reaction>): String =
        reactions.joinToString("  ") { if (it.count > 1) "${it.emoji} ${it.count}" else it.emoji }

    /** The words of a quote: who, and what they said, or why that is not there. */
    fun quoteText(quote: Quote): String = when {
        quote.unsent -> "Message unsent"
        quote.missing -> "Original message not loaded"
        else -> listOf(quote.senderName, quote.body).filter { it.isNotEmpty() }.joinToString("\n")
    }
}
