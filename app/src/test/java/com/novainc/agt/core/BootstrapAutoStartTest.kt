package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
