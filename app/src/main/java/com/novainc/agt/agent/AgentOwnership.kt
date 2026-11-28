package com.novainc.agt.agent

import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.ProcessRecord
import com.novainc.agt.deploy.DeploymentEngine

/**
 * The one authoritative ownership predicate for agent-facing
 * lifecycle operations (remediation P0.1 and P0.5). Every branch
 * that acts on a deployment on behalf of a signed job goes through
 * here; no handler may act on a deployment by id alone.
 *
 * The policy, stated once and applied everywhere:
 *
 * - MAIN role (the main agent, Phoenix) is the documented
 *   administrator: it may access any deployment, including phone
 *   owner deployments. This is an administrative policy, not an
 *   isolation claim: everything in this app runs as one Android
 *   UID, so app-code checks stop API-level cross-agent access and
 *   cannot stop code already executing as the app UID.
 * - A deployment whose owner is null or empty belongs to the phone
 *   owner (it was created on the phone itself). AGENT signers may
 *   NOT access phone owner resources.
 * - An AGENT signer may access a deployment only when its own
 *   verified agent id equals the stored owner and both are
 *   non-empty.
 * - Everything else is denied by default: unknown roles, missing
 *   caller ids, and blank or stale owners all refuse.
 */
object AgentOwnership {

    /** Core predicate over plain values, so it is unit-testable
     * without any store or Android type. */
    fun canAccess(callerAgentId: String?, callerRole: String?, owner: String?): Boolean {
        if (callerRole == AgentKey.ROLE_MAIN) return true
        if (callerRole != AgentKey.ROLE_AGENT) return false
        val caller = callerAgentId?.takeIf { it.isNotEmpty() } ?: return false
        val resourceOwner = owner?.takeIf { it.isNotEmpty() } ?: return false
        return caller == resourceOwner
    }

    /** The owner stored on a deployment row, Gson-tolerant. */
    fun ownerOf(deployment: Deployment): String =
        DeploymentEngine.storedOwner(deployment)

    /** The owner recorded on a process record, Gson-tolerant: rows
     * written before ProcessRecord carried an owner read back null,
     * which means the phone owner, exactly like deployments. */
    fun ownerOf(record: ProcessRecord): String {
        val raw: String? = record.owner
        return if (raw.isNullOrBlank()) "" else raw
    }

    fun canAccess(callerAgentId: String?, callerRole: String?, deployment: Deployment): Boolean =
        canAccess(callerAgentId, callerRole, ownerOf(deployment))

    fun canAccess(callerAgentId: String?, callerRole: String?, record: ProcessRecord): Boolean =
        canAccess(callerAgentId, callerRole, ownerOf(record))

    /** True when the resource belongs to the phone owner (created
     * on the phone, no owning agent). */
    fun isPhoneOwnerResource(owner: String?): Boolean = owner.isNullOrEmpty()

    /**
     * The command job decision (remediation P0.1): arbitrary shell
     * runs as the app UID, so it is MAIN only. An AGENT signer gets
     * no command execution at all; there is no confined variant,
     * because confinement inside one UID cannot be proven.
     */
    fun canRunCommand(callerRole: String?): Boolean =
        callerRole == AgentKey.ROLE_MAIN
}
