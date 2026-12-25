package com.novainc.agt.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisioningProgressTest {

    @Test
    fun statusNamesStateStageJobPollingDetailAndLastError() {
        val snapshot = ProvisioningProgress.Snapshot(
            stage = ProvisioningProgress.Stage.POLLING,
            detail = "Provisioning job is filed. This phone " +
                "is checking Phoenix.",
            lastError = "Polling provisioner failed with " +
                "ProvisionerRefused.",
            jobId = "job123456789",
            pollingStatus = "claimed"
        )
        val text = ProvisioningProgress.statusText(
            "PENDING",
            snapshot
        )
        assertTrue(text.contains("State: Pending"))
        assertTrue(text.contains("Stage: Polling provisioner"))
        assertTrue(text.contains("Job: job12345"))
        assertTrue(text.contains("Polling status: claimed"))
        assertTrue(text.contains("checking Phoenix"))
        assertTrue(
            text.contains(
                "Last error: Polling provisioner failed " +
                    "with ProvisionerRefused."
            )
        )
        assertFalse(text.contains("job123456789"))
    }

    @Test
    fun everyRequiredStageHasPlainWords() {
        val labels = ProvisioningProgress.Stage.values()
            .map { it.label }
        for (required in listOf(
            "Dormant. No enrollment stored",
            "Enrollment stored",
            "Credential key",
            "Credential key ready",
            "Credential key failed",
            "Signing request",
            "Intake host ensure",
            "Job insert",
            "Job filed",
            "Polling provisioner",
            "Answer verify",
            "Bundle applied",
            "Active"
        )) {
            assertTrue(required, labels.contains(required))
        }
        for (label in labels) {
            assertFalse(label, label.contains('-'))
            assertFalse(label, label.contains('–'))
            assertFalse(label, label.contains('—'))
        }
    }

    @Test
    fun safeErrorKeepsHttpCodeAndDropsRawMessage() {
        val http = ProvisioningProgress.safeError(
            ProvisioningProgress.Stage.JOB_INSERT,
            IllegalStateException("fleet service HTTP 403")
        )
        assertEquals(
            "Job insert failed with HTTP 403.",
            http
        )

        val secretWords = "tokenvalue passwordvalue invitevalue"
        val other = ProvisioningProgress.safeError(
            ProvisioningProgress.Stage.INTAKE_HOST_ENSURE,
            IllegalStateException(secretWords)
        )
        assertEquals(
            "Intake host ensure failed with " +
                "IllegalStateException.",
            other
        )
        assertFalse(other.contains("tokenvalue"))
        assertFalse(other.contains("passwordvalue"))
        assertFalse(other.contains("invitevalue"))
    }

    @Test
    fun retryResumesPendingJobAndNeverCancelsLiveInsert() {
        assertEquals(
            ProvisioningProgress.RetryAction.ALREADY_RUNNING,
            ProvisioningProgress.retryAction(
                hasEnrollment = true,
                pendingJobId = null,
                pendingNonce = null,
                loopStarted = true,
                loopActive = true,
                stateName = "REGISTERING"
            )
        )
        assertEquals(
            ProvisioningProgress.RetryAction.ALREADY_RUNNING,
            ProvisioningProgress.retryAction(
                hasEnrollment = true,
                pendingJobId = "job123456789",
                pendingNonce = "nonce123",
                loopStarted = true,
                loopActive = true,
                stateName = "PENDING"
            )
        )
        assertEquals(
            ProvisioningProgress.RetryAction.RESUME_PENDING_JOB,
            ProvisioningProgress.retryAction(
                hasEnrollment = true,
                pendingJobId = "job123456789",
                pendingNonce = "nonce123",
                loopStarted = true,
                loopActive = true,
                stateName = "ERROR"
            )
        )
        assertEquals(
            ProvisioningProgress.RetryAction.FILE_NEW_REQUEST,
            ProvisioningProgress.retryAction(
                hasEnrollment = true,
                pendingJobId = null,
                pendingNonce = null,
                loopStarted = true,
                loopActive = true,
                stateName = "ERROR"
            )
        )
        assertEquals(
            ProvisioningProgress.RetryAction.NO_ENROLLMENT,
            ProvisioningProgress.retryAction(
                hasEnrollment = false,
                pendingJobId = null,
                pendingNonce = null,
                loopStarted = true,
                loopActive = false,
                stateName = "DORMANT"
            )
        )
        assertEquals(
            ProvisioningProgress.RetryAction.LOOP_NOT_STARTED,
            ProvisioningProgress.retryAction(
                hasEnrollment = true,
                pendingJobId = null,
                pendingNonce = null,
                loopStarted = false,
                loopActive = false,
                stateName = "ERROR"
            )
        )
    }
}
