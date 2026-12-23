package dev.polymatheiia.pigeon

import java.io.File
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a folder is, whoever keeps it: the same tests run on the real engine and on [FakeEngineApi], so the
 * screens that are tested against the fake meet the behaviour the real engine has.
 */
abstract class FolderContract {
    abstract fun open(listener: (String) -> Unit): EngineApi

    @After fun close() = engines.forEach { it.close() }

    private val engines = mutableListOf<EngineApi>()
    private val events = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun chat(network: String, id: String, name: String, at: Long, unread: Boolean = false, muted: Boolean = false,
        request: Boolean = false, group: Boolean = false, archived: Boolean = false) =
        Chat(ChatKey(network, id), name, "", at, isGroup = group, unread = unread, muted = muted, request = request, archived = archived)

    /** Anna, Cy (snoozed) and Dee (archived) and a group on Telegram; Bob (muted) and Eve (a request) on WhatsApp. */
    private fun world(): EngineApi {
        val engine = open { events += it }.also { engines += it }
        engine.networkChanged(
            "telegram",
            JSONArray(
                listOf(
                    chat("telegram", "t1", "Anna", 80, unread = true), chat("telegram", "t2", "Cy", 60, unread = true),
                    chat("telegram", "t3", "Dee", 50, unread = true, archived = true),
                    chat("telegram", "-1", "Team", 40, unread = true, group = true),
                ).map { it.toMemberJSON() },
            ).toString(),
        )
        engine.networkChanged(
            "whatsapp1",
            JSONArray(
                listOf(
                    chat("whatsapp1", "w1", "Bob", 30, unread = true, muted = true),
                    chat("whatsapp1", "w2", "Eve", 10, unread = true, request = true),
                ).map { it.toMemberJSON() },
            ).toString(),
        )
        engine.snooze("telegram", "t2", System.currentTimeMillis() + 3_600_000)
        return engine
    }

    private fun EngineApi.person(network: String, id: String) = personOf(network, id).also { assertTrue(it != 0L) }
    private fun EngineApi.names(folder: Long) = parsePeopleRows(folderPeople(folder)).map { it.name }
    private fun EngineApi.folder(id: Long) = parseFolders(folders()).single { it.id == id }

    @Test
    fun noFoldersIsAnEmptyList() {
        assertEquals(emptyList<Folder>(), parseFolders(world().folders()))
    }

    @Test
    fun foldersKeepTheirOrderAndCanBeRenamedMovedAndDeleted() {
        val engine = world()
        val a = engine.createFolder("Work", "briefcase", FolderRules())
        val b = engine.createFolder("Family", "", FolderRules(networks = listOf("telegram"), excludeMuted = true))
        val c = engine.createFolder("Misc", "star", FolderRules())
        assertEquals(listOf("Work", "Family", "Misc"), parseFolders(engine.folders()).map { it.name })
        assertEquals(listOf(0, 1, 2), parseFolders(engine.folders()).map { it.position })
        assertEquals(FolderRules(listOf("telegram"), excludeMuted = true), engine.folder(b).rules)
        assertEquals("briefcase", engine.folder(a).icon)

        engine.moveFolder(c, up = true)
        assertEquals(listOf("Work", "Misc", "Family"), parseFolders(engine.folders()).map { it.name })
        engine.moveFolder(a, up = true)
        engine.moveFolder(b, up = false)
        assertEquals("at an end nothing changes", listOf("Work", "Misc", "Family"), parseFolders(engine.folders()).map { it.name })

        engine.renameFolder(a, "Office", "desk")
        assertEquals("Office", engine.folder(a).name)
        assertEquals("desk", engine.folder(a).icon)
        engine.setFolderRules(a, FolderRules(groupsOnly = true))
        assertEquals(FolderRules(groupsOnly = true), engine.folder(a).rules)

        engine.deleteFolder(b)
        assertEquals(listOf("Office", "Misc"), parseFolders(engine.folders()).map { it.name })
        assertEquals(listOf(0, 1), parseFolders(engine.folders()).map { it.position })
        assertThrows(Exception::class.java) { engine.deleteFolder(b) }
        assertThrows(Exception::class.java) { engine.folderPeople(b) }
        assertThrows(Exception::class.java) { engine.renameFolder(b, "x", "") }
    }

