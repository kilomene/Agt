package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1.4 and P2.4: the screen state holder. State is keyed by
 * (owner id, spec version); a key change rebuilds fields from the
 * new owner's initials and clears sensitive state, pending
 * confirmations and messages; disabling an owner clears sensitive
 * and pending immediately, and nothing resurrects them.
 */
class ScreenStateHolderTest {

    private fun prepared(ownerId: String) = ActionExecutor.PreparedAction(
        featureId = ownerId,
        specVersion = 1,
        action = FeatureAction.NavConsole,
        fingerprint = "fp",
        resolvedParams = emptyMap(),
        resolvedUrl = null,
        resolvedHost = null,
        fieldSnapshot = emptyMap(),
        confirmationText = "Open the console?"
    )

    @Test
    fun idChangeRebuildsFieldsAndClearsState() {
        val h = ScreenStateHolder()
        assertTrue(h.bind("feature-a", 1, mapOf("agent" to "init-a")))
        h.setField("agent", "typed")
        h.sensitive = "a-secret-link"
        h.pending = prepared("feature-a")
        h.message = "done"
        assertTrue(h.bind("feature-b", 1, mapOf("agent" to "init-b")))
        assertEquals(mapOf("agent" to "init-b"), h.fieldValues)
        assertNull(h.sensitive)
        assertNull(h.pending)
        assertNull(h.message)
    }

    @Test
    fun versionChangeRebuildsFieldsAndClearsState() {
        val h = ScreenStateHolder()
        assertTrue(h.bind("feature-a", 1, mapOf("agent" to "init-a")))
        h.setField("agent", "typed")
        h.sensitive = "a-secret-link"
        h.pending = prepared("feature-a")
        assertTrue(h.bind("feature-a", 2, mapOf("agent" to "init-a2")))
        assertEquals(mapOf("agent" to "init-a2"), h.fieldValues)
        assertNull(h.sensitive)
        assertNull(h.pending)
    }

    @Test
    fun disableThenReenableShowsNothingUntilNewTap() {
        val h = ScreenStateHolder()
        assertTrue(h.bind("feature-a", 1, mapOf("agent" to "init-a")))
        h.sensitive = "a-secret-link"
        h.pending = prepared("feature-a")
        h.onOwnerDisabled()
        assertNull(h.sensitive)
        assertNull(h.pending)
        // Re-enable under the same key: bind reports no rebuild,
        // and the cleared state stays cleared.
        assertFalse(h.bind("feature-a", 1, mapOf("agent" to "init-a")))
        assertNull(h.sensitive)
        assertNull(h.pending)
    }

    @Test
    fun screenAToBCollidingFieldIdsShowBInitials() {
        val h = ScreenStateHolder()
        assertTrue(h.bind("screen:a", 1, mapOf("agent" to "from-a")))
        h.setField("agent", "typed-in-a")
        assertTrue(h.bind("screen:b", 1, mapOf("agent" to "init-b")))
        assertEquals("init-b", h.fieldValues["agent"])
    }

    @Test
    fun sameScreenRefreshPreservesTyping() {
        val h = ScreenStateHolder()
        assertTrue(h.bind("screen:a", 3, mapOf("agent" to "init-a")))
        h.setField("agent", "half-typed")
        // A refresh under the same identity and version, even one
        // carrying fresh initials, must not clobber typing.
        assertFalse(h.bind("screen:a", 3, mapOf("agent" to "init-a")))
        assertEquals("half-typed", h.fieldValues["agent"])
    }

    @Test
    fun firstBindAlwaysBuilds() {
        val h = ScreenStateHolder()
        assertTrue(h.bind("feature-a", 1, emptyMap()))
        assertEquals("feature-a", h.ownerId)
        assertEquals(1L, h.specVersion)
        assertTrue(h.fieldValues.isEmpty())
    }
}
