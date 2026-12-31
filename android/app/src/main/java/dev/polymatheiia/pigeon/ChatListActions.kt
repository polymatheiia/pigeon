package dev.polymatheiia.pigeon

import android.app.AlertDialog

/** What a long press on a chat list row offers: pin, snooze, end a snooze, and the folders the chat is in. The owner's, kept in this app only. */
internal class ChatListActions(
    private val screen: ThemedActivity,
    private val showError: (Throwable?) -> Unit,
    private val refresh: () -> Unit,
) {
    fun organise(row: PersonRow) {
        val chat = row.primary
        val snoozed = row.members.any { it.snoozedUntilMS > 0 }
        // Of a person's chats, only those kept on this phone can be deleted here.
        val here = row.members.filter { Accounts.kindOf(it.key.network)?.deletes == true }
        val delete = screen.getString(R.string.sms_delete_texts)
        val items = buildList {
            add(if (row.pinned) "Unpin" else "Pin")
            add(if (snoozed) "Change snooze" else "Snooze")
            if (snoozed) add("End snooze")
            add("Add to folder")
            if (here.isNotEmpty()) add(delete)
        }
        AlertDialog.Builder(screen).setTitle(row.name.ifEmpty { chat.name }.ifEmpty { UNNAMED })
            .setItems(items.toTypedArray()) { _, which ->
                // A person's chats are put off together.
                when (items[which]) {
                    "Pin", "Unpin" -> change { inbox -> row.members.forEach { inbox.pin(it.key, !row.pinned) } }
                    "Add to folder" -> chooseFolders(row)
                    delete -> confirmDelete(here)
                    "End snooze" -> change { inbox -> row.members.forEach { inbox.unsnooze(it.key) } }
                    else -> TimePick.pick(screen, "Snooze until") { at -> change { inbox -> row.members.forEach { inbox.snooze(it.key, at) } } }
                }
            }.showThemed()
    }

    private fun confirmDelete(chats: List<Chat>) {
        AlertDialog.Builder(screen)
            .setMessage(screen.getString(R.string.sms_delete_thread_ask))
            .setNegativeButton(screen.getString(R.string.action_cancel), null)
            .setPositiveButton(screen.getString(R.string.sms_delete)) { _, _ ->
                change { inbox -> chats.forEach { inbox.source(it.key.network).deleteChat(it.key.id) } }
            }
            .showThemed()
    }

    /**
     * The folders as checkboxes: ticking puts the chat's person (or the group, which is a chat) in the folder, unticking
     * takes it out. Each tick is made at once. In a folder with rules, unticking keeps the person out of it.
     */
    private fun chooseFolders(row: PersonRow) {
        Engine.read(screen, { api ->
            val inbox = Engine.inbox(api)
            parseFolders(api.folders()).map { it to FolderMembership.contains(inbox.folderRows(api, it.id), row) }
        }) { result ->
            result.fold({ list ->
                val title = row.name.ifEmpty { row.primary.name }.ifEmpty { UNNAMED }
                val dialog = AlertDialog.Builder(screen).setTitle("Folders for $title")
                if (list.isEmpty()) {
                    dialog.setMessage("No folders yet.")
                } else {
                    dialog.setMultiChoiceItems(list.map { it.first.name }.toTypedArray(), list.map { it.second }.toBooleanArray()) { _, which, checked ->
                        val folder = list[which].first
                        val key = row.primary.key
                        showError(null)
                        Engine.call(screen, { api ->
                            if (checked) api.addChatToFolder(folder.id, key.network, key.id) else api.removeChatFromFolder(folder.id, key.network, key.id)
                        }) { done ->
                            done.onFailure { showError(it) }
                            refresh()
                        }
                    }
                }
                dialog.setNeutralButton("Edit folders") { _, _ -> screen.startActivity(FolderEditorActivity.intent(screen)) }
                    .setPositiveButton("Done", null).showThemed()
            }, { showError(it) })
        }
    }

    private fun change(call: (Inbox) -> Unit) {
        showError(null)
        Engine.call(screen, { api -> call(Engine.inbox(api)) }) { result ->
            result.onFailure { showError(it) }
            refresh()
            DueWork.run(screen)
        }
    }
}