    @Test
    fun aFolderNeedsAFreeName() {
        val engine = world()
        val a = engine.createFolder("Work", "", FolderRules())
        engine.createFolder("Family", "", FolderRules())
        assertThrows(Exception::class.java) { engine.createFolder("  ", "", FolderRules()) }
        assertThrows(Exception::class.java) { engine.createFolder(" work ", "", FolderRules()) }
        assertThrows(Exception::class.java) { engine.renameFolder(a, "FAMILY", "") }
        engine.renameFolder(a, "work", "")
        assertEquals(listOf("work", "Family"), parseFolders(engine.folders()).map { it.name })
    }

    @Test
    fun peopleAddedByHandCountOnlyWhatIsUnreadAndLiveInTheList() {
        val engine = world()
        val f = engine.createFolder("Close", "", FolderRules())
        for ((network, id) in listOf("whatsapp1" to "w1", "telegram" to "t2", "telegram" to "t1", "whatsapp1" to "w2")) {
            engine.addToFolder(f, engine.person(network, id))
        }
        engine.addToFolder(f, engine.person("telegram", "t1"))
        // Eve is a request: not in the list. Cy is snoozed: in the list, not counted.
        assertEquals(listOf("Anna", "Cy", "Bob"), engine.names(f))
        val folder = engine.folder(f)
        assertEquals(3, folder.people)
        assertEquals(1, folder.unread)
        assertEquals(1, folder.mutedUnread)
        engine.removeFromFolder(f, engine.person("telegram", "t1"))
        engine.removeFromFolder(f, engine.person("telegram", "t1"))
        assertEquals(listOf("Cy", "Bob"), engine.names(f))
    }

    @Test
    fun aGroupIsAddedByItsChatAndLeavesTheSameWay() {
        val engine = world()
        val f = engine.createFolder("Family", "", FolderRules())
        engine.addChatToFolder(f, "telegram", "-1")
        engine.addChatToFolder(f, "telegram", "-1")
        engine.addChatToFolder(f, "telegram", "t1")
        assertEquals(listOf("Anna", "Team"), engine.names(f))
        assertEquals(2, engine.folder(f).unread.toLong())
        engine.snooze("telegram", "-1", System.currentTimeMillis() + 3_600_000)
        assertEquals(2, engine.folder(f).people.toLong())
        assertEquals("a snoozed group is listed and not counted", 1, engine.folder(f).unread.toLong())
        engine.removeChatFromFolder(f, "telegram", "-1")
        engine.removeChatFromFolder(f, "telegram", "t1")
        assertEquals(emptyList<String>(), engine.names(f))
        assertThrows(Exception::class.java) { engine.addChatToFolder(f + 99, "telegram", "-1") }
    }

    @Test
    fun aGroupCanBeLeftOutOfARuleFolder() {
        val engine = world()
        val f = engine.createFolder("Groups", "", FolderRules(groupsOnly = true))
        assertEquals(listOf("Team"), engine.names(f))
        engine.removeChatFromFolder(f, "telegram", "-1")
        assertEquals(emptyList<String>(), engine.names(f))
        engine.addChatToFolder(f, "telegram", "-1")
        assertEquals(listOf("Team"), engine.names(f))
    }

    @Test
    fun noFolderIsNamedAll() {
        val engine = world()
        assertThrows(Exception::class.java) { engine.createFolder(" ALL ", "", FolderRules()) }
        val f = engine.createFolder("Work", "", FolderRules())
        assertThrows(Exception::class.java) { engine.renameFolder(f, "all", "") }
        engine.renameFolder(f, "All of us", "")
        assertEquals(listOf("All of us"), parseFolders(engine.folders()).map { it.name })
    }

    @Test
    fun aGroupAndAMissingFolderRefuseAnAdd() {
        val engine = world()
        val f = engine.createFolder("Close", "", FolderRules())
        assertThrows(Exception::class.java) { engine.addToFolder(f, 0) }
        assertThrows(Exception::class.java) { engine.addToFolder(f + 99, engine.person("telegram", "t1")) }
        assertEquals(emptyList<String>(), engine.names(f))
    }

