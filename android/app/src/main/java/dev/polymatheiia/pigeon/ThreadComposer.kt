package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView

/**
 * What is typed in a thread and where it goes: the text box and its draft, the reply or edit bar, the chip that says
 * which of a person's chats a send goes to, and the send and scheduled send. A send that fails is given back as a
 * draft, to whichever screen shows the chat then.
 */
internal class ThreadComposer(
    private val screen: ThemedActivity,
    private val key: ChatKey,
    /** The person whose merged thread this is, 0 for the thread of one chat. */
    private val person: Long,
    private val sendSource: (EngineApi, ChatKey) -> Source,
    /** An action goes to the network of the message it is on. */
    private val sourceOf: (EngineApi, Message) -> Source,
    private val canSend: () -> Boolean,
    private val canSchedule: () -> Boolean,
    private val showError: (Throwable?) -> Unit,
    private val refresh: () -> Unit,
    /** The send box and the recording box follow the chat's ability to take a send. */
    private val updateComposer: () -> Unit,
) : Drafts.Screen {
    /** The message the next one replies to, or the one being edited. */
    private var replyTo: Message? = null
    private var editing: Message? = null

    /** Where a send goes in a person's thread, and the choices. It does not move while a draft is typed. */
    var target: ChatKey? = null
        private set
    private var choices = emptyList<Chat>()
    private var chosen = false
    private var chipShown: String? = null

    /** What each network is called. */
    var labels = emptyMap<String, String>()

    private val slot get() = if (person != 0L) Slot.Person(person) else Slot.Chat(key)
    private val input get() = screen.findViewById<EditText>(R.id.text)

    /** The box is a pill, the icons are tinted like the title bar's, and Send is filled with the accent. */
    private fun paintComposer(p: Palette) {
        val dp = screen.resources.displayMetrics.density
        input.apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 24 * dp
                setColor(p.surfaceContainerHigh)
            }
            setTextColor(p.onSurface)
            setHintTextColor(p.muted)
        }
        for (id in listOf(R.id.attach, R.id.mic)) screen.findViewById<android.widget.ImageButton>(id).apply {
            imageTintList = enabledOrNot(p.onSurface)
            background = Ui.ripple(null, p)
        }
        screen.findViewById<android.widget.ImageButton>(R.id.send).apply {
            imageTintList = enabledOrNot(p.onAccent)
            background = Ui.ripple(android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(p.accent)
            }, p.copy(accent = p.onAccent))
        }
    }

    /** A button that cannot be used now is drawn faded, not only left unanswered. */
    private fun enabledOrNot(color: Int) = android.content.res.ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf((color and 0x00FFFFFF) or 0x61000000, color),
    )

    fun bind(state: Bundle?) {
        if (state != null) {
            editing = state.getBundle(EDITING)?.let(::messageOf)
            replyTo = state.getBundle(REPLYING)?.let(::messageOf)
            state.getString(TARGET_NETWORK)?.let { target = ChatKey(it, state.getString(TARGET_ID).orEmpty()) }
            chosen = state.getBoolean(CHOSEN)
            setAside = state.getString(SET_ASIDE).orEmpty()
            showAction()
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(text: android.text.Editable) = tellTyping(text.isNotEmpty())
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        screen.findViewById<View>(R.id.target).apply {
            visibility = if (person != 0L) View.VISIBLE else View.GONE
            setOnClickListener { chooseTarget() }
        }
        screen.findViewById<View>(R.id.sim).setOnClickListener { chooseSim() }
        screen.findViewById<View>(R.id.action_cancel).setOnClickListener {
            endEdit()
            clearAction()
        }
        Drafts.attach(slot, this)
        // Read now: opening the thread reads the chat, which takes the notification away.
        Notifier.unsentText(screen, if (person != 0L) Slot.Person(person) else Slot.Chat(key))?.let(input::append)
        screen.findViewById<View>(R.id.send).setOnClickListener { send() }
        // A long press on Send is not seen by a screen reader: it is named as an action of the button.
        Ui.longPressAction(screen.findViewById<View>(R.id.send), screen.getString(R.string.thread_send_at_a_chosen_time)) { scheduleFromSend() }
        screen.findViewById<View>(R.id.send).setOnLongClickListener { scheduleFromSend(); true }
    }

    fun close() = Drafts.detach(slot, this)

    fun save(outState: Bundle) {
        // What the next send is: an edit sent as a new message would be a duplicate.
        editing?.let { outState.putBundle(EDITING, it.toBundle()) }
        replyTo?.let { outState.putBundle(REPLYING, it.toBundle()) }
        target?.let { outState.putString(TARGET_NETWORK, it.network); outState.putString(TARGET_ID, it.id) }
        outState.putBoolean(CHOSEN, chosen)
        outState.putString(SET_ASIDE, setAside)
    }

    /**
     * Tells a Matrix chat that the owner is typing, where their switch says so. Only what they type themselves counts:
     * a draft put back into a box they are not in does not. The SDK spaces the notices out itself.
     */
    private fun tellTyping(on: Boolean) {
        val to = target ?: key
        if (Accounts.kindOf(to.network)?.tellsTyping != true || !input.hasFocus() || !AppSettings(screen).matrixTyping) return
        Engine.call(screen, { sendSource(it, to).typing(to.id, on) }) {}
    }

    private fun send() {
        val text = input.text.toString()
        if (text.isBlank()) return
        // Cleared at once, so that a second tap cannot send it again.
        val replying = replyTo
        val editing = editing
        if (editing != null) endEdit() else input.text.clear()
        showError(null)
        val to = target ?: key
        clearAction()
        Engine.call(screen, { api ->
            when {
                editing != null -> { sourceOf(api, editing).edit(editing.id, text); "" }
                replying != null -> {
                    // The reply goes to the chat of the message it answers, so that chat is the one checked and woken.
                    val at = replying.chat ?: to
                    if (person != 0L) api.checkReplyTarget(person, at.network, at.id)
                    sourceOf(api, replying).reply(replying.id, text).also { Engine.inbox(api).sent(at) }
                }
                else -> sendSource(api, to).send(to.id, text).also { Engine.inbox(api).sent(to) }
            }
        }) { result ->
            // The answer may come after this screen is gone: the draft goes to whichever shows the chat now.
            result.onFailure { Drafts.failed(slot, Drafts.Draft(text, replying, editing, it, replying?.chat ?: to)) }
            // Sent, the draft is gone: the next message may move the chip again.
            if (result.isSuccess && input.text.isEmpty()) chosen = false
            if (!screen.isDestroyed) refresh()
        }
    }

    /** A long press on Send picks the time: the message goes to this chat, on this network, then. */
    private fun scheduleFromSend() {
        val text = input.text.toString()
        if (text.isBlank() || !canSend() || !canSchedule()) return
        TimePick.pick(screen, screen.getString(R.string.thread_send_at)) { at ->
            // Cleared at once, so that a second tap cannot schedule it twice.
            if (input.text.toString() != text) return@pick
            input.text.clear()
            showError(null)
            val to = target ?: key
            Engine.call(screen, { api -> sendSource(api, to).scheduler().schedule(to.id, text, at) }) { result ->
                result.fold({
                    android.widget.Toast.makeText(screen, screen.getString(R.string.filter_scheduled), android.widget.Toast.LENGTH_SHORT).show()
                }, { Drafts.failed(slot, Drafts.Draft(text, null, null, it, to)) })
            }
        }
    }

    override fun giveBack(draft: Drafts.Draft) {
        val typed = input.text.toString()
        // An edit gave the box back to the draft it had put aside: that waits again.
        if (typed.isEmpty() || (draft.editing != null && typed == givenBack && editing == null && replyTo == null)) {
            setAside = typed
            input.setText(draft.text)
            replyTo = draft.replyTo
            editing = draft.editing
            draft.target?.let(::moveTo)
        } else {
            // Something new is typed. It stays what it is, not the old edit or reply, and the unsent text stands before it.
            input.setText("${draft.text}\n$typed")
            // The two go out together, so they move off SMS with the unsent words, and never onto it.
            if (target?.network == NetworkKind.SMS.id) draft.target?.takeIf { it.network != NetworkKind.SMS.id }?.let(::moveTo)
        }
        input.setSelection(input.text.length)
        showAction()
        showError(draft.error)
    }

    /** A person's chip goes back to the chat that unsent words were for. */
    private fun moveTo(to: ChatKey) {
        if (person == 0L) return
        target = to
        chosen = true
        if (choices.isNotEmpty()) {
            showTarget()
            showSim()
            updateComposer()
        }
    }

    // The reply or edit bar

    /** What was typed before an edit took the box; it comes back when the edit ends. */
    private var setAside = ""
    private var givenBack = ""

    private fun endEdit() {
        if (editing == null) return
        input.setText(setAside)
        input.setSelection(input.text.length)
        givenBack = setAside
        setAside = ""
    }

    private fun clearAction() {
        replyTo = null
        editing = null
        showAction()
    }

    /** Reply on a message: in a person's thread the chip moves to its chat, draft or not, and shows the change. */
    fun startReply(message: Message) {
        endEdit()
        editing = null
        replyTo = message
        val chat = message.chat
        if (person != 0L && chat != null) {
            MessageActions.chipForReply(choices.map { it.key }, chat)?.let {
                target = it
                chosen = true
                showTarget()
                updateComposer()
            }
        }
        showAction()
    }

    fun startEdit(message: Message) {
        if (editing == null) setAside = input.text.toString()
        replyTo = null
        editing = message
        input.setText(message.body)
        input.setSelection(input.text.length)
        showAction()
    }

    private fun showAction() {
        val bar = screen.findViewById<View>(R.id.action_bar)
        val text = screen.findViewById<TextView>(R.id.action_text)
        val target = editing ?: replyTo
        bar.visibility = if (target == null) View.GONE else View.VISIBLE
        text.text = when {
            editing != null -> screen.getString(R.string.thread_editing, editing?.body.orEmpty())
            target != null -> "Replying to ${target.senderName.ifEmpty { "yourself" }}: ${target.body}"
            else -> ""
        }
    }

    /** The bars and the composer take the palette of the look. */
    fun paint(p: Palette) {
        screen.findViewById<View>(R.id.action_bar).setBackgroundColor(p.surfaceContainer)
        screen.findViewById<View>(R.id.action_strip).setBackgroundColor(p.accent)
        screen.findViewById<TextView>(R.id.action_text).setTextColor(p.onSurface)
        paintComposer(p)
    }

    // The chip

    /** Where a person's reply goes after a load: a chip that was moved by hand, or has a draft behind it, stays while its chat takes replies. */
    fun setTargets(targets: ReplyTargets, stops: Map<String, String>) {
        choices = targets.choices
        val kept = target?.takeIf { current -> choices.any { it.key == current } && (chosen || input.text.isNotEmpty()) }
        // Not a network that has stopped, while another one of the person's takes a reply.
        fun runs(key: ChatKey?) = key != null && stops[key.network].orEmpty() == ""
        // SMS never stands in for an encrypted chat: it is not encrypted and may cost, so only the owner moves there.
        val encrypted = targets.default?.network != NetworkKind.SMS.id && choices.any { it.key.network != NetworkKind.SMS.id }
        fun standsIn(key: ChatKey) = runs(key) && !(encrypted && key.network == NetworkKind.SMS.id)
        target = kept ?: targets.default?.takeIf(::runs) ?: choices.firstOrNull { standsIn(it.key) }?.key ?: targets.default
        showTarget()
    }

    /** Whether the chip offers a chat, other than the one it says, that [takes] accepts. */
    fun offersOther(takes: (ChatKey) -> Boolean) = choices.size > 1 && choices.any { it.key != target && takes(it.key) }

    private fun targetLabel(chat: Chat): String {
        val network = labels[chat.key.network] ?: networkLabel(chat.key.network)
        return if (choices.count { it.key.network == chat.key.network } > 1) "$network, ${chat.name}" else network
    }

    private fun showTarget() {
        val chip = screen.findViewById<TextView>(R.id.target)
        val label = choices.firstOrNull { it.key == target }?.let(::targetLabel)
        val text = label ?: screen.getString(R.string.thread_no_reply)
        // The chip changing networks is the one thing here worth a movement; the first showing is not a change.
        val moved = label != null && chipShown != null && chipShown != label
        if (label != null) chipShown = label
        chip.text = text
        if (moved) ThreadMotion.chipChanged(chip, Motion.reduced(screen))
        // Said as it reads, so a screen reader and voice control both get the network.
        chip.contentDescription = if (label != null) screen.getString(R.string.thread_reply_on, label) else screen.getString(R.string.thread_reply_on_no_chat_takes)
    }

    private fun chooseTarget() {
        if (choices.size < 2) return
        AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.thread_reply_on2))
            .setItems(choices.map(::targetLabel).toTypedArray()) { _, which ->
                target = choices[which].key
                chosen = true
                // A reply stays only on the chat it was made on.
                if (replyTo != null && (MessageActions.replyAfterChip(replyTo?.chat, target?.network.orEmpty()) == null || replyTo?.chat != target)) {
                    replyTo = null
                    showAction()
                }
                showTarget()
                showSim()
                updateComposer()
            }
            .showThemed()
    }

    // The SIM

    private var sims = emptyList<SmsSend.Sim>()

    /** The chip that names the SIM: there only where the message would go as a text and the phone has two. */
    fun showSim() {
        val chip = screen.findViewById<TextView>(R.id.sim)
        val to = target ?: key
        if (to.network != NetworkKind.SMS.id) {
            chip.visibility = View.GONE
            return
        }
        val app = screen.applicationContext
        Engine.read(screen, { _ ->
            val there = SmsSend.sims(app)
            there to if (there.size < 2) -1 else SmsSend.subFor(app, to.id)
        }) { result ->
            // The chip may have moved to another chat meanwhile.
            if (screen.isDestroyed || to != (target ?: key)) return@read
            val (there, sub) = result.getOrNull() ?: return@read
            sims = there
            val name = there.firstOrNull { it.id == sub }?.name
            chip.visibility = if (there.size < 2 || name == null) View.GONE else View.VISIBLE
            chip.text = name.orEmpty()
            chip.contentDescription = screen.getString(R.string.sms_send_from_sim, name.orEmpty())
        }
    }

    private fun chooseSim() {
        val to = target ?: key
        val there = sims
        AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.sms_send_from))
            .setItems(there.map { it.name }.toTypedArray()) { _, which ->
                val app = screen.applicationContext
                Engine.read(screen, { _ -> SmsSend.pick(app, to.id, there[which].id) }) {
                    if (!screen.isDestroyed) showSim()
                }
            }
            .showThemed()
    }

    /** Enough of a message to name it and to send an action to it. */
    private fun Message.toBundle() = Bundle().apply {
        putString("id", id)
        putString("senderName", senderName)
        putString("body", body)
        putLong("timestampMS", timestampMS)
        putBoolean("fromMe", fromMe)
        chat?.let { putString("network", it.network); putString("chatID", it.id) }
    }

    private fun messageOf(bundle: Bundle) = Message(
        bundle.getString("id").orEmpty(), bundle.getString("senderName").orEmpty(), bundle.getString("body").orEmpty(), "",
        bundle.getLong("timestampMS"), bundle.getBoolean("fromMe"),
        chat = bundle.getString("network")?.let { ChatKey(it, bundle.getString("chatID").orEmpty()) },
    )

    private companion object {
        const val EDITING = "editing"
        const val REPLYING = "replying"
        const val TARGET_NETWORK = "targetNetwork"
        const val TARGET_ID = "targetID"
        const val CHOSEN = "chosen"
        const val SET_ASIDE = "setAside"
    }
}
