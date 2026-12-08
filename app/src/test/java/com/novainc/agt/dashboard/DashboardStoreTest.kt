package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The dashboard settings record: its Gson tolerance, its
 * locked-by-default state, the password record's round trip
 * (with the raw password provably absent from the file),
 * the theme choice and the session lifecycle.
 */
class DashboardStoreTest {

    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var store: DashboardStore

    private val password = listOf("store", "test", "phrase", "7").joinToString("-")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("dashboard-store-test").toFile()
        file = File(dir, "dashboard.json")
        store = DashboardStore(file)
    }

    @Test
    fun freshStoreIsLockedDarkAndSessionless() {
        assertNull(store.passwordRecord())
        assertEquals(DashboardSettingsAccess.THEME_DARK, store.theme())
        assertNull(store.findSession("anything", 1_000L))
    }

    @Test
    fun passwordSetThroughTheChainRoundTripsAndKeepsTheRawOutOfTheFile() {
        store.setPassword(password)
        val record = store.passwordRecord()
        assertTrue(record != null)
        assertTrue(PasswordChain.verify(password, record!!))
        // A fresh store over the same file sees the record.
        val reloaded = DashboardStore(file)
        assertEquals(record, reloaded.passwordRecord())
        // The file itself holds only chain output: the raw
        // password appears nowhere in it.
        assertFalse(file.readText().contains(password))
    }

    @Test
    fun corruptFileReadsAsFreshAndLocked() {
        file.writeText("{ this is not json")
        val damaged = DashboardStore(file)
        assertNull(damaged.passwordRecord())
        assertEquals(DashboardSettingsAccess.THEME_DARK, damaged.theme())
    }

    @Test
    fun olderFileWithoutNewFieldsReadsWithDefaults() {
        // A settings file from before the sessions field (and
        // with no theme) parses through the nullable fields.
        file.writeText("""{"theme":"light"}""")
        val loaded = DashboardStore(file)
        assertEquals(DashboardSettingsAccess.THEME_LIGHT, loaded.theme())
        assertNull(loaded.passwordRecord())
        assertNull(loaded.findSession("anything", 1_000L))
    }

    @Test
    fun themeChoiceValidatesAndPersists() {
        assertTrue(store.setTheme(DashboardSettingsAccess.THEME_LIGHT))
        assertEquals(DashboardSettingsAccess.THEME_LIGHT, store.theme())
        assertEquals(
            DashboardSettingsAccess.THEME_LIGHT,
            DashboardStore(file).theme()
        )
        assertFalse(store.setTheme("neon"))
        assertEquals(DashboardSettingsAccess.THEME_LIGHT, store.theme())
        assertTrue(store.setTheme(DashboardSettingsAccess.THEME_DARK))
        assertEquals(DashboardSettingsAccess.THEME_DARK, store.theme())
    }

    @Test
    fun sessionLifecycleIssueFindExpireSignOut() {
        val hash = PasswordChain.hashToken("token-one")
        store.addSession(hash, createdAt = 1_000L, expiresAt = 61_000L)
        val found = store.findSession(hash, nowMs = 30_000L)
        assertTrue(found != null)
        assertEquals(61_000L, found!!.expiresAt)
        // A reload of the store still holds the session.
        assertTrue(DashboardStore(file).findSession(hash, 30_000L) != null)
        // At the expiry the session is dead, and the read
        // prunes it from the file.
        assertNull(store.findSession(hash, nowMs = 61_000L))
        assertTrue(
            DashboardSettingsAccess.storedSessions(store.load()).isEmpty()
        )
        // Sign out removes a live session exactly once.
        store.addSession(hash, createdAt = 1_000L, expiresAt = 61_000L)
        assertTrue(store.removeSession(hash))
        assertNull(store.findSession(hash, nowMs = 30_000L))
        assertFalse(store.removeSession(hash))
    }

    @Test
    fun addingASessionPrunesExpiredOnes() {
        val dead = PasswordChain.hashToken("token-dead")
        val live = PasswordChain.hashToken("token-live")
        store.addSession(dead, createdAt = 100L, expiresAt = 200L)
        store.addSession(live, createdAt = 1_000L, expiresAt = 61_000L)
        val sessions = DashboardSettingsAccess.storedSessions(store.load())
        assertEquals(listOf(live), sessions.map { it.tokenHash })
    }
}