    @Test
    fun rulesTakePeopleInAndAllThatAreSetMustHold() {
        val engine = world()
        val telegram = engine.createFolder("Telegram", "", FolderRules(networks = listOf("telegram")))
        assertEquals("Dee's only chat is archived: no row", listOf("Anna", "Cy", "Team"), engine.names(telegram))
        val groups = engine.createFolder("Groups", "", FolderRules(groupsOnly = true))
        assertEquals(listOf("Team"), engine.names(groups))
        assertEquals(1, engine.folder(groups).unread)
        val unread = engine.createFolder("Unread", "", FolderRules(unreadOnly = true, networks = listOf("telegram", "whatsapp1")))
        assertEquals(listOf("Anna", "Cy", "Team", "Bob"), engine.names(unread))
        val requests = engine.createFolder("Requests", "", FolderRules(requests = true))
        assertEquals(listOf("Eve"), engine.names(requests))
        assertEquals("a request is not counted", 0, engine.folder(requests).unread.toLong())
        val flagOnly = engine.createFolder("Flag", "", FolderRules(excludeMuted = true))
        assertEquals("the flag alone takes nobody in", emptyList<String>(), engine.names(flagOnly))
    }

    @Test
    fun excludeMutedLeavesOutThoseAddedByHandToo() {
        val engine = world()
        val f = engine.createFolder("Quiet", "", FolderRules(networks = listOf("telegram", "whatsapp1"), excludeMuted = true))
        engine.addToFolder(f, engine.person("whatsapp1", "w1"))
        assertEquals(listOf("Anna", "Cy", "Team"), engine.names(f))
    }

    @Test
    fun leavingARuleFolderKeepsThePersonOutUntilTheyAreAddedAgain() {
        val engine = world()
        val f = engine.createFolder("Telegram", "", FolderRules(networks = listOf("telegram")))
        val cy = engine.person("telegram", "t2")
        engine.removeFromFolder(f, cy)
        assertEquals(listOf("Anna", "Team"), engine.names(f))
        engine.addToFolder(f, cy)
        assertEquals(listOf("Anna", "Cy", "Team"), engine.names(f))
    }

    @Test
    fun aPersonOfTwoChatsIsOneRowAndCountsOnce() {
        val engine = world()
        val f = engine.createFolder("Two", "", FolderRules())
        val anna = engine.person("telegram", "t1")
        engine.addToFolder(f, anna)
        engine.networkChanged("whatsapp1", JSONArray(listOf(chat("whatsapp1", "w3", "Ania", 90, unread = true).toMemberJSON())).toString())
        engine.linkChats("telegram", "t1", "whatsapp1", "w3")
        assertEquals(1, engine.folder(f).people)
        assertEquals(1, engine.folder(f).unread)
        assertEquals(listOf(2), parsePeopleRows(engine.folderPeople(f)).map { it.members.size })
    }

    @Test
    fun peopleMergedKeepTheFoldersOfBoth() {
        val engine = world()
        val f = engine.createFolder("A", "", FolderRules())
        val g = engine.createFolder("B", "", FolderRules())
        engine.addToFolder(f, engine.person("telegram", "t1"))
        engine.addToFolder(g, engine.person("whatsapp1", "w1"))
        engine.linkChats("telegram", "t1", "whatsapp1", "w1")
        assertEquals(listOf("Anna"), engine.names(f))
        assertEquals(listOf("Anna"), engine.names(g))
        assertEquals(engine.person("telegram", "t1"), engine.person("whatsapp1", "w1"))
    }

    @Test
    fun everyChangeTellsTheAppToRedraw() {
        val engine = world()
        fun redraws() = events.count { org.json.JSONObject(it).getString("type") == "organise" }
        var seen = redraws()
        val f = engine.createFolder("A", "", FolderRules())
        assertTrue("create", redraws() > seen)
        seen = redraws()
        engine.addToFolder(f, engine.person("telegram", "t1"))
        assertTrue("add", redraws() > seen)
        seen = redraws()
        engine.moveFolder(f, up = true)
        assertTrue("move", redraws() > seen)
        seen = redraws()
        assertFalse(runCatching { engine.deleteFolder(f + 1) }.isSuccess)
        assertEquals("a refused call changes nothing", seen.toLong(), redraws().toLong())
    }
}

class FakeFolderContractTest : FolderContract() {
    override fun open(listener: (String) -> Unit): EngineApi = FakeEngineApi().also { it.listener = listener }
}

class RealFolderContractTest : FolderContract() {
    private val dir = File(context.cacheDir, "folder-contract-" + System.nanoTime())

    override fun open(listener: (String) -> Unit): EngineApi = openRealEngine(dir.apply { deleteRecursively() }, ByteArray(32) { it.toByte() }, ByteArray(32) { it.toByte() }, listener)

    @After fun clean() {
        dir.deleteRecursively()
    }
}
