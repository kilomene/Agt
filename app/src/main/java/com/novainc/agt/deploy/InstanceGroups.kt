package com.novainc.agt.deploy

import com.novainc.agt.core.InstanceGroup

/**
 * Instance groups (deploy platform, item 12): several
 * deployments registered as instances of one service under one
 * group name and one public port, with a local balancer
 * forwarding each incoming connection to one running instance
 * in round robin.
 *
 * Everything here is pure: the stored-row reads, the membership
 * transforms and the port discipline are exercised directly in
 * tests, and the group service, the balancer manager and the
 * sync paths run exactly this code.
 *
 * The group record is the membership's home. A deployment does
 * not carry its group: one deployment may serve in more than
 * one group, and the group's own record (name, slug, public
 * port, ordered instance list, owner, change stamps) is the
 * single source a timeline reads.
 */
object InstanceGroups {

    /** The same name shape as environment profiles and vault
     * secrets: a short label of letters, digits, dot, dash and
     * underscore, never a path. A group name is also the base of
     * the group's slug, so it obeys the slug's discipline too. */
    private val NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{0,63}""")

    fun isValidName(name: String): Boolean = NAME.matches(name)

    /** The PocketBase desk's own loopback port (AgtConfig
     * DESK_BASE_URL): a group may never claim it, because the
     * balancer binding there would fight the desk for its port
     * and the desk is the channel every job arrives on. */
    const val DESK_PORT = 18090

    /** A public port a group may claim: a real TCP port, and
     * never the desk's. Collisions with deployment ports and
     * other groups' ports are the service's check, which needs
     * the stored rows; this is the shape check only. */
    fun isValidPort(port: Int): Boolean =
        port in 1..65535 && port != DESK_PORT

    /** The member deployment ids stored on a row, with the
     * established Gson tolerance: a row written before
     * membership existed reads back null, which means no
     * instances. Blank ids are dropped and duplicates collapse,
     * keeping the first occurrence's place in the rotation, so
     * a hand-edited or damaged row can never make the balancer
     * try the same instance twice in one connection's pass. */
    fun storedInstances(g: InstanceGroup): List<String> {
        val raw: List<String>? = g.instanceIds
        if (raw == null) return emptyList()
        val out = mutableListOf<String>()
        for (id in raw) {
            if (id.isNotBlank() && id !in out) out += id
        }
        return out
    }

    /** The group's slug stored on a row: empty on a row written
     * before the slug was recorded. */
    fun storedSlug(g: InstanceGroup): String {
        val raw: String? = g.slug
        return if (raw.isNullOrBlank()) "" else raw
    }

    /** The owning agent stored on a row, with the same Gson
     * tolerance as Deployment.owner: null or blank means the
     * phone owner. */
    fun storedOwner(g: InstanceGroup): String {
        val raw: String? = g.owner
        return if (raw.isNullOrBlank()) "" else raw
    }

    /** When the last membership change landed, epoch millis; 0
     * when none was ever recorded. */
    fun storedUpdatedAt(g: InstanceGroup): Long = g.updatedAt ?: 0L

    /** Who made the last membership change (a verified signer
     * id or a local source name); empty when none was
     * recorded. */
    fun storedUpdatedBy(g: InstanceGroup): String {
        val raw: String? = g.updatedBy
        return if (raw.isNullOrBlank()) "" else raw
    }

    /** True when the deployment is a member of the group. */
    fun isInstance(g: InstanceGroup, deploymentId: String): Boolean =
        deploymentId in storedInstances(g)

    /**
     * Add one instance to the group. Pure: the caller saves the
     * returned row. Adding an id that is already a member
     * returns the row unchanged (no new stamp: nothing
     * changed). A real add appends the id at the end of the
     * rotation and records the change (time and source), so
     * the timeline can show it later.
     */
    fun withInstance(
        g: InstanceGroup, deploymentId: String, now: Long, by: String
    ): InstanceGroup {
        val instances = storedInstances(g)
        if (deploymentId in instances) return g
        return g.copy(
            instanceIds = instances + deploymentId,
            updatedAt = now,
            updatedBy = by
        )
    }

    /**
     * Remove one instance from the group. Pure: the caller
     * saves the returned row. Removing an id that is not a
     * member returns the row unchanged. A real removal records
     * the change (time and source), like every other
     * membership change.
     */
    fun withoutInstance(
        g: InstanceGroup, deploymentId: String, now: Long, by: String
    ): InstanceGroup {
        val instances = storedInstances(g)
        if (deploymentId !in instances) return g
        return g.copy(
            instanceIds = instances - deploymentId,
            updatedAt = now,
            updatedBy = by
        )
    }

    /**
     * The one log line a membership change leaves on an
     * instance's own deployment log, built here so its shape is
     * provable in tests: it carries the group name, the public
     * port and the source, and nothing else (a group holds no
     * values that could need redaction).
     */
    fun joinedNote(g: InstanceGroup, by: String): String =
        "joined instance group ${g.name} (public port ${g.publicPort}), set by $by"

    fun leftNote(g: InstanceGroup, by: String): String =
        "removed from instance group ${g.name} (public port ${g.publicPort}) by $by"

    fun deletedNote(g: InstanceGroup, by: String): String =
        "instance group ${g.name} (public port ${g.publicPort}) deleted by $by"
}
