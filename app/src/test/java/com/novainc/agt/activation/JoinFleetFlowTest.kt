package com.novainc.agt.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JoinFleetFlowTest {

    @Test
    fun universalDormantOrderNeverDependsOnPeers() {
        for (hasFamilyPeer in listOf(false, true)) {
            val plan = JoinFleetFlow.homePlan(
                motherFlavor = false,
                enrolled = false,
                ownHostnamePresent = false,
                hasFamilyPeer = hasFamilyPeer
            )
            assertEquals(
                JoinFleetFlow.Action.SHOW_MY_CODE_TO_MOTHER,
                plan.primaryAction
            )
            assertEquals(
                "1 Show my code to mother",
                plan.primaryLabel
            )
            assertEquals(
                JoinFleetFlow.Action
                    .SCAN_ENROLLMENT_FROM_MOTHER,
                plan.secondaryAction
            )
            assertEquals(
                "2 Scan enrollment code from mother",
                plan.secondaryLabel
            )
            assertEquals(
                JoinFleetFlow.Action.SCAN_PEER_CODE,
                plan.tertiaryAction
            )
            assertTrue(plan.title.contains("Two scans"))
        }
    }

    @Test
    fun universalEnrolledKeepsSameScanOrder() {
        val plan = JoinFleetFlow.homePlan(
            motherFlavor = false,
            enrolled = true,
            ownHostnamePresent = false,
            hasFamilyPeer = true
        )
        assertEquals(
            "1 Show my code to mother",
            plan.primaryLabel
        )
        assertEquals(
            "2 Scan enrollment code from mother",
            plan.secondaryLabel
        )
    }

    @Test
    fun motherPrimaryScansFleetPhoneCode() {
        val plan = JoinFleetFlow.homePlan(
            motherFlavor = true,
            enrolled = false,
            ownHostnamePresent = false,
            hasFamilyPeer = true
        )
        assertEquals(
            JoinFleetFlow.Action.SCAN_FLEET_PHONE_CODE,
            plan.primaryAction
        )
        assertEquals(
            "1 Scan fleet phone code",
            plan.primaryLabel
        )
        assertEquals(
            JoinFleetFlow.Action.SHOW_MY_CODE,
            plan.secondaryAction
        )
        assertEquals("Show my code", plan.secondaryLabel)
        assertNull(plan.tertiaryAction)
    }

    @Test
    fun showNextIsScanEnrollOnlyForJoiningPhone() {
        assertEquals(
            JoinFleetFlow.Action.SCAN_ENROLLMENT_FROM_MOTHER,
            JoinFleetFlow.showNextAction(
                motherFlavor = false,
                ownHostnamePresent = false
            )
        )
        assertNull(
            JoinFleetFlow.showNextAction(
                motherFlavor = true,
                ownHostnamePresent = false
            )
        )
        assertNull(
            JoinFleetFlow.showNextAction(
                motherFlavor = false,
                ownHostnamePresent = true
            )
        )
        assertEquals(
            "Mother scanned it. Scan mother code now",
            JoinFleetFlow.SHOW_NEXT_LABEL
        )
    }

    @Test
    fun refusedEnrollRetryNamesFreshMotherCode() {
        assertEquals(
            "Scan fresh mother code",
            JoinFleetFlow.refusedRetryLabel(true)
        )
        assertEquals(
            "Scan again",
            JoinFleetFlow.refusedRetryLabel(false)
        )
    }

    @Test
    fun readbackPassesOnlyOnExactStoredEnrollment() {
        assertTrue(
            JoinFleetFlow.enrollmentStoredReadback(
                expectedInvite = "invite exact",
                expectedMotherFingerprint = "mother exact",
                storedInvite = "invite exact",
                storedMotherFingerprint = "mother exact",
                storedState = "enrolled",
                storedJobId = null,
                storedNonce = null
            )
        )
        assertTrue(
            JoinFleetFlow.enrollmentStoredReadback(
                expectedInvite = "invite exact",
                expectedMotherFingerprint = "mother exact",
                storedInvite = "invite exact",
                storedMotherFingerprint = "mother exact",
                storedState = "enrolled",
                storedJobId = "",
                storedNonce = " "
            )
        )
    }

    @Test
    fun readbackFailsOnAnyMismatchOrStalePointer() {
        fun check(
            invite: String? = "invite exact",
            mother: String? = "mother exact",
            state: String? = "enrolled",
            jobId: String? = null,
            nonce: String? = null
        ): Boolean = JoinFleetFlow.enrollmentStoredReadback(
            expectedInvite = "invite exact",
            expectedMotherFingerprint = "mother exact",
            storedInvite = invite,
            storedMotherFingerprint = mother,
            storedState = state,
            storedJobId = jobId,
            storedNonce = nonce
        )
        assertFalse(check(invite = null))
        assertFalse(check(invite = "invite changed"))
        assertFalse(check(mother = null))
        assertFalse(check(mother = "mother changed"))
        assertFalse(check(state = null))
        assertFalse(check(state = "dormant"))
        assertFalse(check(jobId = "stale job"))
        assertFalse(check(nonce = "stale nonce"))
    }

    @Test
    fun storageRefusalNamesFailureAndNothingJoined() {
        val message =
            FleetEnrollment.Refusal.STORAGE_FAILED.message
        assertTrue(message.contains("could not be stored"))
        assertTrue(message.contains("nothing joined"))
        assertFalse(message.contains('-'))
        assertFalse(message.contains('–'))
        assertFalse(message.contains('—'))
    }

    @Test
    fun retryShowsForEnrolledErrorOrJobPointer() {
        assertTrue(
            JoinFleetFlow.shouldShowRetry(
                enrolled = true,
                stateName = "REGISTERING",
                jobId = null
            )
        )
        assertTrue(
            JoinFleetFlow.shouldShowRetry(
                enrolled = false,
                stateName = "ERROR",
                jobId = null
            )
        )
        assertTrue(
            JoinFleetFlow.shouldShowRetry(
                enrolled = false,
                stateName = "PENDING",
                jobId = "job12345"
            )
        )
        assertFalse(
            JoinFleetFlow.shouldShowRetry(
                enrolled = false,
                stateName = "DORMANT",
                jobId = null
            )
        )
        assertFalse(
            JoinFleetFlow.shouldShowRetry(
                enrolled = false,
                stateName = "ACTIVE",
                jobId = null
            )
        )
    }

    @Test
    fun guidedLabelsCarryNoDashCharacters() {
        val plans = listOf(
            JoinFleetFlow.homePlan(false, false, false, false),
            JoinFleetFlow.homePlan(false, true, false, true),
            JoinFleetFlow.homePlan(true, false, false, true),
            JoinFleetFlow.homePlan(false, false, true, false)
        )
        val words = plans.flatMap {
            listOfNotNull(
                it.title,
                it.primaryLabel,
                it.secondaryLabel,
                it.tertiaryLabel
            )
        } + JoinFleetFlow.SHOW_NEXT_LABEL +
            JoinFleetFlow.refusedRetryLabel(true)
        for (word in words) {
            assertFalse(word, word.contains('-'))
            assertFalse(word, word.contains('–'))
            assertFalse(word, word.contains('—'))
        }
    }
}
