package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The action log: hashed parameters only, no capability results in
 * any form, and startup reconciliation of interrupted actions.
 */
class ActionLogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newLog(): ActionLog = ActionLog(File(tmp.root, "action-log.jsonl")) { 42L }

    @Test
    fun paramsAreHashedNeverRaw() {
        val log = newLog()
        log.started("watch-sessions", "capability.invoke", mapOf("agent" to "instinct"))
        val text = File(tmp.root, "action-log.jsonl").readText()
        assertFalse(text.contains("instinct"))
        assertTrue(text.contains(ActionLog.sha256Hex("instinct")))
        assertTrue(text.contains("\"phase\":\"started\""))
    }

    @Test
    fun reconcileMarksInterruptedOnce() {
        val log = newLog()
        log.started("f1", "deployment.stop", mapOf("deploymentId" to "d1"))
        log.started("f1", "deployment.start", mapOf("deploymentId" to "d2"))
        log.completed("f1", "deployment.start")
        assertEquals(1, log.reconcileOnStart())
        val text = File(tmp.root, "action-log.jsonl").readText()
        assertTrue(text.contains("\"phase\":\"interrupted\""))
        assertTrue(text.contains("outcome unknown"))
        // A second reconciliation finds nothing new to close.
        assertEquals(0, log.reconcileOnStart())
    }

    @Test
    fun reconcileToleratesEmptyAndTornLog() {
        val log = newLog()
        assertEquals(0, log.reconcileOnStart())
        File(tmp.root, "action-log.jsonl").writeText("{torn line\n")
        assertEquals(0, log.reconcileOnStart())
    }

    @Test
    fun failedEntriesCarryReason() {
        val log = newLog()
        log.failed("f1", "url.open", "url could not be resolved safely")
        val text = File(tmp.root, "action-log.jsonl").readText()
        assertTrue(text.contains("\"phase\":\"failed\""))
        assertTrue(text.contains("url could not be resolved safely"))
    }
}
