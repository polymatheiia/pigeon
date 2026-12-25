package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import org.junit.Rule
import org.junit.Test

/** Under the name, a thread says whether the network can read it. */
class EncryptedMarkTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi()
    private val other = FakeSource()

    private fun open(id: String, name: String) =
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", id), name))

    private fun linked(messenger: Boolean, second: Boolean) {
        fake.addChat("c1", "Anna", encrypted = messenger)
        fake.add("c1", "m1", "see you at six?", 2000)
        other.addChat("f1", "Anna", encrypted = second)
        other.addStored("f1", "f-m1", "running late", 3000)
        useFake(fake, other)
        fake.linkChat("fake", "f1", false)
        fake.personOf("messenger", "c1")
        fake.linkChats("messenger", "c1", "fake", "f1")
    }

    private fun openPerson(): ActivityScenario<ThreadActivity> {
        fake.networkChanged("fake", "[${other.chats().single().toMemberJSON()}]")
        return ActivityScenario.launch(ThreadActivity.personIntent(context, parsePeopleRows(fake.people()).single()))
    }

    @Test
    fun anEncryptedChatSaysSo() {
        fake.addChat("c1", "Anna", encrypted = true)
        useFake(fake)
        open("c1", "Anna").use { shows("End-to-end encrypted") }
    }

    @Test
    fun aPlainChatAndAPlainGroupSaySo() {
        fake.addChat("c1", "Anna")
        fake.addChat("g1", "Hikers", isGroup = true)
        useFake(fake)
        open("c1", "Anna").use { shows("Not end-to-end encrypted") }
        open("g1", "Hikers").use { shows("Not end-to-end encrypted") }
    }

    /** What is not known is not said to be plain. */
    @Test
    fun aChatNotKnownToBeEncryptedSaysNothing() {
        val matrix = FakeMatrix()
        try {
            useFake(fake)
            MatrixAccounts.useForTests { _, _, _ -> matrix }
            matrix.roomsNow.add(matrixRoom("!a", "Bea").copy(encrypted = false, encryptionUnknown = true))
            val session = MatrixAccounts.session(context, "matrix")
            session.finish(session.begin("http://server"))
            Engine.addAccount(context, "matrix")
            ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("matrix", "!a"), "Bea")).use { screen ->
                shows("via Matrix")
                screen.onActivity {
                    org.junit.Assert.assertEquals(android.view.View.GONE, it.findViewById<android.view.View>(R.id.secrecy).visibility)
                }
            }
        } finally {
            runCatching { Engine.logOut(context, "matrix") }
            Engine.reset()
            MatrixAccounts.useForTests(null)
        }
    }

    @Test
    fun aPersonOnTwoNetworksNamesTheEncryptedOne() {
        linked(messenger = false, second = true)
        openPerson().use { shows("Only Fake is end-to-end encrypted") }
    }

    @Test
    fun aPersonWhoseChatsAreAllEncryptedSaysSoOnce() {
        linked(messenger = true, second = true)
        openPerson().use { shows("End-to-end encrypted") }
    }

    /** Messenger keeps a plain and an encrypted chat with the same person. */
    @Test
    fun twoKindsOnOneNetworkArePartlyEncrypted() {
        fake.addChat("c3", "Anna", encrypted = true)
        fake.add("c3", "m3", "psst", 1000)
        linked(messenger = false, second = false)
        fake.personOf("messenger", "c3")
        fake.linkChats("messenger", "c1", "messenger", "c3")
        openPerson().use { shows("Only partly end-to-end encrypted") }
    }
}
