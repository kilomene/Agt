package com.novainc.agt.linux

import com.novainc.agt.core.ProcessRecord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The process identity gate the supervisor runs before signalling
 * (remediation P0.6): a recorded pid that no longer matches the
 * live process (pid reuse, stale record) is never signalled; a
 * matching identity passes; an undetermined pid keeps the
 * historical fallback because there is nothing to verify against.
 */
class ProcessIdentityTest {

    private fun record(pid: Long, startedAt: Long) = ProcessRecord(
        id = "dep-1", deploymentId = "dep-1", name = "site",
        command = "true", pid = pid, startedAt = startedAt, owner = "tom"
    )

    @Test
    fun matchingIdentityIsVerified() {
        assertTrue(ProcessSupervisor.identityVerified(record(4242, 1_000L), 4242))
    }

    @Test
    fun reusedPidIsRefused() {
        assertFalse(ProcessSupervisor.identityVerified(record(4242, 1_000L), 5555))
    }

    @Test
    fun recordWithoutAStartIsRefusedWhenPidsAreKnown() {
        assertFalse(ProcessSupervisor.identityVerified(record(4242, 0L), 4242))
    }

    @Test
    fun undeterminedPidFallsBack() {
        assertTrue(ProcessSupervisor.identityVerified(null, 4242))
        assertTrue(ProcessSupervisor.identityVerified(record(0, 1_000L), 4242))
        assertTrue(ProcessSupervisor.identityVerified(record(4242, 1_000L), 0))
    }
}
