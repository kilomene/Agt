package com.novainc.agt.core

/**
 * Which tunnel identity this node may run as. Pure logic,
 * unit tested off device.
 *
 * The baked TUNNEL_TOKEN and TUNNEL_HOSTNAME are the owner
 * Redmi tunnel identity and its routes. A fresh Universal
 * node must never run as that tunnel: two phones on one
 * tunnel identity collide on the same routes. So the shared
 * token and hostname are usable only in the redmi10c owner
 * flavor. Every other flavor runs only the token and
 * hostname activation issued to this node itself, and until
 * activation lands the answer is empty and the tunnel leg
 * waits in plain words. It never borrows another phone
 * tunnel to look connected.
 */
object TunnelIdentity {

    /** Plain waiting state for a node with no tunnel of its
     * own yet. The next step is pairing, named exactly. */
    const val WAITING_DETAIL =
        "Waiting to join the fleet. Open Join fleet on this " +
            "phone, show its code to the mother phone, then " +
            "scan back the one time enrollment code made " +
            "only for this phone. It then gets its own " +
            "tunnel and address. It will not use the mother " +
            "phone tunnel or address."

    /**
     * The tunnel token this node may run: its own activated
     * token when present, else the baked shared token only
     * in the redmi10c owner flavor, else empty.
     */
    fun token(
        nodeToken: String?,
        sharedToken: String,
        flavorName: String
    ): String =
        nodeToken?.takeIf { it.isNotBlank() }
            ?: if (flavorName == BuildGuard.FLAVOR_REDMI10C) {
                sharedToken
            } else {
                ""
            }

    /**
     * The hostname this node may answer as: its own activated
     * node hostname when present and valid, else the shared
     * legacy hostname only in the redmi10c owner flavor,
     * else empty. Empty is a plain waiting state, never a
     * borrowed address.
     */
    fun hostname(
        nodeHostname: String?,
        sharedHostname: String,
        flavorName: String,
        isNodeHostname: (String?) -> Boolean
    ): String =
        nodeHostname?.takeIf { isNodeHostname(it) }
            ?: if (flavorName == BuildGuard.FLAVOR_REDMI10C) {
                sharedHostname
            } else {
                ""
            }
}
