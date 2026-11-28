package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The traversal corpus for id validation (remediation P0.8):
 * AgtStore.deploymentDir and logFileFor validate through
 * requireSafeId before any path is built, and safeJoin re-checks
 * the canonical result at use time.
 */
class AgtStoreIdValidationTest {

    private val badIds = listOf(
        "", "..", "../secret", "a/b", "a\\b", "/absolute", ".hidden",
        "a..b", "a b", "a%2e%2e", "a:b", "a*b", "..\\windows", "trailing/"
    )

    private val goodIds = listOf(
        "123e4567-e89b-12d3-a456-426614174000", "dep-1", "a.b_c-1", "x", "A9"
    )

    @Test
    fun traversalCorpusIsRefused() {
        for (id in badIds) {
            assertFalse("id should be unsafe: [$id]", AgtStore.isSafeId(id))
            try {
                AgtStore.requireSafeId(id)
                fail("requireSafeId should have thrown for [$id]")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun ordinaryIdsAreAccepted() {
        for (id in goodIds) {
            assertTrue("id should be safe: [$id]", AgtStore.isSafeId(id))
            AgtStore.requireSafeId(id)
        }
    }

    @Test
    fun safeJoinStaysInsideTheRoot() {
        val root = File("/tmp/agt-test/join-root")
        val joined = AgtStore.safeJoin(root, "dep-1")
        assertEquals(
            File(root.canonicalFile, "dep-1").canonicalFile, joined
        )
        for (id in badIds) {
            try {
                AgtStore.safeJoin(root, id)
                fail("safeJoin should have thrown for [$id]")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }
}
