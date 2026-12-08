package com.novainc.agt.deploy

import com.google.gson.Gson
import com.novainc.agt.core.InstanceGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Instance groups (deploy platform, item 12): the pure record
 * logic. Membership reads tolerate rows written before the
 * fields existed, transforms record every change with its time
 * and source, no-ops rewrite nothing, and the port discipline
 * refuses the desk's own port outright.
 */
class InstanceGroupsTest {

    private fun group(
        id: String = "g1",
        name: String = "api",
        slug: String = "api",
        publicPort: Int = 19001,
        instanceIds: List<String>? = listOf("d1", "d2"),
        owner: String? = "phoenix"
    ) = InstanceGroup(
        id = id, name = name, slug = slug, publicPort = publicPort,
        instanceIds = instanceIds, owner = owner
    )

    // ---- Storage and retrieval --------------------------------

    @Test fun storedInstancesReadsTheMembershipInOrder() {
        val g = group(instanceIds = listOf("d2", "d1", "d3"))
        assertEquals(listOf("d2", "d1", "d3"), InstanceGroups.storedInstances(g))
        assertTrue(InstanceGroups.isInstance(g, "d1"))
        assertFalse(InstanceGroups.isInstance(g, "d9"))
    }

    @Test fun aRowWrittenBeforeMembershipReadsAsEmpty() {
        // The pre-group row shape: no instanceIds, no slug, no
        // owner, no change stamps. Gson hydrates those as null,
        // and every read must come back as the empty behaviour.
        val json = """
            {"id":"old1","name":"old","publicPort":19002,"createdAt":42}
        """.trimIndent()
        val g = Gson().fromJson(json, InstanceGroup::class.java)
        assertEquals(emptyList<String>(), InstanceGroups.storedInstances(g))
        assertEquals("", InstanceGroups.storedSlug(g))
        assertEquals("", InstanceGroups.storedOwner(g))
        assertEquals(0L, InstanceGroups.storedUpdatedAt(g))
        assertEquals("", InstanceGroups.storedUpdatedBy(g))
    }

    @Test fun damagedMembershipReadsClean() {
        // Blank ids drop out and a duplicate collapses onto its
        // first place in the rotation, so a damaged row can
        // never make the balancer try one instance twice in a
        // single connection's pass.
        val g = group(instanceIds = listOf("d1", "", "d2", "d1", "  ", "d2"))
        assertEquals(listOf("d1", "d2"), InstanceGroups.storedInstances(g))
    }

    @Test fun groupsSurviveAGsonRoundTrip() {
        var g = group()
        g = InstanceGroups.withInstance(g, "d3", 777L, "agent-7")
        val gson = Gson()
        val back = gson.fromJson(gson.toJson(g), InstanceGroup::class.java)
        assertEquals(listOf("d1", "d2", "d3"), InstanceGroups.storedInstances(back))
        assertEquals("api", InstanceGroups.storedSlug(back))
        assertEquals("phoenix", InstanceGroups.storedOwner(back))
        assertEquals(777L, InstanceGroups.storedUpdatedAt(back))
        assertEquals("agent-7", InstanceGroups.storedUpdatedBy(back))
    }

    // ---- Membership transforms ---------------------------------

    @Test fun withInstanceAppendsAndRecordsTheChange() {
        val g = group()
        val updated = InstanceGroups.withInstance(g, "d3", 100L, "phoenix")
        assertEquals(listOf("d1", "d2", "d3"), InstanceGroups.storedInstances(updated))
        assertEquals(100L, InstanceGroups.storedUpdatedAt(updated))
        assertEquals("phoenix", InstanceGroups.storedUpdatedBy(updated))
        // The input row is untouched (pure transform).
        assertEquals(listOf("d1", "d2"), InstanceGroups.storedInstances(g))
    }

    @Test fun withInstanceForAMemberChangesNothing() {
        val g = group()
        val same = InstanceGroups.withInstance(g, "d1", 100L, "phoenix")
        assertEquals(g, same)
        assertEquals(0L, InstanceGroups.storedUpdatedAt(same))
    }

    @Test fun withoutInstanceRemovesAndRecordsTheChange() {
        val g = group()
        val updated = InstanceGroups.withoutInstance(g, "d1", 200L, "agent-7")
        assertEquals(listOf("d2"), InstanceGroups.storedInstances(updated))
        assertEquals(200L, InstanceGroups.storedUpdatedAt(updated))
        assertEquals("agent-7", InstanceGroups.storedUpdatedBy(updated))
    }

    @Test fun withoutInstanceForANonMemberChangesNothing() {
        val g = group()
        assertEquals(g, InstanceGroups.withoutInstance(g, "d9", 200L, "phoenix"))
    }

    // ---- Names and ports ----------------------------------------

    @Test fun groupNamesFollowTheLabelShape() {
        for (good in listOf("api", "api-2", "web_tier.1", "A", "x".repeat(64))) {
            assertTrue("name should be valid: [$good]", InstanceGroups.isValidName(good))
        }
        for (bad in listOf("", "a b", "../x", "a/b", "-lead", "a:b", "x".repeat(65))) {
            assertFalse("name should be invalid: [$bad]", InstanceGroups.isValidName(bad))
        }
    }

    @Test fun theDeskPortCanNeverBeAGroupPort() {
        assertFalse(InstanceGroups.isValidPort(InstanceGroups.DESK_PORT))
        assertFalse(InstanceGroups.isValidPort(0))
        assertFalse(InstanceGroups.isValidPort(-1))
        assertFalse(InstanceGroups.isValidPort(65536))
        assertTrue(InstanceGroups.isValidPort(8080))
        assertTrue(InstanceGroups.isValidPort(65535))
    }

    // ---- Log notes ------------------------------------------------

    @Test fun membershipNotesCarryNamePortAndSource() {
        val g = group()
        assertEquals(
            "joined instance group api (public port 19001), set by phoenix",
            InstanceGroups.joinedNote(g, "phoenix")
        )
        assertEquals(
            "removed from instance group api (public port 19001) by agent-7",
            InstanceGroups.leftNote(g, "agent-7")
        )
        assertEquals(
            "instance group api (public port 19001) deleted by phoenix",
            InstanceGroups.deletedNote(g, "phoenix")
        )
    }
}
