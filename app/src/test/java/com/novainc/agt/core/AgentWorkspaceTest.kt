package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Workspace separation and sanitization (remediation P0.2, P0.8):
 * tom and jerry get different roots and subdirectories, neither
 * inside the other, and hostile agent ids fold into one safe path
 * segment that can never escape the agents root.
 */
class AgentWorkspaceTest {

    private val base = File("/tmp/agt-test/agents-base")
    private val workspace = AgentWorkspace(File(base, "agt"))

    @Test
    fun tomAndJerryWorkspacesAreFullySeparate() {
        val tom = workspace.dirsFor("tom", create = false)
        val jerry = workspace.dirsFor("jerry", create = false)
        assertNotEquals(tom.root, jerry.root)
        assertNotEquals(tom.home, jerry.home)
        assertNotEquals(tom.tmp, jerry.tmp)
        assertNotEquals(tom.downloads, jerry.downloads)
        assertNotEquals(tom.logs, jerry.logs)
        val tomPath = tom.root.canonicalPath
        val jerryPath = jerry.root.canonicalPath
        assertFalse(jerryPath.startsWith(tomPath + File.separator))
        assertFalse(tomPath.startsWith(jerryPath + File.separator))
    }

    @Test
    fun workspaceShapeIsHomeTmpDownloadsLogs() {
        val tom = workspace.dirsFor("tom", create = false)
        assertEquals(File(tom.root, "home"), tom.home)
        assertEquals(File(tom.root, "tmp"), tom.tmp)
        assertEquals(File(tom.root, "downloads"), tom.downloads)
        assertEquals(File(tom.root, "logs"), tom.logs)
        assertTrue(tom.root.path.endsWith("agents" + File.separator + "tom"))
    }

    @Test
    fun hostileAgentIdsSanitizeToOneSafeSegment() {
        val hostile = listOf(
            "..", "../tom", "..\\tom", "/etc/passwd", "a/b", "a\\b",
            "", " ", ".hidden", "tom/../../jerry", "tom jerry"
        )
        for (id in hostile) {
            val clean = AgentWorkspace.sanitizeAgentId(id)
            assertFalse("separator survived for [$id]", clean.contains("/"))
            assertFalse("separator survived for [$id]", clean.contains("\\"))
            assertFalse("dot-dot survived for [$id]", clean.contains(".."))
            assertFalse("leading dot survived for [$id]", clean.startsWith("."))
            assertTrue("empty result for [$id]", clean.isNotEmpty())
            // And the resolved root stays inside the agents root.
            val root = workspace.rootFor(id).canonicalPath
            val agentsRoot = File(File(base, "agt"), "agents").canonicalPath
            assertTrue(root.startsWith(agentsRoot + File.separator))
        }
    }

    @Test
    fun plainAgentIdsSanitizeToThemselves() {
        assertEquals("tom", AgentWorkspace.sanitizeAgentId("tom"))
        assertEquals("jerry-2", AgentWorkspace.sanitizeAgentId("jerry-2"))
        assertEquals("agent_7", AgentWorkspace.sanitizeAgentId("agent_7"))
        assertEquals("agent", AgentWorkspace.sanitizeAgentId(""))
    }

    @Test
    fun resolveInsideRefusesEscapes() {
        val root = workspace.rootFor("phoenix")
        assertEquals(root.canonicalFile, AgentWorkspace.resolveInside(root, null))
        assertEquals(root.canonicalFile, AgentWorkspace.resolveInside(root, "/root"))
        assertEquals(
            File(root, "home").canonicalFile,
            AgentWorkspace.resolveInside(root, "home")
        )
        assertNull(AgentWorkspace.resolveInside(root, "../jerry"))
        assertNull(AgentWorkspace.resolveInside(root, "/etc"))
        assertNull(AgentWorkspace.resolveInside(root, "home/../../jerry"))
    }
}
