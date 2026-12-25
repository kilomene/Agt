package com.novainc.agt.mesh

/**
 * The seam between the family pairing screens and the mesh core.
 *
 * The screens know only this port. They ask it who this node is,
 * they hand it bytes to sign with the node private key, and
 * after the owner confirms a trust level they hand it the peer
 * that passed [MeshPairingPayload.validate]. The standing
 * implementation is [CoreMeshPairingPort], which reads identity
 * and family from the one mesh core record and lands a
 * confirmed peer in the same registry a greeted computer lands
 * in. Nothing here talks to any outside service.
 */

/** Who this node is, as the pairing screens may know it. */
data class OwnFamilyIdentity(
    /** Empty while this phone has no family yet. */
    val familyId: String,
    val nodeName: String,
    val publicKey: ByteArray,
    val fingerprint: String,
    val endpoint: String = "",
    val appVersion: String = "",
    val deviceId: String = "",
    val capabilities: List<String> = emptyList()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OwnFamilyIdentity) return false
        return familyId == other.familyId &&
            nodeName == other.nodeName &&
            publicKey.contentEquals(other.publicKey) &&
            fingerprint == other.fingerprint &&
            endpoint == other.endpoint &&
            appVersion == other.appVersion &&
            deviceId == other.deviceId &&
            capabilities == other.capabilities
    }

    override fun hashCode(): Int {
        var r = familyId.hashCode()
        r = 31 * r + nodeName.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + fingerprint.hashCode()
        r = 31 * r + endpoint.hashCode()
        r = 31 * r + appVersion.hashCode()
        r = 31 * r + deviceId.hashCode()
        r = 31 * r + capabilities.hashCode()
        return r
    }
}

/** One peer the owner confirmed, as the pairing screens show it. */
data class JoinedPeer(
    val nodeId: String,
    val nodeName: String,
    val fingerprint: String,
    val publicKey: String,
    val trust: MeshTrustLevel,
    val confirmedAt: Long
)

/** The plain outcome of a confirmed join. */
data class JoinOutcome(
    val saved: Boolean,
    val message: String
)

interface MeshPairingPort {
    fun ownIdentity(): OwnFamilyIdentity

    /** Sign with the node private key. The key itself never
     * crosses this seam. */
    fun sign(bytes: ByteArray): ByteArray

    /** Record a peer the owner confirmed at [trust]. Called
     * only from the confirm tap, never from scanning alone. */
    fun joinPeer(
        peer: MeshPairingPayload.Peer,
        trust: MeshTrustLevel
    ): JoinOutcome

    /** True when this phone already stands in a family with
     * peers, so a code from another family is refused. A fresh
     * phone adopts the family it scans on owner confirm. */
    fun familyEstablished(): Boolean = false

    /** Adopt the family an accepted Join fleet enrollment
     * names, so the mesh record and the issued family stand
     * as one family. False when this phone already stands in
     * another family with peers. Nothing is silently moved. */
    fun adoptFamily(familyId: String): Boolean = false

    /** Remember one shown code nonce hash for the mutual hello. */
    fun rememberShownCode(nonce: String, expiresAtMs: Long) {}

    /** Peers confirmed on this phone so far, newest first. */
    fun peers(): List<JoinedPeer>
}
