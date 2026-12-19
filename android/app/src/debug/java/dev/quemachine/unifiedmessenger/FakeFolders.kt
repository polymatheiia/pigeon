package dev.quemachine.unifiedmessenger

import org.json.JSONArray
import org.json.JSONObject

/**
 * Folders as the engine keeps them: by hand or by rules, one row per person. A part of [FakeEngineApi], which holds the
 * people and the snoozes the rules read, and which calls it under its own lock.
 */
internal class FakeFolders(private val engine: FakeEngineApi) : EngineFolders {
    private class FolderState(val id: Long, var name: String, var icon: String, var rules: FolderRules) {
        /** Person to whether they are left out of a folder whose rules would take them in. */
        val byHand = linkedMapOf<Long, Boolean>()

        /** The same for a chat with no person: a group. */
        val chatByHand = linkedMapOf<ChatKey, Boolean>()
    }

    private val folderStates = mutableListOf<FolderState>()
    private var lastFolder = 0L

    private fun folderState(id: Long) = folderStates.firstOrNull { it.id == id } ?: error("no such folder")

    private fun checkFolderName(name: String, except: Long) {
        check(name.isNotBlank()) { "a folder needs a name" }
        check(!name.trim().equals("all", ignoreCase = true)) { "a folder cannot be named All" }
        check(folderStates.none { it.id != except && it.name.trim().equals(name.trim(), ignoreCase = true) }) {
            "a folder with that name exists"
        }
    }

    private fun FolderRules.admits() = networks.isNotEmpty() || groupsOnly || unreadOnly || requests

    private fun FolderState.takes(row: PersonRow): Boolean {
        val excluded = if (row.personID != 0L) byHand[row.personID] else chatByHand[row.members[0].key]
        val member = when (excluded) {
            true -> false
            false -> true
            null -> rules.admits() &&
                (rules.networks.isEmpty() || row.members.any { !it.archived && it.key.network in rules.networks }) &&
                (!rules.groupsOnly || row.personID == 0L && row.members[0].isGroup) &&
                (!rules.unreadOnly || row.unread) && (!rules.requests || row.request)
        }
        return member && !(row.request && !rules.requests) && !(row.muted && rules.excludeMuted)
    }

    /** The engine's rows that the folder lists, each as JSON and parsed. */
    private fun FolderState.rowObjects(): List<Pair<JSONObject, PersonRow>> {
        val all = JSONArray(engine.people())
        return (0 until all.length()).map { all.getJSONObject(it) }
            .map { it to parsePeopleRows(JSONArray().put(it).toString()).single() }.filter { takes(it.second) }
    }

    override fun folders(): String = JSONArray(
        folderStates.mapIndexed { position, f ->
            var unread = 0
            var mutedUnread = 0
            val rows = f.rowObjects().map { it.second }
            for (row in rows) {
                val snoozed = row.members.any { engine.snoozes[it.key.network to it.key.id]?.woken == false }
                if (!row.unread || row.request || snoozed) continue
                if (row.muted) mutedUnread++ else unread++
            }
            JSONObject().put("id", f.id).put("name", f.name).put("icon", f.icon).put("position", position)
                .put(
                    "rules",
                    JSONObject().put("networks", JSONArray(f.rules.networks)).put("groupsOnly", f.rules.groupsOnly)
                        .put("unreadOnly", f.rules.unreadOnly).put("requests", f.rules.requests)
                        .put("excludeMuted", f.rules.excludeMuted),
                )
                .put("people", rows.size).put("unread", unread).put("mutedUnread", mutedUnread)
        },
    ).toString()

    override fun folderPeople(folderID: Long): String {
        val folder = folderState(folderID)
        return JSONArray(folder.rowObjects().map { it.first }).toString()
    }

    override fun createFolder(name: String, icon: String, rules: FolderRules): Long {
        checkFolderName(name, 0)
        val folder = FolderState(++lastFolder, name.trim(), icon, rules)
        folderStates += folder
        engine.organiseChanged()
        return folder.id
    }

    override fun renameFolder(folderID: Long, name: String, icon: String) {
        val folder = folderState(folderID)
        checkFolderName(name, folderID)
        folder.name = name.trim()
        folder.icon = icon
        engine.organiseChanged()
    }

    override fun setFolderRules(folderID: Long, rules: FolderRules) {
        folderState(folderID).rules = rules
        engine.organiseChanged()
    }

    override fun moveFolder(folderID: Long, up: Boolean) {
        val from = folderStates.indexOf(folderState(folderID))
        val to = if (up) from - 1 else from + 1
        if (to in folderStates.indices) java.util.Collections.swap(folderStates, from, to)
        engine.organiseChanged()
    }

    override fun deleteFolder(folderID: Long) {
        folderStates.remove(folderState(folderID))
        engine.organiseChanged()
    }

    override fun addToFolder(folderID: Long, personID: Long) {
        val folder = folderState(folderID)
        check(personID != 0L && engine.hasPerson(personID)) { "no such person" }
        folder.byHand[personID] = false
        engine.organiseChanged()
    }

    override fun addChatToFolder(folderID: Long, network: String, chatID: String) {
        val person = engine.personOf(network, chatID)
        if (person != 0L) return addToFolder(folderID, person)
        folderState(folderID).chatByHand[ChatKey(network, chatID)] = false
        engine.organiseChanged()
    }

    override fun removeChatFromFolder(folderID: Long, network: String, chatID: String) {
        val person = engine.personOf(network, chatID)
        if (person != 0L) return removeFromFolder(folderID, person)
        val folder = folderState(folderID)
        if (folder.rules.admits()) folder.chatByHand[ChatKey(network, chatID)] = true else folder.chatByHand.remove(ChatKey(network, chatID))
        engine.organiseChanged()
    }

    override fun removeFromFolder(folderID: Long, personID: Long) {
        val folder = folderState(folderID)
        if (folder.rules.admits()) {
            check(engine.hasPerson(personID)) { "no such person" }
            folder.byHand[personID] = true
        } else {
            folder.byHand.remove(personID)
        }
        engine.organiseChanged()
    }

    /** Two people became one: what was done by hand for [from] now counts for [into]. */
    fun merged(from: Long, into: Long) {
        for (folder in folderStates) folder.byHand.remove(from)?.let { gone -> folder.byHand[into] = folder.byHand[into]?.and(gone) ?: gone }
    }

    /** A chat was split off a person: it keeps what was done by hand for them. */
    fun split(person: Long, newPerson: Long) {
        for (folder in folderStates) folder.byHand[person]?.let { folder.byHand[newPerson] = it }
    }
}
