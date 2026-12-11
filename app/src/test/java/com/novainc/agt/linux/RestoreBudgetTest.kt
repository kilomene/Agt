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
}
