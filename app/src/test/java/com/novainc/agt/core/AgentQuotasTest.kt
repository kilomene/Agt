package com.novainc.agt.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Quota tests with small injected limits (remediation P0.9): the
 * deploy count decision, the download byte decision, log rotation
 * on a real temp directory, and snapshot pruning selection. One
 * agent at quota never blocks another agent's deploy decision.
 */
class AgentQuotasTest {

    private var savedPerAgent = 0
    private var savedTotal = 0
    private var savedDownload = 0L
    private var savedLog = 0L
    private var savedSnapshots = 0

    @Before
    fun saveLimits() {
        savedPerAgent = AgentQuotas.maxDeploymentsPerAgent
        savedTotal = AgentQuotas.maxTotalDeployments
        savedDownload = AgentQuotas.maxDownloadBytes
        savedLog = AgentQuotas.maxLogBytes
        savedSnapshots = AgentQuotas.maxSnapshotsPerDeployment
    }

    @After
    fun restoreLimits() {
        AgentQuotas.maxDeploymentsPerAgent = savedPerAgent
        AgentQuotas.maxTotalDeployments = savedTotal
        AgentQuotas.maxDownloadBytes = savedDownload
        AgentQuotas.maxLogBytes = savedLog
        AgentQuotas.maxSnapshotsPerDeployment = savedSnapshots
    }

    private fun deployment(id: String, owner: String?) = Deployment(
        id = id, name = id, kind = "git", source = "x", command = "true",
        workdir = "/root/$id", owner = owner
    )

    @Test
    fun defaultsAreTheDocumentedValues() {
        assertEquals(10, AgentQuotas.maxDeploymentsPerAgent)
        assertEquals(50, AgentQuotas.maxTotalDeployments)
        assertEquals(200L * 1024 * 1024, AgentQuotas.maxDownloadBytes)
        assertEquals(1L * 1024 * 1024, AgentQuotas.maxLogBytes)
        assertEquals(5, AgentQuotas.maxSnapshotsPerDeployment)
    }

    @Test
    fun perAgentCapRefusesOnlyTheOffendingAgent() {
        AgentQuotas.maxDeploymentsPerAgent = 2
        AgentQuotas.maxTotalDeployments = 50
        val existing = listOf(
            deployment("t1", "tom"), deployment("t2", "tom"),
            deployment("j1", "jerry")
        )
        assertFalse(AgentQuotas.canDeploy(existing, "tom"))
        // Jerry is under his own cap, so tom at quota does not
        // block jerry's deploy.
        assertTrue(AgentQuotas.canDeploy(existing, "jerry"))
    }

    @Test
    fun totalCapRefusesEveryone() {
        AgentQuotas.maxDeploymentsPerAgent = 10
        AgentQuotas.maxTotalDeployments = 3
        val existing = listOf(
            deployment("t1", "tom"), deployment("j1", "jerry"),
            deployment("p1", "")
        )
        assertFalse(AgentQuotas.canDeploy(existing, "tom"))
        assertFalse(AgentQuotas.canDeploy(existing, "jerry"))
        assertFalse(AgentQuotas.canDeploy(existing, "newagent"))
    }

    @Test
    fun downloadCapDecision() {
        AgentQuotas.maxDownloadBytes = 100
        assertFalse(AgentQuotas.exceedsDownload(100))
        assertTrue(AgentQuotas.exceedsDownload(101))
    }

    @Test
    fun logRotationKeepsASingleBackup() {
        val dir = Files.createTempDirectory("agt-quota-log").toFile()
        try {
            val log = File(dir, "log-dep.txt")
            log.writeText("x".repeat(64))
            assertFalse(AgentQuotas.rotateLogIfNeeded(log, capBytes = 128))
            assertTrue(log.exists())
            assertTrue(AgentQuotas.rotateLogIfNeeded(log, capBytes = 32))
            assertFalse(log.exists())
            val backup = File(dir, "log-dep.txt.1")
            assertTrue(backup.exists())
            assertEquals(64, backup.length())
            // A second rotation replaces the single backup instead
            // of accumulating more.
            log.writeText("y".repeat(48))
            assertTrue(AgentQuotas.rotateLogIfNeeded(log, capBytes = 32))
            assertEquals(48, File(dir, "log-dep.txt.1").length())
            assertEquals(
                listOf("log-dep.txt.1"),
                dir.listFiles()?.map { it.name }?.sorted()
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun snapshotPruneSelectsTheOldestBeyondTheCap() {
        val dir = Files.createTempDirectory("agt-quota-snap").toFile()
        try {
            val files = (1..7).map { i ->
                File(dir, "site-$i.tar.gz").apply {
                    writeText("s$i")
                    setLastModified(1_000L * i)
                }
            }
            val excess = AgentQuotas.excessSnapshots(files, cap = 5)
            assertEquals(
                listOf("site-1.tar.gz", "site-2.tar.gz"),
                excess.map { it.name }
            )
            assertTrue(AgentQuotas.excessSnapshots(files.take(5), cap = 5).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
