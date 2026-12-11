package com.novainc.agt.mesh

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.novainc.agt.pc.PcNodeClient

/**
 * The phone mesh door to every paired computer. Calls ride the
 * existing sealed pair roads through the paired computer client,
 * cord, WiFi and the internet fallback alike, exactly as every
 * other computer call does. No new socket stands here and no
 * road learns anything from a mesh body, because the pair seal
 * already covers it.
 *
 * A hello greets one paired computer as a mesh peer and records
 * it in the family registry under its fingerprint, so each AGT
 * the phone is paired with joins the record by its own key.
 * Greeting every paired computer is one call, and one computer
 * asleep never blocks the greeting of the rest.
 */
class MeshClient(
    private val pc: PcNodeClient,
    private val store: MeshStore,
    private val phoneName: String,
    /** Socket free proof seam. When set, one mesh call hands
     * its computer name, method and params here instead of
     * riding the sealed pair road. Production leaves this
     * empty and the pair road stands. */
    internal val rpcOverride:
        ((String, String, JsonObject) -> JsonObject)? = null
) {

    /** This phone as the mesh record names it. */
    fun selfJson(): JsonObject {
        val family = store.family()
        return JsonObject().apply {
            addProperty("meshId", store.fingerprint())
            addProperty("fingerprint", store.fingerprintWords())
            addProperty("publicKey", store.publicKeyBase64())
            addProperty("name", phoneName)
            addProperty("kind", "phone")
            addProperty("trust", "family")
            addProperty("protocolVersion", MeshProtocol.VERSION)
            val kinds = JsonArray()
            for (kind in MeshProtocol.KINDS) kinds.add(kind)
            add("kinds", kinds)
            val trustLevels = JsonArray()
            for (trust in MeshProtocol.TRUST_LEVELS) {
                trustLevels.add(trust)
            }
            add("trustLevels", trustLevels)
            val capabilities = JsonArray()
            for (capability in MeshProtocol.CAPABILITIES) {
                capabilities.add(capability)
            }
            add("capabilities", capabilities)
            add("family", JsonObject().apply {
                addProperty("id", family.id)
                addProperty("name", family.name)
            })
            addProperty(
                "words",
                "AGT itself has Mesh. This phone speaks mesh " +
                    "version one over the existing sealed pair " +
                    "channel. The envelope signature proves the " +
                    "sender and the sequence number refuses " +
                    "replays."
            )
        }
    }

    /** The whole local family record: this phone, its family,
     * every greeted peer, and every paired computer with the
     * peer it greeted as or the honest words that it has not
     * been greeted yet. Nothing here is invented. */
    fun localRecord(): JsonObject {
        val family = store.family()
        val peers = store.peers()
        val computers = pc.computers()
        val peerArray = JsonArray()
        for (peer in peers) peerArray.add(peer.toJson())
        val computerArray = JsonArray()
        for (computer in computers) {
            val peer = peers.firstOrNull {
                it.computerId == computer.id
            } ?: peers.firstOrNull {
                it.computerName.equals(computer.name, true)
            }
            computerArray.add(JsonObject().apply {
                addProperty("id", computer.id)
                addProperty("name", computer.name)
                addProperty("state", computer.state)
                addProperty("selected", computer.selected)
                addProperty("greeted", peer != null)
                if (peer != null) {
                    addProperty("meshId", peer.fingerprint)
                    addProperty("trust", peer.trust)
                    addProperty(
                        "remoteTrustOfSelf", peer.remoteTrustOfSelf
                    )
                }
                addProperty(
                    "words",
                    if (peer != null) {
                        "Paired and greeted. This computer stands " +
                            "in the family record under its own " +
                            "fingerprint."
                    } else {
                        "Paired, but not greeted as a mesh peer " +
                            "yet. A hello records it under its " +
                            "own fingerprint."
                    }
                )
            })
        }
        return JsonObject().apply {
            addProperty("protocolVersion", MeshProtocol.VERSION)
            add("self", selfJson())
            add("family", JsonObject().apply {
                addProperty("id", family.id)
                addProperty("name", family.name)
                addProperty("standalone", computers.isEmpty())
                addProperty(
                    "words",
                    when {
                        computers.isEmpty() ->
                            "This phone stands alone for now. " +
                                "Pair a computer and greet it, " +
                                "and the family forms with " +
                                "nothing rebuilt and nothing lost."
                        peers.isEmpty() ->
                            "Computers are paired. Greet each " +
                                "one and it joins this record " +
                                "under its own fingerprint."
                        else ->
                            "Every node here is real. No sample " +
                                "node stands in this record."
                    }
                )
            })
            add("peers", peerArray)
            add("computers", computerArray)
            addProperty("peerCount", peers.size)
            addProperty("computerCount", computers.size)
        }
    }

    private fun call(
        computer: String, method: String, params: JsonObject
    ): JsonObject {
        val named = computer.trim()
        rpcOverride?.let { return it(named, method, params) }
        return if (named.isEmpty()) {
            pc.rpc(method, params)
        } else {
            pc.rpcTo(named, method, params)
        }
    }

    private fun computerFor(computer: String): Pair<String, String> {
        val named = computer.trim()
        val computers = pc.computers()
        val found = if (named.isEmpty()) {
            computers.firstOrNull { it.selected }
                ?: computers.firstOrNull()
        } else {
            computers.firstOrNull { it.id == named }
                ?: computers.firstOrNull {
                    it.name.equals(named, ignoreCase = true)
                }
        }
        return (found?.id ?: "") to (found?.name ?: named)
    }

    /** Greet one paired computer and record it as a mesh peer.
     * The answer must name a fingerprint that truly matches the
     * key it carries, or nothing is recorded. */
    fun hello(computer: String = ""): JsonObject {
        val params = JsonObject().apply {
            addProperty("meshId", store.fingerprint())
            addProperty("publicKey", store.publicKeyBase64())
            addProperty("name", phoneName)
            addProperty("kind", "phone")
            addProperty("protocolVersion", MeshProtocol.VERSION)
        }
        val answer = call(computer, "mesh.hello", params)
        val version = try {
            answer.get("protocolVersion")?.asInt ?: 0
        } catch (e: Exception) {
            0
        }
        if (version != MeshProtocol.VERSION) {
            throw MeshException(
                "That computer speaks mesh version " + version +
                    " and this phone speaks version " +
                    MeshProtocol.VERSION +
                    ". Nothing was recorded."
            )
        }
        val meshId = answer.text("meshId")
        val publicKey = answer.text("publicKey")
        val rawKey = MeshProtocol.decode64(publicKey)
        if (meshId.isBlank() || rawKey == null ||
            rawKey.size != 32 ||
            MeshProtocol.fingerprint(rawKey) != meshId
        ) {
            throw MeshException(
                "That computer answered, but its mesh name does " +
                    "not match its key. Nothing was recorded."
            )
        }
        val (computerId, computerName) = computerFor(computer)
        val familyObj = answer.get("family")
        val family = if (familyObj != null &&
            familyObj.isJsonObject
        ) {
            familyObj.asJsonObject
        } else {
            JsonObject()
        }
        val peer = store.recordPeer(
            MeshPeer(
                fingerprint = meshId,
                name = answer.text("name")
                    .ifEmpty { computerName }
                    .ifEmpty { "A mesh computer" },
                kind = "computer",
                publicKey = publicKey,
                trust = "family",
                computerId = computerId,
                computerName = computerName,
                familyId = family.text("id"),
                familyName = family.text("name"),
                protocolVersion = version,
                lastSeenMs = System.currentTimeMillis()
            )
        )
        return JsonObject().apply {
            add("peer", peer.toJson())
            add("self", selfJson())
            add("answer", answer)
            addProperty(
                "words",
                peer.name + " stands in the family record under " +
                    "its own fingerprint, trust " + peer.trust +
                    ". The greeting rode the sealed pair road."
            )
        }
    }

    /** Greet every paired computer, one by one. One asleep
     * computer is named plainly and never blocks the rest. */
    fun greetAll(): JsonObject {
        val computers = pc.computers()
        val results = JsonArray()
        var greeted = 0
        for (computer in computers) {
            try {
                val answer = hello(computer.name)
                greeted += 1
                results.add(JsonObject().apply {
                    addProperty("computer", computer.name)
                    addProperty("greeted", true)
                    add("peer", answer.get("peer"))
                })
            } catch (e: Exception) {
                results.add(JsonObject().apply {
                    addProperty("computer", computer.name)
                    addProperty("greeted", false)
                    addProperty(
                        "words",
                        (e.message
                            ?: "That computer did not answer.")
                            .take(300)
                    )
                })
            }
        }
        return JsonObject().apply {
            add("results", results)
            addProperty("greeted", greeted)
            addProperty("computers", computers.size)
            add("record", localRecord())
            addProperty(
                "words",
                when {
                    computers.isEmpty() ->
                        "No computer is paired yet, so there " +
                            "is no peer to greet. This phone " +
                            "stands in its family alone and " +
                            "ready."
                    greeted == computers.size ->
                        "Every paired computer was greeted " +
                            "and stands in the family record " +
                            "under its own fingerprint."
                    else ->
                        greeted.toString() + " of " +
                            computers.size +
                            " paired computers were greeted. " +
                            "The rest are named above with " +
                            "the because."
                }
            )
        }
    }

    /** Ask one paired computer for its family snapshot, with
     * this phone record standing beside the answer. */
    fun family(computer: String = ""): JsonObject {
        val answer = call(computer, "mesh.family", JsonObject())
        return JsonObject().apply {
            add("answer", answer)
            add("record", localRecord())
        }
    }

    fun workloadDeclare(
        computer: String, params: JsonObject
    ): JsonObject = call(computer, "mesh.workload.declare", params)

    fun workloadMove(
        computer: String, params: JsonObject
    ): JsonObject = call(computer, "mesh.workload.move", params)

    /** Set the trust one paired computer holds for this phone.
     * The word it answers with is noted on the peer record,
     * apart from the trust this phone holds for it. */
    fun trustSet(computer: String, trust: String): JsonObject {
        val clean = trust.trim().lowercase()
        if (!MeshProtocol.validTrust(clean)) {
            throw MeshException(
                "Trust stands as family, trusted or guest. " +
                    "Nothing changed."
            )
        }
        val answer = call(
            computer, "mesh.trust.set",
            JsonObject().apply { addProperty("trust", clean) }
        )
        val peer = store.peerForComputer(
            computer.ifBlank { computerFor(computer).second }
        )
        if (peer != null) {
            store.noteRemoteTrust(peer.fingerprint, clean)
        }
        return JsonObject().apply {
            add("answer", answer)
            addProperty("remoteTrustOfSelf", clean)
            addProperty(
                "words",
                "That computer now holds this phone as " + clean +
                    " in its family record."
            )
        }
    }

    /** Sign one hello envelope from this phone and ask the
     * paired computer to verify it. The peer is greeted first
     * when the record does not know it yet, so the envelope is
     * always addressed to a real fingerprint. */
    fun envelopeVerify(computer: String = ""): JsonObject {
        var peer = store.peerForComputer(
            computer.ifBlank { computerFor(computer).second }
        )
        if (peer == null) {
            hello(computer)
            peer = store.peerForComputer(
                computer.ifBlank { computerFor(computer).second }
            )
        }
        val target = peer ?: throw MeshException(
            "That computer could not be greeted, so there is " +
                "no fingerprint to address the envelope to. " +
                "Nothing was signed."
        )
        val body = JsonObject().apply {
            addProperty("name", phoneName)
            addProperty("kind", "phone")
            addProperty("meshId", store.fingerprint())
            addProperty("publicKey", store.publicKeyBase64())
            addProperty(
                "words",
                "Hello from the phone. This envelope proves " +
                    "which node spoke."
            )
        }
        val envelope = store.signNext(
            "hello", target.fingerprint, body
        )
        val answer = call(
            computer, "mesh.envelope.verify",
            JsonObject().apply {
                add("envelope", envelope.toJson())
            }
        )
        return JsonObject().apply {
            add("answer", answer)
            add("envelope", envelope.toJson())
            add("peer", target.toJson())
            addProperty(
                "words",
                "The signed hello envelope was verified by " +
                    target.name +
                    ". Its sequence number now stands recorded " +
                    "there, so the same envelope can never " +
                    "run twice."
            )
        }
    }

    /** Judge one envelope that arrived here. The signature and
     * the replay guard decide proof. The peer registry decides
     * standing: a sound envelope from an unknown node is proven
     * but not accepted into the family, and a guest runs
     * nothing for the family. */
    fun verifyIncoming(envelopeJson: JsonObject): JsonObject {
        val envelope = MeshEnvelope.fromJson(envelopeJson)
        val refusal = store.verifyAndRecord(envelope)
        if (refusal != null) {
            return JsonObject().apply {
                addProperty("verified", false)
                addProperty("accepted", false)
                addProperty("kind", envelope.kind)
                addProperty("from", envelope.from)
                addProperty("words", refusal)
            }
        }
        val peer = store.peer(envelope.from)
        val accepted = peer != null && peer.trust != "guest"
        return JsonObject().apply {
            addProperty("verified", true)
            addProperty("accepted", accepted)
            addProperty("kind", envelope.kind)
            addProperty("from", envelope.from)
            addProperty("to", envelope.to)
            addProperty("seq", envelope.seq)
            addProperty("knownPeer", peer != null)
            if (peer != null) {
                add("peer", peer.toJson())
            }
            addProperty(
                "words",
                when {
                    peer == null ->
                        "The signature holds and the sequence " +
                            "number is fresh, but this sender " +
                            "is not known in the family " +
                            "record, so nothing ran for it. " +
                            "Greet it through a paired road " +
                            "first."
                    peer.trust == "guest" ->
                        "The signature holds, but " + peer.name +
                            " stands as guest and a guest " +
                            "runs nothing for the family."
                    else ->
                        "The signature holds, the sequence " +
                            "number is fresh, and " + peer.name +
                            " stands as " + peer.trust +
                            " in this family."
                }
            )
        }
    }

    private fun JsonObject.text(key: String): String = try {
        val value = get(key)
        if (value != null && value.isJsonPrimitive) {
            value.asString
        } else {
            ""
        }
    } catch (e: Exception) {
        ""
    }
}
