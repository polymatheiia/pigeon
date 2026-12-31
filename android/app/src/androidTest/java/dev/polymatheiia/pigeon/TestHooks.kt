package dev.polymatheiia.pigeon

/**
 * The hooks the production code offers to tests (folder factory, clock, alarm, picker ...), and the state that lives
 * beyond a screen. A test that sets one and does not put it back changes the next test; [resetAll] puts every one
 * back to what the process started with, and says which were not.
 */
object TestHooks {
    private class Saved {
        val folderFactory = Backup.folderFactory
        val clock = Backup.clock
        val extras = Backup.extras
        val restoreExtras = Backup.restoreExtras
        val picker = TimePick.picker
        val arm = DueWork.arm
        val disarm = DueWork.disarm
        val startLink = ThreadActivity.startLink
        val installed = CallTargets.installed
        val stallMS = Share.stallMS
        val totalBytes = Share.totalBytes
        val giveUpMs = ReceiverWork.giveUpMs
        val waitMS = Backup.waitMS
        val smsTransport = SmsSend.transport
        val smsActive = SmsSend.active
        val smsSims = SmsSend.sims
        val smsDefaultSim = SmsSend.defaultSim
        val contactsAllowed = SmsContacts.allowed
    }

    private var saved: Saved? = null

    /** Taken before the first test runs; taken at the first reset if nothing did. */
    @Synchronized
    fun capture() {
        if (saved == null) saved = Saved()
    }

    /** Puts every hook back. Returns the names of those that were not as the process started with. */
    @Synchronized
    fun resetAll(): List<String> {
        capture()
        val s = saved!!
        val dirty = mutableListOf<String>()
        if (Backup.folderFactory !== s.folderFactory) dirty += "Backup.folderFactory"
        if (Backup.clock !== s.clock) dirty += "Backup.clock"
        if (Backup.extras !== s.extras) dirty += "Backup.extras"
        if (Backup.restoreExtras !== s.restoreExtras) dirty += "Backup.restoreExtras"
        if (TimePick.picker !== s.picker) dirty += "TimePick.picker"
        if (DueWork.arm !== s.arm) dirty += "DueWork.arm"
        if (DueWork.disarm !== s.disarm) dirty += "DueWork.disarm"
        if (ThreadActivity.startLink !== s.startLink) dirty += "ThreadActivity.startLink"
        if (CallTargets.installed !== s.installed) dirty += "CallTargets.installed"
        if (Share.stallMS != s.stallMS) dirty += "Share.stallMS"
        if (Share.totalBytes != s.totalBytes) dirty += "Share.totalBytes"
        if (ReceiverWork.giveUpMs != s.giveUpMs) dirty += "ReceiverWork.giveUpMs"
        if (Backup.waitMS != s.waitMS) dirty += "Backup.waitMS"
        Backup.waitMS = s.waitMS
        // The emulator may hold the SMS role: without this every test's inbox would have its texts.
        SmsRole.heldForTest = false
        SmsStore.failWrites = false
        SmsSend.transport = s.smsTransport
        SmsSend.active = s.smsActive
        SmsSend.sims = s.smsSims
        SmsSend.defaultSim = s.smsDefaultSim
        SmsContacts.allowed = s.contactsAllowed
        SmsContacts.forget()
        if (SignalBuild.reset()) dirty += "SignalBuild"
        Backup.folderFactory = s.folderFactory
        Backup.clock = s.clock
        Backup.extras = s.extras
        Backup.restoreExtras = s.restoreExtras
        TimePick.picker = s.picker
        DueWork.arm = s.arm
        DueWork.disarm = s.disarm
        ThreadActivity.startLink = s.startLink
        CallTargets.installed = s.installed
        Share.stallMS = s.stallMS
        Share.totalBytes = s.totalBytes
        ReceiverWork.giveUpMs = s.giveUpMs
        // Process-wide state that outlives a screen.
        BackupWork.reset()
        Drafts.reset()
        AppLock.reset()
        return dirty
    }
}

class TestHooksTest {
    @org.junit.Test
    fun everyHookIsPutBackAndTheOnesThatWereChangedAreNamed() {
        TestHooks.capture()
        TestHooks.resetAll()
        Backup.clock = { 5L }
        Backup.extras = { emptyMap() }
        DueWork.arm = { _, _ -> }
        TimePick.picker = { _, _, _ -> }
        Share.stallMS = 5
        ReceiverWork.giveUpMs = 1
        val dirty = TestHooks.resetAll()
        org.junit.Assert.assertEquals(
            setOf("Backup.clock", "Backup.extras", "DueWork.arm", "TimePick.picker", "Share.stallMS", "ReceiverWork.giveUpMs"),
            dirty.toSet(),
        )
        org.junit.Assert.assertTrue(Backup.clock() > 1_000_000L)
        org.junit.Assert.assertEquals(emptyList<String>(), TestHooks.resetAll())
    }
}
