package com.novainc.agt.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Macro record logic (deploy platform, item 31): the name,
 * icon and command discipline, the Gson tolerant stored-row
 * reads and the define transform. Pure logic, exercised
 * directly, the InstanceGroupsTest pattern.
 */
class MacrosTest {

    private fun macro(
        id: String = "m1",
        name: String = "Lights",
        icon: String? = "Bolt",
        command: String? = "echo on",
        createdBy: String? = "phoenix",
        createdAt: Long = 100L,
        updatedAt: Long? = 100L
    ) = Macro(
        id = id, name = name, icon = icon, command = command,
        createdBy = createdBy, createdAt = createdAt, updatedAt = updatedAt
    )

    // ---- the name shape --------------------------------------

    @Test fun validNamesPass() {
        assertTrue(Macros.isValidName("Lights"))
        assertTrue(Macros.isValidName("deploy-now"))
        assertTrue(Macros.isValidName("a.b_c-1"))
        assertTrue(Macros.isValidName("A"))
    }

    @Test fun badNamesFail() {
        assertFalse(Macros.isValidName(""))
        assertFalse(Macros.isValidName("has space"))
        assertFalse(Macros.isValidName("a/b"))
        assertFalse(Macros.isValidName("-leading-dash"))
        assertFalse(Macros.isValidName("x".repeat(65)))
    }

    // ---- the icon vocabulary ---------------------------------

    @Test fun knownIconsPassAndUnknownFail() {
        assertTrue(Macros.isKnownIcon("Bolt"))
        assertTrue(Macros.isKnownIcon("Play"))
        assertTrue(Macros.isKnownIcon("Server"))
        assertTrue(Macros.isKnownIcon("Squares"))
        assertFalse(Macros.isKnownIcon("Rocket"))
        assertFalse(Macros.isKnownIcon("bolt"))
        assertFalse(Macros.isKnownIcon(""))
    }

    @Test fun iconVocabularyMatchesTheSpecIconSetSize() {
        // IconKind carries 54 names; the closed vocabulary
        // here is its mirror and must not drift silently.
        assertEquals(54, Macros.KNOWN_ICONS.size)
    }

    // ---- validation, in order --------------------------------

    @Test fun validDefinitionPasses() {
        assertNull(Macros.validationError("Lights", "Bolt", "echo on"))
    }

    @Test fun badNameRefusedFirst() {
        assertEquals(
            "bad macro name",
            Macros.validationError("has space", "Rocket", "")
        )
    }

    @Test fun unknownIconRefused() {
        assertEquals(
            "unknown icon",
            Macros.validationError("Lights", "Rocket", "echo on")
        )
    }

    @Test fun emptyCommandRefused() {
        assertEquals(
            "command missing",
            Macros.validationError("Lights", "Bolt", "")
        )
        assertEquals(
            "command missing",
            Macros.validationError("Lights", "Bolt", "   ")
        )
    }

    @Test fun overlongCommandRefused() {
        val tooLong = "x".repeat(Macros.MAX_COMMAND_LENGTH + 1)
        assertEquals(
            "command too long",
            Macros.validationError("Lights", "Bolt", tooLong)
        )
        val atCap = "x".repeat(Macros.MAX_COMMAND_LENGTH)
        assertNull(Macros.validationError("Lights", "Bolt", atCap))
    }

    // ---- the tolerant stored-row reads ------------------------

    @Test fun storedReadsSupplyHonestDefaults() {
        val bare = macro(icon = null, command = null, createdBy = null, updatedAt = null)
        assertEquals(Macros.DEFAULT_ICON, Macros.storedIcon(bare))
        assertEquals("", Macros.storedCommand(bare))
        assertEquals("", Macros.storedCreatedBy(bare))
        assertEquals(0L, Macros.storedUpdatedAt(bare))
    }

    @Test fun storedIconFallsBackOnAnUnknownStoredName() {
        assertEquals(
            Macros.DEFAULT_ICON,
            Macros.storedIcon(macro(icon = "Rocket"))
        )
        assertEquals("Bolt", Macros.storedIcon(macro(icon = "Bolt")))
    }

    @Test fun storedReadsPassThroughPresentValues() {
        val m = macro()
        assertEquals("echo on", Macros.storedCommand(m))
        assertEquals("phoenix", Macros.storedCreatedBy(m))
        assertEquals(100L, Macros.storedUpdatedAt(m))
    }

    // ---- the define transform ---------------------------------

    @Test fun redefinedKeepsIdentityAndMovesTheStamp() {
        val before = macro()
        val after = Macros.redefined(before, "Flame", "echo off", now = 250L)
        assertEquals("m1", after.id)
        assertEquals("Lights", after.name)
        assertEquals("phoenix", Macros.storedCreatedBy(after))
        assertEquals(100L, after.createdAt)
        assertEquals("Flame", Macros.storedIcon(after))
        assertEquals("echo off", Macros.storedCommand(after))
        assertEquals(250L, Macros.storedUpdatedAt(after))
    }
}
