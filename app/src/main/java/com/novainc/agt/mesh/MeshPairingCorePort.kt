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
    private val phoneName: String,
    private val endpoint: () -> String = { "" },
    private val appVersion: () -> String = { "" },
    private val deviceId: () -> String = { "" },
    private val afterJoin: (MeshPeer, String, String) -> Unit =
        { _, _, _ -> },
    /** True on the mother phone and on a phone activation
     * already seated in the family. Only those phones name a
     * family in the code they show. A fresh phone names no
     * family, because the family id its empty record invented
     * for itself is not the fleet family, and naming it made
     * an established mother refuse the fresh phone code as a
     * wrong family code, or adopt the invented family when
     * the mother held no peers yet. */
    private val familyAuthority: () -> Boolean = { false }
) : MeshPairingPort {

    override fun ownIdentity(): OwnFamilyIdentity {
        val family = store.family()
        val namesFamily = try {
            familyAuthority()
        } catch (e: Exception) {
            false
        } || store.familyEstablished()
        return OwnFamilyIdentity(
            familyId = if (namesFamily) family.id else "",
            nodeName = phoneName,
            publicKey = store.publicKeyBytes(),
            fingerprint = store.fingerprint(),
            endpoint = FleetProtocol.cleanEndpoint(endpoint()),
            appVersion = appVersion(),
            deviceId = deviceId(),
            capabilities = FleetProtocol.CAPABILITIES
        )
    }

    override fun sign(bytes: ByteArray): ByteArray =
        store.signBytes(bytes)

    override fun joinPeer(
        peer: MeshPairingPayload.Peer,
        trust: MeshTrustLevel
    ): JoinOutcome {
        return try {
            if (peer.familyId.isNotBlank() &&
                !store.adoptFamily(peer.familyId, store.family().name)
            ) {
                return JoinOutcome(
                    saved = false,
                    message = "This phone already stands in " +
                        "another family with paired devices, so " +
                        "it did not switch families. Nothing joined."
                )
            }
            val landed = store.recordPeer(
                MeshPeer(
                    fingerprint = peer.fingerprint,
                    name = peer.nodeName.ifBlank { "A mesh node" },
                    kind = "node",
                    publicKey = MeshProtocol.encode64(peer.publicKey),
                    trust = trust.wire,
                    familyId = peer.familyId.ifEmpty {
                        store.family().id
                    },
                    familyName = store.family().name,
                    lastSeenMs = System.currentTimeMillis(),
                    endpoint = peer.endpoint,
                    appVersion = peer.appVersion,
                    deviceId = peer.deviceId,
                    capabilities = peer.capabilities,
                    lastState = if (peer.endpoint.isBlank()) {
                        "Known, road not learned"
                    } else {
                        "Known, not reached yet"
                    }
                )
            )
            // The owner just picked this trust on screen, so it
            // stands over any earlier choice for this key.
            val settled = if (landed.trust == trust.wire) {
                landed
            } else {
                store.setPeerTrust(peer.fingerprint, trust.wire)
            }
            try {
                afterJoin(settled, peer.nonce, trust.wire)
            } catch (e: Exception) {
            }
            JoinOutcome(
                saved = true,
                message = settled.name + " stands in the family " +
                    "record at " + trust.title + " trust. " +
                    if (peer.endpoint.isBlank()) {
                        "Its fleet road is not learned yet. " +
                            "Scan a fresh code from that phone " +
                            "with the new build, or scan this " +
                            "phone code there."
                    } else {
                        "A signed fleet hello was sent to that " +
                            "phone. Open Fleet in the dashboard " +
                            "to see it answer and pick it there."
                    }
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

    override fun familyEstablished(): Boolean =
        store.familyEstablished()

    override fun adoptFamily(familyId: String): Boolean = try {
        store.adoptFamily(familyId, store.family().name)
    } catch (e: Exception) {
        false
    }

    override fun rememberShownCode(
        nonce: String,
        expiresAtMs: Long
    ) {
        store.rememberPairingNonce(nonce, expiresAtMs)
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
