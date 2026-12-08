package com.novainc.agt.deploy

import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.InstanceGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Instance group operations (deploy platform, item 12): the
 * logic the group jobs on the signed job plane run. The gate
 * is the existing ownership gate, so a missing deployment and
 * another agent's deployment answer identically, and a missing
 * group and another agent's group answer identically; every
 * landed change is recorded on the group record and noted in
 * the affected instances' logs.
 */
class InstanceGroupServiceTest {

    private val main = "phoenix" to AgentKey.ROLE_MAIN
    private val agent7 = "agent-7" to AgentKey.ROLE_AGENT
    private val agent9 = "agent-9" to AgentKey.ROLE_AGENT

    private fun deployment(
        id: String,
        port: Int = 18001,
        owner: String? = "",
        deletedAt: Long? = null
    ) = Deployment(
        id = id, name = "app-$id", kind = "template", source = "template:x",
        command = "run", workdir = "/root/deployments/$id",
        port = port, owner = owner, deletedAt = deletedAt
    )

    /** In-memory storage and effects, the watcher pattern: the
     * service runs against these exactly as the runtime runs it
     * against the store and the supervisor's log. */
    private class Rig(
        val deployments: MutableList<Deployment>
    ) {
        var groups: List<InstanceGroup> = emptyList()
        val notes = mutableListOf<Pair<String, String>>()
        var changedPokes = 0
        val service = InstanceGroupService(
            loadDeployments = { deployments },
            loadGroups = { groups },
            saveGroups = { groups = it },
            noteLog = { id, line -> notes += id to line },
            onGroupsChanged = { changedPokes++ }
        )

        fun group(name: String): InstanceGroup =
            groups.first { it.name == name }
    }

    private fun done(outcome: GroupOutcome): InstanceGroup = when (outcome) {
        is GroupOutcome.Done -> outcome.group
        is GroupOutcome.Refused ->
            throw AssertionError("expected Done, refused: ${outcome.reason}")
    }

    private fun refused(outcome: GroupOutcome): String = when (outcome) {
        is GroupOutcome.Refused -> outcome.reason
        is GroupOutcome.Done ->
            throw AssertionError("expected Refused, got group ${outcome.group.name}")
    }

    // ---- Create ---------------------------------------------------

