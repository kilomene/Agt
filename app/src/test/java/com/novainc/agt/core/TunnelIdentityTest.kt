package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The tunnel collision gate: a fresh Universal node must
 * never run the baked shared owner tunnel token or claim
 * its hostname. Only the redmi10c owner flavor may use
 * the shared identity, and a node own activated identity
 * wins in every flavor.
 */
class TunnelIdentityTest {

    private val sharedToken = "shared-owner-token"
    private val sharedHostname = "termux.novamail.store"
    private val nodeHostname = "agt-0123456789ab.novamail.store"

    private fun isNodeHostname(hostname: String?): Boolean =
        hostname != null &&
            Regex("^agt-[0-9a-f]{12,60}\\.novamail\\.store$").matches(hostname) &&
            hostname != sharedHostname

    @Test
    fun universalFreshNodeGetsNoSharedToken() {
        assertEquals(
            "",
            TunnelIdentity.token(
                nodeToken = null,
                sharedToken = sharedToken,
                flavorName = BuildGuard.FLAVOR_UNIVERSAL
            )
        )
        assertEquals(
            "",
            TunnelIdentity.token(
                nodeToken = "  ",
                sharedToken = sharedToken,
                flavorName = BuildGuard.FLAVOR_UNIVERSAL
            )
        )
        // Unknown flavors are not the owner flavor either.
        assertEquals(
            "",
            TunnelIdentity.token(null, sharedToken, "something-else")
        )
    }

    @Test
    fun redmiOwnerFlavorKeepsSharedTokenFallback() {
        assertEquals(
            sharedToken,
            TunnelIdentity.token(
                nodeToken = null,
                sharedToken = sharedToken,
                flavorName = BuildGuard.FLAVOR_REDMI10C
            )
        )
    }

    @Test
    fun nodeOwnTokenWinsInEveryFlavor() {
        assertEquals(
            "node-token",
            TunnelIdentity.token(
                "node-token", sharedToken,
                BuildGuard.FLAVOR_UNIVERSAL
            )
        )
        assertEquals(
            "node-token",
            TunnelIdentity.token(
                "node-token", sharedToken,
                BuildGuard.FLAVOR_REDMI10C
            )
        )
    }

    @Test
    fun universalFreshNodeGetsNoSharedHostname() {
        assertEquals(
            "",
            TunnelIdentity.hostname(
                nodeHostname = null,
                sharedHostname = sharedHostname,
                flavorName = BuildGuard.FLAVOR_UNIVERSAL,
                isNodeHostname = ::isNodeHostname
            )
        )
        // A stored shared hostname is not a node hostname
        // and must not pass the validator on Universal.
        assertEquals(
            "",
            TunnelIdentity.hostname(
                nodeHostname = sharedHostname,
                sharedHostname = sharedHostname,
                flavorName = BuildGuard.FLAVOR_UNIVERSAL,
                isNodeHostname = ::isNodeHostname
            )
        )
    }

    @Test
    fun redmiOwnerFlavorKeepsSharedHostnameFallback() {
        assertEquals(
            sharedHostname,
            TunnelIdentity.hostname(
                nodeHostname = null,
                sharedHostname = sharedHostname,
                flavorName = BuildGuard.FLAVOR_REDMI10C,
                isNodeHostname = ::isNodeHostname
            )
        )
    }

    @Test
    fun nodeOwnHostnameWinsInEveryFlavor() {
        assertEquals(
            nodeHostname,
            TunnelIdentity.hostname(
                nodeHostname, sharedHostname,
                BuildGuard.FLAVOR_UNIVERSAL, ::isNodeHostname
            )
        )
        assertEquals(
            nodeHostname,
            TunnelIdentity.hostname(
                nodeHostname, sharedHostname,
                BuildGuard.FLAVOR_REDMI10C, ::isNodeHostname
            )
        )
    }

    @Test
    fun waitingDetailNamesPairingAndRefusesBorrowedTunnel() {
        assertEquals(
            "Waiting to join the fleet. Open Join fleet on this " +
                "phone, show its code to the mother phone, then " +
                "scan back the one time enrollment code made " +
                "only for this phone. It then gets its own " +
                "tunnel and address. It will not use the mother " +
                "phone tunnel or address.",
            TunnelIdentity.WAITING_DETAIL
        )
    }
}
