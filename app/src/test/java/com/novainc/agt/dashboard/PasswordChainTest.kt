package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dashboard password chain (deploy platform, item 15):
 * PBKDF2 hashing, Base64 encoding, the onward SHA-256, and
 * the constant time comparison, exercised end to end. The
 * fixture passwords here are synthetic test strings built
 * from parts, never a real credential.
 */
class PasswordChainTest {

    private val password = listOf("test", "dashboard", "phrase", "42").joinToString("-")
    private val otherPassword = listOf("test", "other", "phrase", "42").joinToString("-")

    /** Fast rounds for the behavioural tests; the production
     * count is pinned separately below. */
    private val rounds = 5_000

    @Test
    fun rightPasswordPasses() {
        val record = PasswordChain.create(password, iterations = rounds)
        assertTrue(PasswordChain.verify(password, record))
    }

    @Test
    fun wrongPasswordFails() {
        val record = PasswordChain.create(password, iterations = rounds)
        assertFalse(PasswordChain.verify(otherPassword, record))
        assertFalse(PasswordChain.verify("", record))
        assertFalse(PasswordChain.verify("$password ", record))
    }

    @Test
    fun storedFormNeverContainsTheRawPassword() {
        val record = PasswordChain.create(password, iterations = rounds)
        assertFalse(record.saltB64.contains(password))
        assertFalse(record.hashB64.contains(password))
        assertFalse(record.toString().contains(password))
        // The salt decodes to exactly the chain's salt size
        // and the stored hash to a SHA-256 digest's size:
        // what is stored is chain output, in those shapes.
        assertEquals(
            PasswordChain.SALT_BYTES,
            java.util.Base64.getDecoder().decode(record.saltB64).size
        )
        assertEquals(
            32, java.util.Base64.getDecoder().decode(record.hashB64).size
        )
    }

    @Test
    fun samePasswordTwoInstallsStoreDifferentForms() {
        val a = PasswordChain.create(password, iterations = rounds)
        val b = PasswordChain.create(password, iterations = rounds)
        assertNotEquals(a.saltB64, b.saltB64)
        assertNotEquals(a.hashB64, b.hashB64)
        assertTrue(PasswordChain.verify(password, a))
        assertTrue(PasswordChain.verify(password, b))
    }

    @Test
    fun verifyUsesTheRecordsOwnIterationCount() {
        // The default count is far higher than this record's:
        // verification can only succeed by running the chain
        // at the count the record carries.
        val record = PasswordChain.create(password, iterations = 1_000)
        assertEquals(1_000, record.iterations)
        assertTrue(PasswordChain.verify(password, record))
    }

    @Test
    fun productionIterationCountIsTheStrongDefault() {
        assertEquals(600_000, PasswordChain.ITERATIONS)
        val record = PasswordChain.create(password)
        assertEquals(PasswordChain.ITERATIONS, record.iterations)
        assertTrue(PasswordChain.verify(password, record))
    }

    @Test
    fun malformedRecordsVerifyNothing() {
        assertFalse(
            PasswordChain.verify(
                password,
                PasswordChain.Record("!!!not-base64!!!", rounds, "AAAA")
            )
        )
        assertFalse(
            PasswordChain.verify(
                password,
                PasswordChain.Record("", rounds, "")
            )
        )
        assertFalse(
            PasswordChain.verify(
                password,
                PasswordChain.Record("AAAA", 0, "AAAA")
            )
        )
        assertFalse(
            PasswordChain.verify(
                password,
                PasswordChain.Record("AAAA", -5, "AAAA")
            )
        )
    }

    @Test
    fun sessionTokensAreUniqueAndOnlyTheirHashIsStable() {
        val a = PasswordChain.newSessionToken()
        val b = PasswordChain.newSessionToken()
        assertNotEquals(a, b)
        val hashA = PasswordChain.hashToken(a)
        assertEquals(64, hashA.length)
        assertEquals(hashA, PasswordChain.hashToken(a))
        assertNotEquals(hashA, PasswordChain.hashToken(b))
        // The stored hash never contains the token itself.
        assertFalse(hashA.contains(a))
    }
}
