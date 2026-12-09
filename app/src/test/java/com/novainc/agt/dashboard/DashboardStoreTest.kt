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
    fun sessionCarriesItsCsrfHashAndOldRecordsReadWithoutOne() {
        val hash = PasswordChain.hashToken("token-one")
        val csrfHash = PasswordChain.hashToken("csrf-one")
        store.addSession(
            hash, createdAt = 1_000L, expiresAt = 61_000L,
            csrfHash = csrfHash
        )
        val found = store.findSession(hash, nowMs = 30_000L)
        assertTrue(found != null)
        assertEquals(csrfHash, found!!.csrfHash)
        // A reload of the store still holds the hash.
        assertEquals(
            csrfHash,
            DashboardStore(file).findSession(hash, 30_000L)!!.csrfHash
        )
        // A session issued without one (every record written
        // before the field existed) reads back with the
        // empty hash, which the server treats as no token
        // can match.
        val legacy = PasswordChain.hashToken("token-legacy")
        store.addSession(legacy, createdAt = 1_000L, expiresAt = 61_000L)
        assertEquals(
            "",
            store.findSession(legacy, nowMs = 30_000L)!!.csrfHash
        )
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

    // ---- the sections build's store additions ----

    @Test
    fun updateRunRoundTripsThroughTheFile() {
        assertNull(store.updateRun())
        val items = listOf(
            com.novainc.agt.installs.UpdateItemResult(
                "addon", "playwright",
                com.novainc.agt.installs.UpdateAll.UPDATED,
                detail = "0.1.12 to 0.1.13"
            ),
            com.novainc.agt.installs.UpdateItemResult(
                "runtime", "python",
                com.novainc.agt.installs.UpdateAll.CURRENT
            )
        )
        store.setUpdateRun(1_000L, 2_000L, items)
        val reloaded = DashboardStore(file).updateRun()
        assertTrue(reloaded != null)
        assertEquals(1_000L, reloaded!!.startedAt)
        assertEquals(2_000L, reloaded.finishedAt)
        assertEquals(items, reloaded.items)
        // A second run replaces the first whole.
        store.setUpdateRun(3_000L, 4_000L, emptyList())
        val replaced = DashboardStore(file).updateRun()
        assertEquals(3_000L, replaced!!.startedAt)
        assertTrue(replaced.items.isEmpty())
    }

    @Test
    fun liveSessionsPrunesTheDeadAndKeepsTheLiving() {
        store.addSession("dead", createdAt = 100L, expiresAt = 500L)
        store.addSession("live", createdAt = 200L, expiresAt = 5_000L)
        val live = store.liveSessions(nowMs = 1_000L)
        assertEquals(listOf("live"), live.map { it.tokenHash })
        // The prune persisted.
        val stored = DashboardSettingsAccess.storedSessions(store.load())
        assertEquals(listOf("live"), stored.map { it.tokenHash })
    }

    @Test
    fun appearanceChoicesRoundTripAndRefuseUnknownNames() {
        // Themes: the two new names land like the first two,
        // an unknown name is refused and the choice stands.
        assertEquals(DashboardSettingsAccess.THEME_DARK, store.theme())
        assertTrue(store.setTheme(DashboardSettingsAccess.THEME_OLED))
        assertEquals(
            DashboardSettingsAccess.THEME_OLED,
            DashboardStore(file).theme()
        )
        assertTrue(store.setTheme(DashboardSettingsAccess.THEME_MIDNIGHT))
        assertFalse(store.setTheme("plaid"))
        assertEquals(
            DashboardSettingsAccess.THEME_MIDNIGHT,
            DashboardStore(file).theme()
        )
        // Layout: sidebar by default, topbar when chosen,
        // unknown refused.
        assertEquals(DashboardSettingsAccess.LAYOUT_SIDEBAR, store.layout())
        assertTrue(store.setLayout(DashboardSettingsAccess.LAYOUT_TOPBAR))
        assertEquals(
            DashboardSettingsAccess.LAYOUT_TOPBAR,
            DashboardStore(file).layout()
        )
        assertFalse(store.setLayout("spiral"))
        // Widgets: null until a choice is saved; a saved
        // choice reads back in render order with unknown
        // keys dropped, and an empty choice is a real one.
        assertNull(store.overviewWidgets())
        store.setOverviewWidgets(listOf("storage", "cpu", "bogus"))
        assertEquals(
            listOf("cpu", "storage"), DashboardStore(file).overviewWidgets()
        )
        store.setOverviewWidgets(emptyList())
        assertEquals(
            emptyList<String>(), DashboardStore(file).overviewWidgets()
        )
    }

    // ---- the first run setup code ----

    @Test
    fun setupCodeIsGeneratedOnceAndReadsBackTheSame() {
        // The pure read never generates: nothing is held
        // until the display read mints the code.
        assertNull(store.storedSetupCode())
        val code = store.setupCode()
        assertTrue(code != null)
        assertEquals(DashboardSetupCode.LENGTH, code!!.length)
        assertTrue(code.all { it in DashboardSetupCode.ALPHABET })
        // The same code on every later read, and across a
        // reload of the store over the same file: the code
        // is generated once and persisted, never re drawn.
        assertEquals(code, store.setupCode())
        assertEquals(code, DashboardStore(file).setupCode())
        assertEquals(code, store.storedSetupCode())
    }

    @Test
    fun setupCodeAlphabetCarriesNoConfusableCharacters() {
        val alphabet = DashboardSetupCode.ALPHABET
        assertEquals(8, DashboardSetupCode.LENGTH)
        // Every character distinct, so the draw is uniform
        // over the whole alphabet.
        assertEquals(alphabet.length, alphabet.toSet().size)
        for (bad in listOf('0', 'O', '1', 'I', 'l')) {
            assertFalse("alphabet must not carry $bad", alphabet.contains(bad))
        }
        // Many draws stay inside the alphabet and the shape.
        repeat(200) {
            val code = DashboardSetupCode.generate(java.security.SecureRandom())
            assertEquals(DashboardSetupCode.LENGTH, code.length)
            assertTrue(code.all { it in alphabet })
        }
    }

    @Test
    fun settingAPasswordWipesTheSetupCodeInTheSameWrite() {
        val code = store.setupCode()
        assertTrue(code != null)
        // The job path's own entry point: the wipe rides it,
        // so a password set by any path ends the setup state.
        store.setPassword(password)
        assertNull(store.storedSetupCode())
        assertNull(store.setupCode())
        // The code is gone from the file itself, not just
        // masked by the reads, and a fresh store agrees.
        assertFalse(file.readText().contains(code!!))
        assertNull(DashboardStore(file).storedSetupCode())
    }

    @Test
    fun setupCodeReadsNullWhenAPasswordWasSetFirst() {
        store.setPassword(password)
        assertNull(store.setupCode())
        assertNull(store.storedSetupCode())
        // No code was ever minted into the settings record.
        assertNull(store.load().setupCode)
    }

    @Test
    fun removeOtherSessionsKeepsOnlyTheNamedOne() {
        store.addSession("keep", createdAt = 100L, expiresAt = 5_000L)
        store.addSession("other-a", createdAt = 200L, expiresAt = 5_000L)
        store.addSession("other-b", createdAt = 300L, expiresAt = 5_000L)
        store.addSession("dead", createdAt = 50L, expiresAt = 500L)
        val removed = store.removeOtherSessions("keep", nowMs = 1_000L)
        assertEquals(setOf("other-a", "other-b"), removed.toSet())
        val stored = DashboardSettingsAccess.storedSessions(store.load())
        assertEquals(listOf("keep"), stored.map { it.tokenHash })
    }
}
