package dev.quemachine.unifiedmessenger

import android.app.AlertDialog
import android.widget.EditText

/** The menu of the thread's title bar: linking this chat to a person, and for a person's thread unlinking and which name and picture the person has. */
internal class ThreadPersonMenu(
    private val screen: ThemedActivity,
    private val key: ChatKey,
    private val name: () -> String,
    /** The person of the thread, 0 for the thread of one chat. */
    private val person: Long,
    private val members: () -> List<Chat>,
    private val labels: () -> Map<String, String>,
    private val showError: (Throwable?) -> Unit,
    private val refresh: () -> Unit,
    /** The thread is of the person who keeps the other chats, or of nobody once only one is left. */
    private val leave: () -> Unit,
    /** What else the menu offers, from the screen's other parts. */
    private val extra: () -> List<Pair<String, () -> Unit>> = { emptyList() },
) {
    private fun named(member: Chat) = describe(member, labels()).substringBefore('\n')

    fun show() {
        val items = mutableListOf(screen.getString(R.string.thread_link_to_person) to { screen.startActivity(LinkActivity.intent(screen, key, name())) })
        items += extra()
        if (person != 0L && members().size > 1) {
            for (member in members()) items += screen.getString(R.string.thread_unlink, named(member)) to { confirmUnlink(member) }
            items += screen.getString(R.string.thread_choose_name) to ::chooseName
            items += screen.getString(R.string.settings_choose_picture) to ::choosePicture
        }
        AlertDialog.Builder(screen)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .showThemed()
    }

    private fun confirmUnlink(member: Chat) {
        AlertDialog.Builder(screen)
            .setMessage(screen.getString(R.string.thread_give_a_conversation_of_its, named(member)))
            .setNegativeButton(screen.getString(R.string.action_cancel), null)
            .setPositiveButton(screen.getString(R.string.thread_unlink2)) { _, _ ->
                showError(null)
                Engine.call(screen, { api -> api.splitChat(member.key.network, member.key.id) }) { result ->
                    result.fold({ leave() }, { showError(it) })
                }
            }
            .showThemed()
    }

    private fun chooseName() {
        val names = members().map { it.name }.filter { it.isNotEmpty() }.distinct()
        AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.folders_name))
            .setItems(names.toTypedArray()) { _, which -> setName(names[which]) }
            .setNeutralButton(screen.getString(R.string.thread_typed_name)) { _, _ ->
                val input = EditText(screen)
                val box = Ui.labelled(screen, screen.getString(R.string.folders_name), input).apply {
                    val side = screen.resources.getDimensionPixelSize(R.dimen.space_l)
                    setPadding(side, side, side, 0)
                }
                screen.look.paintDialogContent(box)
                AlertDialog.Builder(screen)
                    .setView(box)
                    .setNegativeButton(screen.getString(R.string.action_cancel), null)
                    .setPositiveButton(screen.getString(R.string.media_save)) { _, _ -> setName(input.text.toString()) }
                    .showThemed()
            }
            .showThemed()
    }

    private fun setName(name: String) {
        showError(null)
        Engine.call(screen, { api -> api.setPersonName(person, name) }) { result ->
            result.onFailure { showError(it) }
            refresh()
        }
    }

    private fun choosePicture() {
        AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.thread_picture_from))
            .setItems(members().map(::named).toTypedArray()) { _, which ->
                val chat = members()[which].key
                showError(null)
                Engine.call(screen, { api -> api.setPersonPicture(person, chat.network, chat.id) }) { result ->
                    result.onFailure { showError(it) }
                    refresh()
                }
            }
            .showThemed()
    }
}
