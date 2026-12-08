package com.novainc.agt.deploy

import com.novainc.agt.agent.AgentOwnership
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.InstanceGroup
import java.util.UUID

/**
 * The outcome of one group operation: the group as it now
 * stands, or the refusal the job answers with. The refusal
 * strings are the job plane's own: a missing deployment and
 * another agent's deployment both answer "no such deployment",
 * and a missing group and another agent's group both answer
 * "no such group", exactly as every other deployment job
 * behaves, so ids and group names are never an oracle.
 */
sealed class GroupOutcome {
    data class Done(val group: InstanceGroup) : GroupOutcome()
    data class Refused(val reason: String) : GroupOutcome()
}

/**
 * Instance group operations (deploy platform, item 12): create
 * a group, add an instance, remove an instance, delete the
 * group. This is the logic the group jobs on the signed job
 * plane run; the JobEngine branches are thin adapters over it.
 *
 * The gate is the existing ownership gate, applied the way the
 * profile jobs apply it: every deployment a group operation
 * touches must be one the verified signer may access, and a
 * group operation on an existing group must come from a signer
 * who may access the group's owner. The group's owner is its
 * creator's verified signer id, never a payload field.
 *
 * Every landed change is recorded twice over, so a timeline
 * can show it later: on the group record itself (membership,
 * updatedAt, updatedBy), and as a note in each affected
 * instance's own deployment log through [noteLog]. Storage and
 * effects ride lambdas, the GitAutoDeployWatcher pattern, so
 * the gate and the transforms are exercised directly in tests;
 * the runtime wires the real store and the real supervisor
 * log, and pokes the balancer manager through
 * [onGroupsChanged] after every landed change.
 */
