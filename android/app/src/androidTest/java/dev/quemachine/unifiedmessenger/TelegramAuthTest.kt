package dev.quemachine.unifiedmessenger

import android.util.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class TelegramAuthTest {
    private val dir = File(context.cacheDir, "telegram-auth-test")
    private val key = ByteArray(32) { (it * 7 + 1).toByte() }
    private val events = CopyOnWriteArrayList<String>()
    private val opened = mutableListOf<TelegramSession>()
    private val fakes = mutableListOf<FakeTd>()

    @Before
    fun clean() {
        dir.deleteRecursively()
    }

    @After
    fun close() {
        opened.forEach { it.close() }
        fakes.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun fake(script: FakeTd.() -> Unit = { scriptLogin() }): FakeTd = FakeTd(script).also { fakes += it }

    private fun session(td: FakeTd): TelegramSession =
        TelegramSession(dir, key, { td }, 12345, "hash-abc", { events += it }).also { opened += it }

    private fun TelegramSession.states(): MutableList<TgAuth> {
        val seen = CopyOnWriteArrayList<TgAuth>()
        listen { if (it.auth != TgAuth.STARTING) seen += it.auth }
        return seen
    }

    private fun phones(td: FakeTd) = td.requests("setAuthenticationPhoneNumber")

    private fun TelegramSession.reach(auth: TgAuth) = eventually { assertEquals(auth, this.auth.auth) }

    /** Starts [td] and logs in with the scripted code, up to READY. */
    private fun TelegramSession.login(td: FakeTd, code: String = "12345") {
        td.beginAuth()
        reach(TgAuth.PHONE)
        submitPhone("+48123456789")
        reach(TgAuth.CODE)
        submitCode(code)
        reach(TgAuth.READY)
    }

    @Test
    fun parametersSetOnceWithKeyAndNoSecretChats() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        // Told again later: still once.
        td.beginAuth()
        td.update(FakeTd.authState("authorizationStateWaitPhoneNumber"))
        eventually { assertEquals(1, td.requests("setTdlibParameters").size) }
        Thread.sleep(300)
        val all = td.requests("setTdlibParameters")
        assertEquals(1, all.size)
        val p = all[0]
        assertFalse(p.getBoolean("use_test_dc"))
        assertEquals(File(dir, "db").path, p.getString("database_directory"))
        assertEquals(File(dir, "files").path, p.getString("files_directory"))
        assertArrayEquals(key, Base64.decode(p.getString("database_encryption_key"), Base64.NO_WRAP))
        assertFalse(p.getString("database_encryption_key").contains("\n"))
        assertTrue(p.getBoolean("use_file_database"))
        assertTrue(p.getBoolean("use_chat_info_database"))
        assertTrue(p.getBoolean("use_message_database"))
        assertFalse(p.getBoolean("use_secret_chats"))
        assertEquals(12345, p.getInt("api_id"))
        assertEquals("hash-abc", p.getString("api_hash"))
        assertEquals("en", p.getString("system_language_code"))
        assertEquals(android.os.Build.MODEL, p.getString("device_model"))
        assertEquals(BuildConfig.VERSION_NAME, p.getString("application_version"))
        assertTrue(p.getString("system_version").isNotEmpty())
    }

    @Test
    fun phoneCodeReady() {
        val td = fake { scriptLogin(codeLength = 5, userID = 777) }
        val s = session(td)
        val seen = s.states()
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("+48123456789")
        s.reach(TgAuth.CODE)
        assertEquals(5, s.auth.codeLength)
        s.submitCode("12345")
        s.reach(TgAuth.READY)
        assertEquals(listOf(TgAuth.PHONE, TgAuth.CODE, TgAuth.READY), seen.toList())
        eventually { assertEquals(777L, s.myID) }
        assertEquals("", s.stoppedReason())
        assertEquals("", s.auth.error)
    }

    @Test
    fun codeLengthIsReadFromTheCodeInfo() {
        val td = fake { scriptLogin(codeLength = 6) }
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("123456789")
        s.reach(TgAuth.CODE)
        assertEquals(6, s.auth.codeLength)
    }

    @Test
    fun codeLengthIsZeroWhenTheTypeHasNone() {
        val td = fake {
            scriptLogin()
            on("setAuthenticationPhoneNumber") {
                update(FakeTd.authState("authorizationStateWaitCode", "code_info" to obj("authenticationCodeInfo", "type" to obj("authenticationCodeTypeFlashCall", "pattern" to "+48*"))))
                FakeTd.ok()
            }
        }
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("123456789")
        s.reach(TgAuth.CODE)
        assertEquals(0, s.auth.codeLength)
    }

    @Test
    fun twoStepPassword() {
        val td = fake { scriptLogin(password = "hunter2-secret") }
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("+48123456789")
        s.reach(TgAuth.CODE)
        s.submitCode("12345")
        s.reach(TgAuth.PASSWORD)
        assertEquals("your pet", s.auth.hint)

        s.submitPassword("wrong-pass-xyz")
        eventually { assertTrue(s.auth.error.isNotEmpty()) }
        assertEquals(TgAuth.PASSWORD, s.auth.auth)
        assertEquals("your pet", s.auth.hint)
        assertFalse(s.auth.error.contains("wrong-pass-xyz"))

        s.submitPassword("hunter2-secret")
        s.reach(TgAuth.READY)
        assertEquals("", s.auth.error)
        eventually { assertEquals(42L, s.myID) }
    }

    @Test
    fun phoneIsCleaned() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("abc")
        eventually { assertEquals("Enter the number with the country code", s.auth.error) }
        assertEquals(TgAuth.PHONE, s.auth.auth)
        s.submitPhone("")
        s.submitPhone("   ")
        s.submitPhone("+")
        s.submitPhone("4812-ab")
        s.submitPhone("48+123")
        Thread.sleep(300)
        assertEquals(0, phones(td).size)

        s.submitPhone(" +48 (123) 456-789. ")
        eventually { assertEquals(1, phones(td).size) }
        val sent = phones(td)[0]
        assertEquals("+48123456789", sent.getString("phone_number"))
        val settings = sent.getJSONObject("settings")
        assertEquals("phoneNumberAuthenticationSettings", settings.getString("@type"))
        for (flag in listOf("allow_flash_call", "allow_missed_call", "is_current_phone_number", "has_unknown_phone_number", "allow_sms_retriever_api")) {
            assertFalse(flag, settings.optBoolean(flag, false))
        }
        assertFalse(settings.has("firebase_authentication_settings"))
        s.reach(TgAuth.CODE)
        assertEquals("", s.auth.error)
    }

    @Test
    fun aNumberWithoutPlusIsSentAsDigits() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("48 123.456.789")
        eventually { assertEquals("48123456789", phones(td).single().getString("phone_number")) }
    }

    @Test
    fun floodWaitIsShownNotRetried() {
        val td = fake {
            scriptLogin()
            on("setAuthenticationPhoneNumber") { FakeTd.error(420, "FLOOD_WAIT_30") }
        }
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("+48123456789")
        eventually { assertTrue(s.auth.error.contains("retry after 30 s")) }
        assertEquals(TgAuth.PHONE, s.auth.auth)
        Thread.sleep(1000)
        assertEquals(1, phones(td).size)
        assertFalse(s.auth.error.contains("48123456789"))
    }

    @Test
    fun tooManyRequestsTextIsShownToo() {
        val td = fake {
            scriptLogin()
            on("setAuthenticationPhoneNumber") { FakeTd.error(429, "Too Many Requests: retry after 45") }
        }
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("+48123456789")
        eventually { assertTrue(s.auth.error.contains("retry after 45 s")) }
        Thread.sleep(500)
        assertEquals(1, phones(td).size)
    }

    @Test
    fun wrongCodeStaysOnCode() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone("+48123456789")
        s.reach(TgAuth.CODE)
        s.submitCode("00000")
        eventually { assertTrue(s.auth.error.isNotEmpty()) }
        assertEquals(TgAuth.CODE, s.auth.auth)
        assertEquals(5, s.auth.codeLength)
        assertFalse(s.auth.error.contains("00000"))
        Thread.sleep(300)
        assertEquals(1, td.requests("checkAuthenticationCode").size)
        assertEquals(1, phones(td).size)

        s.submitCode("12345")
        s.reach(TgAuth.READY)
        assertEquals("", s.auth.error)
    }

    @Test
    fun unsupportedStatesAreSaid() {
        for (type in listOf(
            "authorizationStateWaitEmailAddress",
            "authorizationStateWaitEmailCode",
            "authorizationStateWaitRegistration",
            "authorizationStateWaitPremiumPurchase",
            "authorizationStateWaitOtherDeviceConfirmation",
        )) {
            val td = fake()
            val s = session(td)
            td.beginAuth()
            s.reach(TgAuth.PHONE)
            td.update(FakeTd.authState(type))
            s.reach(TgAuth.UNSUPPORTED)
            assertEquals(type, "Sign up or confirm in the official Telegram app first", s.auth.hint)
        }
    }

    @Test
    fun revokedSessionEnds() {
        val td = fake()
        val s = session(td)
        val seen = s.states()
        s.login(td)
        assertEquals(1, phones(td).size)

        td.update(FakeTd.authState("authorizationStateLoggingOut"))
        // TDLib going on to ask for a phone number again must not bring the login back.
        td.update(FakeTd.authState("authorizationStateWaitPhoneNumber"))
        td.update(FakeTd.authState("authorizationStateClosing"))
        td.update(FakeTd.authState("authorizationStateClosed"))
        eventually { assertTrue(s.isClosed) }
        assertEquals(TgAuth.ENDED, s.auth.auth)
        assertEquals("Telegram ended the session", s.auth.endedReason)
        assertEquals("Telegram ended the session", s.stoppedReason())
        assertEquals("Telegram ended the session", File(dir, "ended").readText().trim())
        assertEquals(listOf(TgAuth.PHONE, TgAuth.CODE, TgAuth.READY, TgAuth.ENDED), seen.toList())
        assertEquals(1, phones(td).size)
        // Nothing starts a login again by itself, not even when asked while ended.
        s.submitPhone("+48123456789")
        Thread.sleep(300)
        assertEquals(1, phones(td).size)
        assertEquals(TgAuth.ENDED, s.auth.auth)
        assertTrue(td.requests("logOut").isEmpty())
    }

    @Test
    fun closedWithoutAskingEndsToo() {
        val td = fake()
        val s = session(td)
        s.login(td)
        td.update(FakeTd.authState("authorizationStateClosing"))
        td.update(FakeTd.authState("authorizationStateClosed"))
        eventually { assertEquals(TgAuth.ENDED, s.auth.auth) }
        assertTrue(s.stoppedReason().isNotEmpty())
        assertTrue(File(dir, "ended").exists())
        eventually { assertTrue(s.isClosed) }
    }

    @Test
    fun closingBeforeAnyLoginLeavesNoMarker() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        td.update(FakeTd.authState("authorizationStateClosing"))
        td.update(FakeTd.authState("authorizationStateClosed"))
        eventually { assertTrue(s.isClosed) }
        assertFalse(File(dir, "ended").exists())
        assertEquals("", s.stoppedReason())
    }

    @Test
    fun ownLogoutLeavesNoMarker() {
        val td = fake {
            scriptLogin()
            on("logOut") {
                update(FakeTd.authState("authorizationStateLoggingOut"))
                update(FakeTd.authState("authorizationStateClosing"))
                update(FakeTd.authState("authorizationStateClosed"))
                FakeTd.ok()
            }
        }
        val s = session(td)
        s.login(td)
        // A marker left from before is gone once the owner logs out.
        File(dir, "ended").writeText("Telegram ended the session")
        assertTrue(s.stoppedReason().isNotEmpty())
        s.logOut()
        eventually { assertTrue(s.isClosed) }
        assertEquals(1, td.requests("logOut").size)
        assertFalse(File(dir, "ended").exists())
        assertEquals("", s.stoppedReason())
        assertEquals("", s.auth.endedReason)
        assertEquals(1, phones(td).size)
        assertTrue(events.none { it.contains("\"ended\"") })
    }

    @Test
    fun markerSurvivesRestart() {
        val first = fake()
        val s = session(first)
        s.login(first)
        first.update(FakeTd.authState("authorizationStateLoggingOut"))
        first.update(FakeTd.authState("authorizationStateClosed"))
        eventually { assertTrue(s.isClosed) }

        val second = fake()
        val again = session(second)
        assertEquals("Telegram ended the session", again.stoppedReason())
        second.beginAuth()
        again.reach(TgAuth.PHONE)
        // The owner may log in again, but the reason stays until then, and nothing is sent by itself.
        assertEquals("Telegram ended the session", again.stoppedReason())
        assertEquals(0, phones(second).size)

        again.submitPhone("+48123456789")
        again.reach(TgAuth.CODE)
        assertEquals("Telegram ended the session", again.stoppedReason())
        again.submitCode("12345")
        again.reach(TgAuth.READY)
        assertEquals("", again.stoppedReason())
        assertFalse(File(dir, "ended").exists())
        assertEquals(listOf("ended", "ready"), events.map { JSONObject(it).getString("status") })
    }

    @Test
    fun stateEventsHaveTheSourceShape() {
        val td = fake()
        val s = session(td)
        s.login(td)
        td.update(FakeTd.authState("authorizationStateLoggingOut"))
        td.update(FakeTd.authState("authorizationStateClosed"))
        eventually { assertEquals(1, events.size) }
        val e = JSONObject(events[0])
        assertEquals("state", e.getString("type"))
        assertEquals("telegram", e.getString("network"))
        assertEquals("", e.getString("chatID"))
        assertEquals("", e.getString("messageID"))
        assertFalse(e.getBoolean("notify"))
        assertEquals("ended", e.getString("status"))
    }

    @Test
    fun autoDownloadIsOff() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        eventually { assertEquals(4, td.requests("setAutoDownloadSettings").size) }
        val sent = td.requests("setAutoDownloadSettings")
        assertEquals(
            setOf("networkTypeMobile", "networkTypeMobileRoaming", "networkTypeWiFi", "networkTypeOther"),
            sent.map { it.getJSONObject("type").getString("@type") }.toSet(),
        )
        for (request in sent) {
            val settings = request.getJSONObject("settings")
            assertEquals("autoDownloadSettings", settings.getString("@type"))
            assertFalse(settings.getBoolean("is_auto_download_enabled"))
            assertEquals(0, settings.getLong("max_photo_file_size"))
            assertEquals(0, settings.getLong("max_video_file_size"))
            assertEquals(0, settings.getLong("max_other_file_size"))
            assertEquals(0, settings.getInt("video_upload_bitrate"))
            for (flag in listOf("preload_large_videos", "preload_next_audio", "preload_stories", "use_less_data_for_calls")) {
                assertFalse(flag, settings.getBoolean(flag))
            }
        }
        val online = td.requests("setOption").single()
        assertEquals("online", online.getString("name"))
        assertEquals("optionValueBoolean", online.getJSONObject("value").getString("@type"))
        assertFalse(online.getJSONObject("value").getBoolean("value"))
        assertEquals(0, td.requests("setLogVerbosityLevel").single().getInt("new_verbosity_level"))
    }

    @Test
    fun setupWaitsForTheParametersToBeAccepted() {
        val td = fake {
            scriptLogin()
            on("setTdlibParameters") { FakeTd.error(400, "Wrong key") }
        }
        val s = session(td)
        td.beginAuth()
        eventually { assertTrue(s.auth.error.isNotEmpty()) }
        assertEquals(TgAuth.STARTING, s.auth.auth)
        Thread.sleep(300)
        assertTrue(td.requests("setOption").isEmpty())
        assertTrue(td.requests("setAutoDownloadSettings").isEmpty())
    }

    @Test
    fun nothingSecretInEvents() {
        val phone = "+48555019283"
        val code = "73914"
        val password = "pa55-w0rd-zq"
        val td = fake { scriptLogin(code = "00000", password = password) }
        val s = session(td)
        val fields = CopyOnWriteArrayList<TgAuthState>()
        s.listen { fields += it }
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        s.submitPhone(phone)
        s.reach(TgAuth.CODE)
        s.submitCode(code)
        eventually { assertTrue(s.auth.error.isNotEmpty()) }
        s.submitCode("00000")
        s.reach(TgAuth.PASSWORD)
        s.submitPassword("not-the-one")
        eventually { assertTrue(s.auth.error.isNotEmpty()) }
        s.submitPassword(password)
        s.reach(TgAuth.READY)
        td.update(FakeTd.authState("authorizationStateLoggingOut"))
        td.update(FakeTd.authState("authorizationStateClosed"))
        eventually { assertTrue(s.isClosed) }

        assertTrue(events.isNotEmpty())
        val secrets = listOf(phone, phone.drop(1), code, password, "not-the-one")
        val texts = events.toList() + fields.flatMap { listOf(it.hint, it.error, it.endedReason) } + s.auth.toString()
        for (secret in secrets) for (text in texts) assertFalse("$secret in $text", text.contains(secret))
        assertTrue(File(dir, "ended").readText().let { text -> secrets.none { text.contains(it) } })
    }

    @Test
    fun closeIsCleanAndRepeatable() {
        val td = fake()
        val s = session(td)
        td.beginAuth()
        s.reach(TgAuth.PHONE)
        assertFalse(s.isClosed)
        s.close()
        s.close()
        assertTrue(s.isClosed)
        // The owner's own close is not the session being ended.
        assertEquals(TgAuth.PHONE, s.auth.auth)
        assertFalse(File(dir, "ended").exists())
        s.submitPhone("+48123456789")
        assertEquals(0, phones(td).size)
    }
}
