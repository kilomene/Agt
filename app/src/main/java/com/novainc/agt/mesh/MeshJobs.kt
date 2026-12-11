package com.novainc.agt.mesh

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.novainc.agt.pc.PcApprovalRequired
import com.novainc.agt.pc.PcNodeException

/**
 * The mesh job kinds, in the same shape as the paired computer
 * job kinds. The main only gate stands in the job engine before
 * this is ever called. Payloads are validated here, every
 * answer is bounded, and a refusal reads in plain words with a
 * stable error word beside it. No dashboard surface stands
 * here. The job road is the door.
 */
class MeshJobs(
    private val client: MeshClient,
    private val store: MeshStore
) {

    fun job(kind: String, payload: JsonObject): JsonObject {
        return try {
            when (kind) {
                "mesh_identity" -> JsonObject().apply {
                    add("self", client.selfJson())
                    add("record", client.localRecord())
                }
                "mesh_hello" ->
                    bound(client.hello(payload.text("computer")))
                        as JsonObject
                "mesh_greet_all" ->
                    bound(client.greetAll()) as JsonObject
                "mesh_family" -> {
                    if (payload.text("computer").isBlank() &&
                        payload.text("scope") == "local"
                    ) {
                        client.localRecord()
                    } else {
                        bound(
                            client.family(payload.text("computer"))
                        ) as JsonObject
                    }
                }
                "mesh_peers" -> client.localRecord()
                "mesh_peer_trust" -> {
                    val trust = payload.text("trust")
                    if (trust.isBlank()) {
                        return fail("trust is required")
                    }
                    val fingerprint = payload.text("fingerprint")
                        .ifEmpty { payload.text("meshId") }
                    val peer = when {
                        fingerprint.isNotBlank() ->
                            store.peer(fingerprint)
                        payload.text("computer").isNotBlank() ->
                            store.peerForComputer(
                                payload.text("computer")
                            )
                        else -> null
                    } ?: return fail(
                        "Name a known peer by fingerprint or by " +
                            "its paired computer. Nothing changed."
                    )
                    val landed = store.setPeerTrust(
                        peer.fingerprint, trust
                    )
                    JsonObject().apply {
                        add("peer", landed.toJson())
                        addProperty(
                            "words",
                            landed.name + " now stands as " +
                                landed.trust +
                                " in this phone family record." +
                                if (landed.trust == "guest") {
                                    " A guest runs nothing for " +
                                        "the family."
                                } else {
                                    ""
                                }
                        )
                    }
                }
                "mesh_family_name" -> {
                    val name = payload.text("name")
                    if (name.isBlank()) {
                        return fail("name is required")
                    }
                    val family = store.setFamilyName(name)
                    JsonObject().apply {
                        add("family", JsonObject().apply {
                            addProperty("id", family.id)
                            addProperty("name", family.name)
                        })
                        addProperty(
                            "words",
                            "The family now stands as " +
                                family.name + "."
                        )
                    }
                }
                "mesh_workload_declare" -> {
                    if (payload.text("id").isBlank()) {
                        return fail("id is required")
                    }
                    if (payload.text("name").isBlank()) {
                        return fail("name is required")
                    }
                    bound(
                        client.workloadDeclare(
                            payload.text("computer"),
                            params(
                                payload, "id", "name", "kind",
                                "memoryBytes", "cores", "copies",
                                "placedNodeId", "nodeId", "words"
                            )
                        )
                    ) as JsonObject
                }
                "mesh_workload_move" -> {
                    val workload = payload.text("workloadId")
                        .ifEmpty { payload.text("id") }
                    if (workload.isBlank()) {
                        return fail("workloadId is required")
                    }
                    val target = payload.text("toNodeId")
                        .ifEmpty { payload.text("nodeId") }
                        .ifEmpty { payload.text("to") }
                    if (target.isBlank()) {
                        return fail("toNodeId is required")
                    }
                    bound(
                        client.workloadMove(
                            payload.text("computer"),
                            params(
                                payload, "workloadId", "id",
                                "toNodeId", "nodeId", "to"
                            )
                        )
                    ) as JsonObject
                }
                "mesh_trust_set" -> {
                    val trust = payload.text("trust")
                    if (trust.isBlank()) {
                        return fail("trust is required")
                    }
                    bound(
                        client.trustSet(
                            payload.text("computer"), trust
                        )
                    ) as JsonObject
                }
                "mesh_envelope_verify" ->
                    bound(
                        client.envelopeVerify(
                            payload.text("computer")
                        )
                    ) as JsonObject
                "mesh_envelope_check" -> {
                    val envelope = payload.get("envelope")
                    if (envelope == null ||
                        !envelope.isJsonObject
                    ) {
                        return fail("envelope is required")
                    }
                    client.verifyIncoming(envelope.asJsonObject)
                }
                else -> fail("unknown mesh job kind")
            }
        } catch (e: PcApprovalRequired) {
            JsonObject().apply {
                addProperty("error", "approval_required")
                add("approval", bound(e.approval))
            }
        } catch (e: PcNodeException) {
            JsonObject().apply {
                addProperty("error", e.code)
                addProperty("message", (e.message ?: "").take(400))
            }
        } catch (e: MeshException) {
            JsonObject().apply {
                addProperty("error", "mesh_refused")
                addProperty("message", (e.message ?: "").take(400))
            }
        } catch (e: Exception) {
            fail("The mesh job failed.")
        }
    }

    private fun params(
        payload: JsonObject, vararg keys: String
    ): JsonObject {
        val out = JsonObject()
        for (key in keys) {
            val value = payload.get(key)
            if (value != null && !value.isJsonNull) {
                out.add(key, value.deepCopy())
            }
        }
        return out
    }

    private fun fail(message: String): JsonObject =
        JsonObject().apply {
            addProperty("error", message.take(300))
        }

    /** Bound one answer for the job road: long text is cut with
     * a marker, long lists are cut, and deep nesting stops.
     * Nothing unbounded rides back. */
    internal fun bound(
        element: JsonElement, depth: Int = 0
    ): JsonElement {
        return when {
            element.isJsonObject -> {
                val out = JsonObject()
                if (depth > 6) return out
                for ((key, value) in
                    element.asJsonObject.entrySet()) {
                    out.add(key, bound(value, depth + 1))
                }
                out
            }
            element.isJsonArray -> {
                val out = JsonArray()
                for (item in element.asJsonArray.take(200)) {
                    out.add(bound(item, depth + 1))
                }
                out
            }
            element.isJsonPrimitive &&
                element.asJsonPrimitive.isString -> {
                val text = element.asString
                if (text.length <= 60_000) {
                    element
                } else {
                    com.google.gson.JsonPrimitive(
                        text.take(60_000) +
                            "\n[cut here, the full answer was longer]"
                    )
                }
            }
            else -> element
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

    companion object {
        val JOB_KINDS = setOf(
            "mesh_identity", "mesh_hello", "mesh_greet_all",
            "mesh_family", "mesh_peers", "mesh_peer_trust",
            "mesh_family_name", "mesh_workload_declare",
            "mesh_workload_move", "mesh_trust_set",
            "mesh_envelope_verify", "mesh_envelope_check"
        )
    }
}
