package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapAutoStartTest {
    private fun decide(
        installed: Boolean = false,
        missing: Int = 12,
        notShipped: Boolean = false,
        installing: Boolean = false,
        paused: Boolean = false,
        forceRepair: Boolean = false,
        seen: Boolean = false
    ) = BootstrapAutoStart.decide(
        installed, missing, notShipped, installing,
        paused, forceRepair, seen
    )

    @Test fun freshMissingAutoStartsWithoutConfirmation() {
        // Infinix 1.7.42 shape: profile never seen, twelve
        // required paths missing. Setup must start, the
        // detection card is information only.
        assertEquals(
            BootstrapAutoStart.Action.REPAIR,
            decide(seen = false)
        )
        assertEquals(
            BootstrapAutoStart.Action.REPAIR,
            decide(seen = true)
        )
    }

    @Test fun repairAndRetryTapStartEvenWhenPausedOrBroken() {
        assertEquals(
            BootstrapAutoStart.Action.REPAIR,
            decide(paused = true, forceRepair = true)
        )
        assertEquals(
            BootstrapAutoStart.Action.START,
            decide(missing = 0)
        )
    }

    @Test fun pauseIsOnlyOwnerStopAndInstallingWaits() {
        assertEquals(
            BootstrapAutoStart.Action.WAIT_PAUSED,
            decide(paused = true)
        )
        assertEquals(
            BootstrapAutoStart.Action.WAIT_INSTALLING,
            decide(installing = true, forceRepair = true)
        )
    }

    @Test fun readyAndNotShippedStayQuiet() {
        assertEquals(
            BootstrapAutoStart.Action.ALREADY_READY,
            decide(installed = true, missing = 0)
        )
        assertEquals(
            BootstrapAutoStart.Action.NOT_SHIPPED,
            decide(notShipped = true)
        )
    }

    @Test fun missingSummaryIsCountNotPathWall() {
        val text = BootstrapAutoStart.missingSummary(12)
        assertEquals(
            "Missing 12 Linux files. Setup starts " +
                "automatically, progress is below, exact " +
                "paths are in Settings.",
            text
        )
        assertFalse(text.contains("/data/"))
        assertEquals("", BootstrapAutoStart.missingSummary(0))
    }

    @Test fun deterministicExtractionFailureStopsRetrying() {
        // Exact Infinix 1.7.43 failure shape.
        val message = "/data/user/0/com.novainc.agt/files/" +
            "usr/lib/apt/.agt-real/" +
            "apt-extracttemplates.agt-new: open failed: " +
            "ENOENT (No such file or directory)"
        assertEquals(
            BootstrapAutoStart.FailureKind.DETERMINISTIC,
            BootstrapAutoStart.failureKind(message)
        )
        assertTrue(BootstrapAutoStart.shouldAutoRetry(message, 1))
        assertTrue(BootstrapAutoStart.shouldAutoRetry(message, 2))
        assertFalse(BootstrapAutoStart.shouldAutoRetry(message, 3))
        assertFalse(BootstrapAutoStart.shouldAutoRetry(message, 9))
    }

    @Test fun transientNetworkFailureAlwaysRetries() {
        val message = "Bootstrap download could not reach " +
            "the network. 1200 of 56876239 bytes are held " +
            "and the download resumes from there when " +
            "the network returns."
        assertEquals(
            BootstrapAutoStart.FailureKind.TRANSIENT,
            BootstrapAutoStart.failureKind(message)
        )
        assertTrue(BootstrapAutoStart.shouldAutoRetry(message, 3))
        assertTrue(BootstrapAutoStart.shouldAutoRetry(message, 50))
        assertEquals(
            BootstrapAutoStart.FailureKind.TRANSIENT,
            BootstrapAutoStart.failureKind(
                "Bootstrap list could not be read. Check " +
                    "the network, then retry."
            )
        )
    }
}
