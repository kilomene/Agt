package com.novainc.agt.agent

import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.ProcessRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Tom and Jerry suite for the ownership spine (remediation
 * P0.1, P0.5, P0.10): two admitted agents, tom and jerry, and a
 * deployment owned by tom. Every lifecycle decision the JobEngine
 * and the supervisor owner overloads make goes through
 * AgentOwnership.canAccess, so the matrix is exercised here in
 * both directions, plus the MAIN administrative policy, the phone
 * owner policy, and the command job decision.
 */
class AgentOwnershipTest {

    private fun deployment(owner: String?) = Deployment(
        id = "dep-1", name = "site", kind = "git", source = "https://example.com/x",
        command = "python3 -m http.server 8080", workdir = "/root/deployments/dep-1",
        owner = owner
    )

    private val tomsDeployment = deployment("tom")
    private val jerrysDeployment = deployment("jerry")
    private val phoneDeployment = deployment("")

    @Test
    fun jerryCannotAccessTomsDeploymentInAnyDirection() {
        // stop, restart, remove and logs all decide through this
        // one predicate in JobEngine, and the supervisor overloads
        // decide through it again: every direction refuses.
        assertFalse(AgentOwnership.canAccess("jerry", AgentKey.ROLE_AGENT, tomsDeployment))
        assertFalse(AgentOwnership.canAccess("tom", AgentKey.ROLE_AGENT, jerrysDeployment))
    }

    @Test
    fun ownerCanAccessOwnDeployment() {
        assertTrue(AgentOwnership.canAccess("tom", AgentKey.ROLE_AGENT, tomsDeployment))
        assertTrue(AgentOwnership.canAccess("jerry", AgentKey.ROLE_AGENT, jerrysDeployment))
    }

    @Test
    fun tomsRecordIsUnchangedByJerrysAttempts() {
        // The predicate is pure: evaluating jerry's attempts cannot
        // mutate tom's record, and the record still reads tom's.
        val before = tomsDeployment.copy()
        AgentOwnership.canAccess("jerry", AgentKey.ROLE_AGENT, tomsDeployment)
        AgentOwnership.canAccess("jerry", AgentKey.ROLE_AGENT, "tom")
        assertEquals(before, tomsDeployment)
        assertEquals("tom", AgentOwnership.ownerOf(tomsDeployment))
    }

    @Test
    fun mainRoleFollowsTheDocumentedAdminPolicy() {
        // MAIN is the administrator: any deployment, including the
        // phone owner's, is accessible to the main agent.
        assertTrue(AgentOwnership.canAccess("phoenix", AgentKey.ROLE_MAIN, tomsDeployment))
        assertTrue(AgentOwnership.canAccess("phoenix", AgentKey.ROLE_MAIN, jerrysDeployment))
        assertTrue(AgentOwnership.canAccess("phoenix", AgentKey.ROLE_MAIN, phoneDeployment))
    }

    @Test
    fun agentCannotAccessPhoneOwnerDeployments() {
        assertFalse(AgentOwnership.canAccess("tom", AgentKey.ROLE_AGENT, phoneDeployment))
        assertFalse(AgentOwnership.canAccess("jerry", AgentKey.ROLE_AGENT, deployment(null)))
        assertTrue(AgentOwnership.isPhoneOwnerResource(""))
        assertTrue(AgentOwnership.isPhoneOwnerResource(null))
        assertFalse(AgentOwnership.isPhoneOwnerResource("tom"))
    }

    @Test
    fun denyByDefaultOnMissingOrUnknownIdentity() {
        assertFalse(AgentOwnership.canAccess("", AgentKey.ROLE_AGENT, tomsDeployment))
        assertFalse(AgentOwnership.canAccess(null, AgentKey.ROLE_AGENT, tomsDeployment))
        assertFalse(AgentOwnership.canAccess("tom", null, tomsDeployment))
        assertFalse(AgentOwnership.canAccess("tom", "", tomsDeployment))
        assertFalse(AgentOwnership.canAccess("tom", "SUPERUSER", tomsDeployment))
        assertFalse(AgentOwnership.canAccess("tom", AgentKey.ROLE_AGENT, ""))
        assertFalse(AgentOwnership.canAccess("tom", AgentKey.ROLE_AGENT, null))
    }

    @Test
    fun processRecordOwnershipUsesTheSamePredicate() {
        val record = ProcessRecord(
            id = "dep-1", deploymentId = "dep-1", name = "site",
            command = "python3 -m http.server 8080", owner = "tom"
        )
        assertTrue(AgentOwnership.canAccess("tom", AgentKey.ROLE_AGENT, record))
        assertFalse(AgentOwnership.canAccess("jerry", AgentKey.ROLE_AGENT, record))
        assertEquals("tom", AgentOwnership.ownerOf(record))
    }

    @Test
    fun commandJobIsMainOnly() {
        assertTrue(AgentOwnership.canRunCommand(AgentKey.ROLE_MAIN))
        assertFalse(AgentOwnership.canRunCommand(AgentKey.ROLE_AGENT))
        assertFalse(AgentOwnership.canRunCommand(null))
        assertFalse(AgentOwnership.canRunCommand(""))
    }
}