class InstanceGroupService(
    private val loadDeployments: () -> List<Deployment>,
    private val loadGroups: () -> List<InstanceGroup>,
    private val saveGroups: (List<InstanceGroup>) -> Unit,
    private val noteLog: (deploymentId: String, line: String) -> Unit =
        { _, _ -> },
    private val onGroupsChanged: () -> Unit = {}
) {

    /** The deployment a group operation may touch: it exists,
     * it is not soft-deleted, and the signer may access its
     * owner. Anything else reads as absent, which is what makes
     * the job's answer identical for missing and foreign. */
    private fun accessibleDeployment(
        id: String, signerId: String, signerRole: String?
    ): Deployment? {
        val d = loadDeployments().firstOrNull { it.id == id } ?: return null
        if (d.deletedAt != null) return null
        if (!AgentOwnership.canAccess(signerId, signerRole, d)) return null
        return d
    }

    /** The group a group operation may touch: it exists under
     * this name and the signer may access its owner. */
    private fun accessibleGroup(
        name: String, signerId: String, signerRole: String?
    ): InstanceGroup? {
        val g = loadGroups().firstOrNull { it.name == name } ?: return null
        if (!AgentOwnership.canAccess(
                signerId, signerRole, InstanceGroups.storedOwner(g)
            )
        ) {
            return null
        }
        return g
    }

    /**
     * Create a group over the named instances. Every instance
     * must pass the ownership gate and carry a port (an
     * instance with no port can never receive a forwarded
     * connection, so it is refused at the door rather than
     * silently skipped forever). The public port must be free:
     * no live deployment listens on it and no other group
     * fronts it. The group's slug is minted from the same slug
     * space as deployments, so a group address can never
     * collide with a deployment address.
     */
    fun create(
        name: String,
        publicPort: Int,
        instanceIds: List<String>,
        signerId: String,
        signerRole: String?,
        now: Long = System.currentTimeMillis()
    ): GroupOutcome {
        val groupName = name.trim()
        if (!InstanceGroups.isValidName(groupName)) {
            return GroupOutcome.Refused("bad group name")
        }
        if (!InstanceGroups.isValidPort(publicPort)) {
            return GroupOutcome.Refused("bad public port")
        }
        val groups = loadGroups()
        // Group jobs address a group by name, so names are
        // unique across the host and a second group under a
        // taken name is refused. The refusal reveals only that
        // the name is held (never its owner, port or members):
        // the same bounded leak deployment slugs already have,
        // where a taken slug is observable through the code a
        // later same-named deployment is assigned.
        if (groups.any { it.name == groupName }) {
            return GroupOutcome.Refused("group already exists")
        }
        val deployments = loadDeployments()
        if (deployments.any { it.deletedAt == null && it.port == publicPort } ||
            groups.any { it.publicPort == publicPort }
        ) {
            return GroupOutcome.Refused("public port in use")
        }
        val ids = instanceIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) {
            return GroupOutcome.Refused("group needs at least one instance")
        }
        val members = mutableListOf<Deployment>()
        for (id in ids) {
            val d = accessibleDeployment(id, signerId, signerRole)
                ?: return GroupOutcome.Refused("no such deployment")
            if (d.port <= 0) {
                return GroupOutcome.Refused("deployment has no port")
            }
            members += d
        }
        val id = UUID.randomUUID().toString()
        val taken = deployments
            .map { DeploymentEngine.effectiveSlug(it) }.toMutableSet()
        for (g in groups) taken += InstanceGroups.storedSlug(g)
        val group = InstanceGroup(
            id = id,
            name = groupName,
            slug = DeploymentEngine.uniqueSlug(groupName, id, taken),
            publicPort = publicPort,
            instanceIds = members.map { it.id },
            owner = signerId,
            createdAt = now,
            updatedAt = now,
            updatedBy = signerId
        )
        saveGroups(groups + group)
        for (m in members) {
            noteLog(m.id, InstanceGroups.joinedNote(group, signerId))
        }
        onGroupsChanged()
        return GroupOutcome.Done(group)
    }

    /**
     * Add one instance to an existing group. Adding an id that
     * is already a member is a landed no-op: the group as it
     * stands is the answer, and nothing is rewritten.
     */
    fun addInstance(
        groupName: String,
        deploymentId: String,
        signerId: String,
        signerRole: String?,
        now: Long = System.currentTimeMillis()
    ): GroupOutcome {
        val group = accessibleGroup(groupName.trim(), signerId, signerRole)
            ?: return GroupOutcome.Refused("no such group")
        val d = accessibleDeployment(deploymentId, signerId, signerRole)
            ?: return GroupOutcome.Refused("no such deployment")
        if (d.port <= 0) {
            return GroupOutcome.Refused("deployment has no port")
        }
        if (InstanceGroups.isInstance(group, deploymentId)) {
            return GroupOutcome.Done(group)
        }
        val updated = InstanceGroups.withInstance(
            group, deploymentId, now, signerId
        )
        saveGroups(loadGroups().map { if (it.id == group.id) updated else it })
        noteLog(deploymentId, InstanceGroups.joinedNote(updated, signerId))
        onGroupsChanged()
        return GroupOutcome.Done(updated)
    }

    /** Remove one instance from a group. The instance itself is
     * not gated: membership is the group's own state, and the
     * group gate above is the authority over it. Removing the
     * last instance leaves an empty group whose balancer
     * refuses connections until an instance returns or the
     * group is deleted. */
    fun removeInstance(
        groupName: String,
        deploymentId: String,
        signerId: String,
        signerRole: String?,
        now: Long = System.currentTimeMillis()
    ): GroupOutcome {
        val group = accessibleGroup(groupName.trim(), signerId, signerRole)
            ?: return GroupOutcome.Refused("no such group")
        if (!InstanceGroups.isInstance(group, deploymentId)) {
            return GroupOutcome.Refused("not an instance of this group")
        }
        val updated = InstanceGroups.withoutInstance(
            group, deploymentId, now, signerId
        )
        saveGroups(loadGroups().map { if (it.id == group.id) updated else it })
        noteLog(deploymentId, InstanceGroups.leftNote(updated, signerId))
        onGroupsChanged()
        return GroupOutcome.Done(updated)
    }

    /** Delete a group whole: the record goes, the balancer
     * stops at the next reconcile (poked immediately through
     * onGroupsChanged), and every member's log keeps the note
     * that the group ended. The instances themselves are
     * untouched: they keep running under their own addresses. */
    fun deleteGroup(
        groupName: String,
        signerId: String,
        signerRole: String?
    ): GroupOutcome {
        val group = accessibleGroup(groupName.trim(), signerId, signerRole)
            ?: return GroupOutcome.Refused("no such group")
        saveGroups(loadGroups().filter { it.id != group.id })
        for (id in InstanceGroups.storedInstances(group)) {
            noteLog(id, InstanceGroups.deletedNote(group, signerId))
        }
        onGroupsChanged()
        return GroupOutcome.Done(group)
    }
}
