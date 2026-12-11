package com.novainc.agt.mesh

/**
 * The mesh core standing behind the family pairing screens.
 * Identity, family and the peer registry all read from the one
 * core record, so a peer the owner confirms on screen lands in
 * the same registry a greeted computer lands in, under the same
 * fingerprint and trust words. Joining still waits for the
 * owner confirm tap. Scanning alone joins nothing, here as
 * everywhere.
 */
class CoreMeshPairingPort(
    private val store: MeshStore,
    private val phoneName: String
) : MeshPairingPort {

    override fun ownIdentity(): OwnFamilyIdentity {
        val family = store.family()
        return OwnFamilyIdentity(
            familyId = family.id,
            nodeName = phoneName,
            publicKey = store.publicKeyBytes(),
            fingerprint = store.fingerprint()
        )
    }

    override fun sign(bytes: ByteArray): ByteArray =
        store.signBytes(bytes)

    override fun joinPeer(
        peer: MeshPairingPayload.Peer,
        trust: MeshTrustLevel
    ): JoinOutcome {
        return try {
            val landed = store.recordPeer(
                MeshPeer(
                    fingerprint = peer.fingerprint,
                    name = peer.nodeName.ifBlank { "A mesh node" },
                    kind = "node",
                    publicKey = MeshProtocol.encode64(peer.publicKey),
                    trust = trust.wire,
                    familyId = peer.familyId,
                    lastSeenMs = System.currentTimeMillis()
                )
            )
            // The owner just picked this trust on screen, so it
            // stands over any earlier choice for this key.
            val settled = if (landed.trust == trust.wire) {
                landed
            } else {
                store.setPeerTrust(peer.fingerprint, trust.wire)
            }
            JoinOutcome(
                saved = true,
                message = settled.name + " stands in the family " +
                    "record at " + trust.title + " trust."
            )
        } catch (e: MeshException) {
            JoinOutcome(
                saved = false,
                message = (e.message
                    ?: "That peer could not be saved, so " +
                    "nothing joined.").take(300)
            )
        } catch (e: Exception) {
            JoinOutcome(
                saved = false,
                message = "That peer could not be saved on this " +
                    "phone, so nothing joined. Try again."
            )
        }
    }

    override fun peers(): List<JoinedPeer> =
        store.peers()
            .sortedByDescending { it.lastSeenMs }
            .map { peer ->
                JoinedPeer(
                    nodeId = MeshPairingPayload.nodeIdOf(
                        peer.fingerprint
                    ),
                    nodeName = peer.name,
                    fingerprint = peer.fingerprint,
                    publicKey = MeshPairingPayload.encodeBase64Url(
                        MeshProtocol.decode64(peer.publicKey)
                            ?: ByteArray(0)
                    ),
                    trust = MeshTrustLevel.fromWire(peer.trust)
                        ?: MeshTrustLevel.GUEST,
                    confirmedAt = peer.lastSeenMs
                )
            }
}
