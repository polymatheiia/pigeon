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
) {
    private fun named(member: Chat) = describe(member, labels()).substringBefore('\n')

    fun show() {
        val items = mutableListOf("Link to person" to { screen.startActivity(LinkActivity.intent(screen, key, name())) })
        if (person != 0L && members().size > 1) {
            for (member in members()) items += "Unlink ${named(member)}" to { confirmUnlink(member) }
            items += "Choose name" to ::chooseName
            items += "Choose picture" to ::choosePicture
        }
        AlertDialog.Builder(screen)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .showThemed()
    }

    private fun confirmUnlink(member: Chat) {
        AlertDialog.Builder(screen)
            .setMessage("Give ${named(member)} a conversation of its own again? No message is lost.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unlink") { _, _ ->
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
            .setTitle("Name")
            .setItems(names.toTypedArray()) { _, which -> setName(names[which]) }
            .setNeutralButton("Typed name") { _, _ ->
                val input = EditText(screen)
                screen.look.paintDialogContent(input)
                AlertDialog.Builder(screen)
                    .setView(input)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save") { _, _ -> setName(input.text.toString()) }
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
            .setTitle("Picture from")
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
