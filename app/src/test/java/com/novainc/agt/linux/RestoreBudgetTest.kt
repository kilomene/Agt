package com.novainc.agt.linux

import com.novainc.agt.core.Deployment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreBudgetTest {
    private fun deployment(name: String, command: String) = Deployment(
        id = "dep-$name", name = name, kind = "bundle", source = "",
        command = command, workdir = "", status = "running"
    )

    @Test
    fun heavyBrowserWaitsInTheDarkOnBattery() {
        val browser = deployment("watch", "chromium --headless about:blank")
        assertTrue(ProcessSupervisor.isHeavy(browser))
        assertTrue(
            ProcessSupervisor.shouldDeferRestore(
                browser, screenOn = false, charging = false
            )
        )
        assertFalse(
            ProcessSupervisor.shouldDeferRestore(
                browser, screenOn = true, charging = false
            )
        )
        assertFalse(
            ProcessSupervisor.shouldDeferRestore(
                browser, screenOn = false, charging = true
            )
        )
    }

    @Test
    fun lightDeploymentRestoresAlways() {
        val light = deployment("api", "python3 server.py")
        assertFalse(ProcessSupervisor.isHeavy(light))
        assertFalse(
            ProcessSupervisor.shouldDeferRestore(
                light, screenOn = false, charging = false
            )
        )
    }

    @Test
    fun desiredStateSurvivesStoppedStatusAndLegacyRowsDerive() {
        // Supervisor restart recovery reads desire, not the
        // observed status. A failed start can leave status
        // stopped while desire stands, and that deployment
        // restores. A deliberate stop clears desire and
        // stays down. Legacy rows without the field derive
        // the old meaning from status once.
        val failedStart = deployment("novabase", "python3 bot.py")
            .copy(status = "stopped", desiredRunning = true)
        assertTrue(ProcessSupervisor.storedDesiredRunning(failedStart))
        val deliberate = deployment("api", "python3 server.py")
            .copy(status = "stopped", desiredRunning = false)
        assertFalse(ProcessSupervisor.storedDesiredRunning(deliberate))
        val legacyUp = deployment("old", "python3 server.py")
        assertTrue(ProcessSupervisor.storedDesiredRunning(legacyUp))
        val legacyDown = legacyUp.copy(status = "stopped")
        assertFalse(ProcessSupervisor.storedDesiredRunning(legacyDown))
    }

    @Test
    fun protectedHeavyRestoreMatchesWatchdog() {
        val xfce = deployment("xfce", "startxfce4")
        assertFalse(
            ProcessSupervisor.shouldDeferRestore(
                xfce, screenOn = false, charging = false,
                protectedByOwner = true
            )
        )
        assertTrue(
            ProcessSupervisor.shouldDeferRestore(
                xfce, screenOn = false, charging = false,
                protectedByOwner = false
            )
        )
    }

    @Test
    fun legacyStartingAndCrashRowsDeriveDesired() {
        val base = deployment("api", "python3 server.py")
        assertTrue(
            ProcessSupervisor.storedDesiredRunning(
                base.copy(status = "starting", desiredRunning = null)
            )
        )
        assertTrue(
            ProcessSupervisor.storedDesiredRunning(
                base.copy(status = "crash-looping", desiredRunning = null)
            )
        )
        assertFalse(
            ProcessSupervisor.storedDesiredRunning(
                base.copy(status = "running", desiredRunning = false)
            )
        )
    }

    @Test
    fun desktopAndAutomationClassesAreHeavy() {
        assertTrue(
            ProcessSupervisor.isHeavy(deployment("desk", "startxfce4"))
        )
        assertTrue(
            ProcessSupervisor.isHeavy(
                deployment("auto", "node playwright-runner.js")
            )
        )
    }

    @Test
    fun legacyDesireMaterializesThroughInternalStop() {
        val legacyUp = deployment("novabase", "python3 bot.py")
            .copy(status = "running", desiredRunning = null)
        assertTrue(
            ProcessSupervisor.materializedDesiredRunning(
                legacyUp, "stopped"
            )
        )
        val legacyDown = legacyUp.copy(status = "stopped")
        assertFalse(
            ProcessSupervisor.materializedDesiredRunning(
                legacyDown, "stopped"
            )
        )
        assertTrue(
            ProcessSupervisor.materializedDesiredRunning(
                legacyDown, "starting"
            )
        )
        assertFalse(
            ProcessSupervisor.materializedDesiredRunning(
                legacyUp.copy(desiredRunning = false), "running"
            )
        )
        assertTrue(
            ProcessSupervisor.materializedDesiredRunning(
                legacyDown.copy(desiredRunning = true), "stopped"
            )
        )
    }
}