    @Test fun createRecordsTheWholeGroup() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7"),
                deployment("d2", port = 18002, owner = "agent-7")
            )
        )
        val g = done(
            rig.service.create(
                "api", 19001, listOf("d1", "d2"),
                agent7.first, agent7.second, now = 500L
            )
        )
        assertEquals("api", g.name)
        assertEquals("api", InstanceGroups.storedSlug(g))
        assertEquals(19001, g.publicPort)
        assertEquals(listOf("d1", "d2"), InstanceGroups.storedInstances(g))
        // The owner is the verified signer, the stamps record
        // the creation as the first change.
        assertEquals("agent-7", InstanceGroups.storedOwner(g))
        assertEquals(500L, g.createdAt)
        assertEquals(500L, InstanceGroups.storedUpdatedAt(g))
        assertEquals("agent-7", InstanceGroups.storedUpdatedBy(g))
        // Both members' logs carry the join note, and the
        // balancer manager was poked.
        assertEquals(
            listOf(
                "d1" to "joined instance group api (public port 19001), set by agent-7",
                "d2" to "joined instance group api (public port 19001), set by agent-7"
            ),
            rig.notes
        )
        assertEquals(1, rig.changedPokes)
        assertEquals(listOf(g), rig.groups)
    }

    @Test fun createSlugNeverCollidesWithADeploymentSlug() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "").copy(slug = "api")
            )
        )
        val g = done(
            rig.service.create(
                "api", 19001, listOf("d1"), main.first, main.second, now = 1L
            )
        )
        // The deployment keeps "api"; the group takes the
        // coded variant from the same slug space.
        assertTrue(InstanceGroups.storedSlug(g).startsWith("api-"))
    }

    @Test fun missingAndForeignDeploymentsAnswerIdentically() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-9"),
                deployment("d2", port = 18002, owner = "")
            )
        )
        val missing = refused(
            rig.service.create(
                "api", 19001, listOf("nope"), agent7.first, agent7.second
            )
        )
        val foreign = refused(
            rig.service.create(
                "api", 19001, listOf("d1"), agent7.first, agent7.second
            )
        )
        // A phone-owner deployment is foreign to an agent too.
        val phoneOwned = refused(
            rig.service.create(
                "api", 19001, listOf("d2"), agent7.first, agent7.second
            )
        )
        assertEquals("no such deployment", missing)
        assertEquals(missing, foreign)
        assertEquals(missing, phoneOwned)
        assertTrue(rig.groups.isEmpty())
        assertEquals(0, rig.changedPokes)
    }

    @Test fun softDeletedDeploymentsAnswerAsMissing() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7", deletedAt = 5L)
            )
        )
        assertEquals(
            "no such deployment",
            refused(
                rig.service.create(
                    "api", 19001, listOf("d1"), agent7.first, agent7.second
                )
            )
        )
    }

    @Test fun theMainAgentMayGroupAnyDeployment() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-9"),
                deployment("d2", port = 18002, owner = "")
            )
        )
        val g = done(
            rig.service.create(
                "api", 19001, listOf("d1", "d2"), main.first, main.second, now = 2L
            )
        )
        assertEquals("phoenix", InstanceGroups.storedOwner(g))
        assertEquals(listOf("d1", "d2"), InstanceGroups.storedInstances(g))
    }

    @Test fun createRefusesBadShapesBeforeTouchingAnything() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7"),
                deployment("d2", port = 0, owner = "agent-7")
            )
        )
        assertEquals(
            "bad group name",
            refused(rig.service.create("a b", 19001, listOf("d1"), agent7.first, agent7.second))
        )
        assertEquals(
            "bad public port",
            refused(
                rig.service.create(
                    "api", InstanceGroups.DESK_PORT, listOf("d1"),
                    agent7.first, agent7.second
                )
            )
        )
        assertEquals(
            "public port in use",
            refused(
                rig.service.create("api", 18001, listOf("d1"), agent7.first, agent7.second)
            )
        )
        assertEquals(
            "group needs at least one instance",
            refused(
                rig.service.create("api", 19001, emptyList(), agent7.first, agent7.second)
            )
        )
        assertEquals(
            "deployment has no port",
            refused(
                rig.service.create("api", 19001, listOf("d2"), agent7.first, agent7.second)
            )
        )
        assertTrue(rig.groups.isEmpty())
        assertEquals(0, rig.changedPokes)
        // A landed create then bars the name and the port for
        // the next one.
        done(rig.service.create("api", 19001, listOf("d1"), agent7.first, agent7.second))
        assertEquals(
            "group already exists",
            refused(
                rig.service.create("api", 19002, listOf("d1"), agent7.first, agent7.second)
            )
        )
        assertEquals(
            "public port in use",
            refused(
                rig.service.create("web", 19001, listOf("d1"), agent7.first, agent7.second)
            )
        )
    }

    // ---- Add and remove ----------------------------------------------

    @Test fun addInstanceRecordsTheChangeAndNotesTheLog() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7"),
                deployment("d2", port = 18002, owner = "agent-7")
            )
        )
        done(rig.service.create("api", 19001, listOf("d1"), agent7.first, agent7.second, now = 1L))
        rig.notes.clear()
        val g = done(
            rig.service.addInstance("api", "d2", agent7.first, agent7.second, now = 900L)
        )
        assertEquals(listOf("d1", "d2"), InstanceGroups.storedInstances(g))
        assertEquals(900L, InstanceGroups.storedUpdatedAt(g))
        assertEquals("agent-7", InstanceGroups.storedUpdatedBy(g))
        assertEquals(
            listOf("d2" to "joined instance group api (public port 19001), set by agent-7"),
            rig.notes
        )
        // Adding a standing member is a landed no-op: same
        // group, no new stamp, no second note.
        rig.notes.clear()
        val same = done(
            rig.service.addInstance("api", "d2", agent7.first, agent7.second, now = 950L)
        )
        assertEquals(900L, InstanceGroups.storedUpdatedAt(same))
        assertTrue(rig.notes.isEmpty())
    }

    @Test fun addInstanceGatesGroupAndDeploymentAlike() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7"),
                deployment("d2", port = 18002, owner = "agent-9")
            )
        )
        done(rig.service.create("api", 19001, listOf("d1"), agent7.first, agent7.second))
        // Missing group and another agent's group answer
        // identically.
        val missingGroup = refused(
            rig.service.addInstance("nope", "d1", agent7.first, agent7.second)
        )
        val foreignGroup = refused(
            rig.service.addInstance("api", "d1", agent9.first, agent9.second)
        )
        assertEquals("no such group", missingGroup)
        assertEquals(missingGroup, foreignGroup)
        // Another agent's deployment into one's own group is
        // the deployment answer.
        assertEquals(
            "no such deployment",
            refused(rig.service.addInstance("api", "d2", agent7.first, agent7.second))
        )
        assertEquals(
            listOf("d1"),
            InstanceGroups.storedInstances(rig.group("api"))
        )
    }

    @Test fun removeInstanceRecordsTheChangeAndNotesTheLog() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7"),
                deployment("d2", port = 18002, owner = "agent-7")
            )
        )
        done(
            rig.service.create(
                "api", 19001, listOf("d1", "d2"), agent7.first, agent7.second, now = 1L
            )
        )
        rig.notes.clear()
        val g = done(
            rig.service.removeInstance("api", "d1", agent7.first, agent7.second, now = 300L)
        )
        assertEquals(listOf("d2"), InstanceGroups.storedInstances(g))
        assertEquals(300L, InstanceGroups.storedUpdatedAt(g))
        assertEquals(
            listOf("d1" to "removed from instance group api (public port 19001) by agent-7"),
            rig.notes
        )
        // A non-member cannot be removed.
        assertEquals(
            "not an instance of this group",
            refused(
                rig.service.removeInstance("api", "d1", agent7.first, agent7.second)
            )
        )
        // The group gate applies to removals too.
        assertEquals(
            "no such group",
            refused(
                rig.service.removeInstance("api", "d2", agent9.first, agent9.second)
            )
        )
    }

    // ---- Delete --------------------------------------------------------

    @Test fun deleteGroupRemovesTheRecordAndNotesEveryMember() {
        val rig = Rig(
            mutableListOf(
                deployment("d1", port = 18001, owner = "agent-7"),
                deployment("d2", port = 18002, owner = "agent-7")
            )
        )
        done(
            rig.service.create(
                "api", 19001, listOf("d1", "d2"), agent7.first, agent7.second, now = 1L
            )
        )
        rig.notes.clear()
        // Another agent cannot delete it, and learns nothing.
        assertEquals(
            "no such group",
            refused(rig.service.deleteGroup("api", agent9.first, agent9.second))
        )
        assertEquals(1, rig.groups.size)
        val g = done(rig.service.deleteGroup("api", agent7.first, agent7.second))
        assertEquals("api", g.name)
        assertTrue(rig.groups.isEmpty())
        assertEquals(
            listOf(
                "d1" to "instance group api (public port 19001) deleted by agent-7",
                "d2" to "instance group api (public port 19001) deleted by agent-7"
            ),
            rig.notes
        )
        // Deleting a group that is gone answers as missing.
        assertEquals(
            "no such group",
            refused(rig.service.deleteGroup("api", agent7.first, agent7.second))
        )
    }
}
