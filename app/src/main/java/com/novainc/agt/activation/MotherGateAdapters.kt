package com.novainc.agt.activation

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.features.StrictJson
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Cloudflare management adapter for the mother gate office.
 *
 * This adapter speaks to the Cloudflare management API only to
 * discover the account and the novamail.store zone, ensure one
 * named Tunnel for one fleet node, set that tunnel ingress,
 * ensure its DNS CNAME, fetch its tunnel token, and delete that
 * tunnel on revoke. It never creates or calls a hosted code
 * service, never writes hosted key value storage, never adds a
 * route, and never creates an activation hostname. The only
 * hostname it manages is the joining node own hostname.
 *
 * DNS safety is strict. A record that already stands with a
 * different type, target or proxy state is left untouched and
 * setup fails in plain words. Revoke deletes the tunnel only.
 * The DNS record stands until the owner personally names an
 * exact deletion through a separate road.
 *
 * The limited Cloudflare token is read from the mother phone
 * vault through [secretProvider] for each operation. It is
 * never logged, never placed in an error and never returned.
 */
class CloudflareFleetProvisioner(
    private val secretProvider: (String) -> String?
) : FleetProvisioner {

    private class CloudflareFailure(
        val status: Int,
        message: String
    ) : RuntimeException(message)

    private data class AccountZone(
        val accountId: String,
        val zoneId: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun ensure(node: MotherGateNode): ProvisionedTunnel {
        requireOwnHostname(node)
        val token = cloudflareToken()
        val accountZone = discoverAccountZone(token)
        val tunnelName = tunnelName(node)
        var tunnelId = resolveTunnelId(
            token = token,
            accountId = accountZone.accountId,
            tunnelName = tunnelName,
            registryTunnelId = node.tunnelId
        )
        if (tunnelId == null) {
            val created = call(
                token = token,
                method = "POST",
                path = "accounts/${accountZone.accountId}/cfd_tunnel",
                body = JsonObject().apply {
                    addProperty("name", tunnelName)
                    addProperty("config_src", "cloudflare")
                },
                action = "tunnel creation"
            )
            tunnelId = resultObject(created, "tunnel creation")
                .stringValue("id")
                ?.takeIf { TUNNEL_ID.matches(it) }
                ?: throw plainFailure("tunnel creation")
        }
        val tunnelToken = fetchTunnelToken(
            token,
            accountZone.accountId,
            tunnelId
        )
        setIngress(token, accountZone.accountId, tunnelId, node.hostname)
        ensureDns(
            token = token,
            zoneId = accountZone.zoneId,
            hostname = node.hostname,
            tunnelId = tunnelId
        )
        return ProvisionedTunnel(
            tunnelId = tunnelId,
            token = tunnelToken
        )
    }

    override fun revoke(node: MotherGateNode) {
        requireOwnHostname(node)
        val token = cloudflareToken()
        val accountZone = discoverAccountZone(token)
        val tunnelName = tunnelName(node)
        val tunnelId = resolveTunnelId(
            token = token,
            accountId = accountZone.accountId,
            tunnelName = tunnelName,
            registryTunnelId = node.tunnelId
        ) ?: return

        // Ask live connectors to drop first when the API allows
        // it. Tunnel deletion below remains the deciding step,
        // and no DNS record is touched on this road.
        try {
            call(
                token = token,
                method = "DELETE",
                path = "accounts/${accountZone.accountId}" +
                    "/cfd_tunnel/$tunnelId/connections",
                body = null,
                action = "tunnel disconnect"
            )
        } catch (failure: CloudflareFailure) {
            // Disconnect is best effort only. Tunnel deletion
            // below is the deciding step and reports plainly.
        }
        try {
            call(
                token = token,
                method = "DELETE",
                path = "accounts/${accountZone.accountId}" +
                    "/cfd_tunnel/$tunnelId",
                body = null,
                action = "tunnel removal"
            )
        } catch (failure: CloudflareFailure) {
            if (failure.status != 404) throw failure
        }
    }

    private fun requireOwnHostname(node: MotherGateNode) {
        if (!NodeActivation.isFingerprint(node.fingerprint) ||
            !NodeActivation.isOwnNodeHostname(
                node.hostname,
                node.fingerprint
            )
        ) {
            throw IllegalStateException(
                "Fleet tunnel setup refused a hostname that does " +
                    "not belong to the joining phone."
            )
        }
        if (node.tunnelId != null &&
            !TUNNEL_ID.matches(node.tunnelId)
        ) {
            throw IllegalStateException(
                "Fleet tunnel setup refused a damaged tunnel record."
            )
        }
    }

    private fun tunnelName(node: MotherGateNode): String =
        "agt-node-" + NodeActivation.labelForFingerprint(
            node.fingerprint
        )

    private fun cloudflareToken(): String {
        val token = try {
            secretProvider(CLOUDFLARE_SECRET_NAME)
        } catch (failure: Exception) {
            null
        }?.trim()
        if (token.isNullOrBlank() || token.length > 4096 ||
            token.any { it.isWhitespace() }
        ) {
            throw IllegalStateException(
                "Cloudflare limited token is not saved on the " +
                    "mother phone."
            )
        }
        return token
    }

    private fun discoverAccountZone(token: String): AccountZone {
        val result = call(
            token = token,
            method = "GET",
            path = "zones",
            query = mapOf(
                "name" to ZONE_NAME,
                "status" to "active",
                "per_page" to "5"
            ),
            body = null,
            action = "zone discovery"
        )
        val zones = resultArray(result, "zone discovery")
        for (element in zones) {
            if (!element.isJsonObject) continue
            val zone = element.asJsonObject
            if (zone.stringValue("name") != ZONE_NAME) continue
            val zoneId = zone.stringValue("id")
                ?.takeIf { ACCOUNT_ZONE_ID.matches(it) }
                ?: continue
            val account = zone.get("account")
                ?.takeIf { it.isJsonObject }?.asJsonObject
                ?: continue
            val accountId = account.stringValue("id")
                ?.takeIf { ACCOUNT_ZONE_ID.matches(it) }
                ?: continue
            return AccountZone(accountId = accountId, zoneId = zoneId)
        }
        throw IllegalStateException(
            "Cloudflare zone discovery could not find the fleet " +
                "domain with the saved limited token."
        )
    }

    private fun resolveTunnelId(
        token: String,
        accountId: String,
        tunnelName: String,
        registryTunnelId: String?
    ): String? {
        if (!registryTunnelId.isNullOrBlank()) {
            try {
                val result = call(
                    token = token,
                    method = "GET",
                    path = "accounts/$accountId/cfd_tunnel/" +
                        registryTunnelId,
                    body = null,
                    action = "tunnel lookup"
                )
                val tunnel = resultObject(result, "tunnel lookup")
                val foundId = tunnel.stringValue("id")
                val foundName = tunnel.stringValue("name")
                if (foundId != registryTunnelId ||
                    foundName != tunnelName ||
                    !tunnel.get("deleted_at").isNullOrMissing()
                ) {
                    throw IllegalStateException(
                        "Fleet tunnel setup refused a tunnel record " +
                            "that does not belong to the joining phone."
                    )
                }
                return registryTunnelId
            } catch (failure: CloudflareFailure) {
                if (failure.status != 404) throw failure
            }
        }
        val result = call(
            token = token,
            method = "GET",
            path = "accounts/$accountId/cfd_tunnel",
            query = mapOf(
                "name" to tunnelName,
                "is_deleted" to "false",
                "per_page" to "50"
            ),
            body = null,
            action = "tunnel lookup"
        )
        val matches = resultArray(result, "tunnel lookup")
            .filter { element ->
                element.isJsonObject &&
                    element.asJsonObject.stringValue("name") ==
                    tunnelName &&
                    element.asJsonObject.get("deleted_at")
                        .isNullOrMissing()
            }
            .mapNotNull { element ->
                element.asJsonObject.stringValue("id")
                    ?.takeIf { TUNNEL_ID.matches(it) }
            }
            .distinct()
        if (matches.size > 1) {
            throw IllegalStateException(
                "Fleet tunnel setup found more than one tunnel " +
                    "for the joining phone and changed nothing."
            )
        }
        return matches.firstOrNull()
    }

    private fun fetchTunnelToken(
        token: String,
        accountId: String,
        tunnelId: String
    ): String {
        val result = call(
            token = token,
            method = "GET",
            path = "accounts/$accountId/cfd_tunnel/$tunnelId/token",
            body = null,
            action = "tunnel token lookup"
        )
        if (!result.isJsonPrimitive ||
            !result.asJsonPrimitive.isString
        ) {
            throw plainFailure("tunnel token lookup")
        }
        val tunnelToken = result.asString.trim()
        if (tunnelToken.isBlank() || tunnelToken.length > 4096 ||
            tunnelToken.any { it.isWhitespace() }
        ) {
            throw plainFailure("tunnel token lookup")
        }
        return tunnelToken
    }

    private fun setIngress(
        token: String,
        accountId: String,
        tunnelId: String,
        hostname: String
    ) {
        val ingress = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("hostname", hostname)
                addProperty(
                    "path",
                    "^/(jobs|specs|telemetry)(/.*)?$"
                )
                addProperty(
                    "service",
                    "http://localhost:$INTAKE_PORT"
                )
            })
            add(JsonObject().apply {
                addProperty("hostname", hostname)
                addProperty(
                    "service",
                    "http://localhost:$DASHBOARD_PORT"
                )
            })
            add(JsonObject().apply {
                addProperty("service", "http_status:404")
            })
        }
        call(
            token = token,
            method = "PUT",
            path = "accounts/$accountId/cfd_tunnel/$tunnelId" +
                "/configurations",
            body = JsonObject().apply {
                add("config", JsonObject().apply {
                    add("ingress", ingress)
                })
            },
            action = "tunnel ingress setup"
        )
    }

    private fun ensureDns(
        token: String,
        zoneId: String,
        hostname: String,
        tunnelId: String
    ) {
        val target = "$tunnelId.cfargotunnel.com"
        val result = call(
            token = token,
            method = "GET",
            path = "zones/$zoneId/dns_records",
            query = mapOf(
                "name" to hostname,
                "per_page" to "50"
            ),
            body = null,
            action = "DNS lookup"
        )
        val records = resultArray(result, "DNS lookup")
            .filter { element ->
                element.isJsonObject &&
                    element.asJsonObject.stringValue("name") == hostname
            }
        if (records.isNotEmpty()) {
            val exact = records.size == 1 &&
                records[0].asJsonObject.let { record ->
                    record.stringValue("type") == "CNAME" &&
                        record.stringValue("content")
                            ?.trimEnd('.') == target &&
                        record.booleanValue("proxied") == true
                }
            if (exact) return
            throw IllegalStateException(
                "A different DNS record already stands for the " +
                    "joining phone hostname. It was left " +
                    "untouched."
            )
        }
        call(
            token = token,
            method = "POST",
            path = "zones/$zoneId/dns_records",
            body = JsonObject().apply {
                addProperty("type", "CNAME")
                addProperty("name", hostname)
                addProperty("content", target)
                addProperty("proxied", true)
                addProperty("ttl", 1)
            },
            action = "DNS record creation"
        )
    }

    private fun call(
        token: String,
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JsonObject?,
        action: String
    ): JsonElement {
        val urlBuilder: HttpUrl.Builder = API_BASE.toHttpUrl()
            .newBuilder()
            .addPathSegments(path)
        for ((name, value) in query) {
            urlBuilder.addQueryParameter(name, value)
        }
        val requestBuilder = Request.Builder()
            .url(urlBuilder.build())
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
        if (body != null) {
            requestBuilder.method(
                method,
                body.toString().toRequestBody(JSON_MEDIA_TYPE)
            )
        } else {
            requestBuilder.method(method, null)
        }
        val responseText: String
        val status: Int
        try {
            client.newCall(requestBuilder.build()).execute()
                .use { response ->
                    status = response.code
                    responseText = response.body?.string().orEmpty()
                }
        } catch (failure: Exception) {
            throw IllegalStateException(
                "Cloudflare $action could not reach the " +
                    "management API. Try again."
            )
        }
        val payload = try {
            JsonParser.parseString(responseText).asJsonObject
        } catch (failure: Exception) {
            throw CloudflareFailure(
                status,
                "Cloudflare $action failed with HTTP $status."
            )
        }
        val success = payload.get("success")
            ?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isBoolean
            }?.asBoolean
        if (status !in 200..299 || success == false) {
            throw CloudflareFailure(
                status,
                "Cloudflare $action failed with HTTP $status. " +
                    "Check the saved limited token permissions."
            )
        }
        return payload.get("result")
            ?: throw plainFailure(action)
    }

    private fun resultObject(
        result: JsonElement,
        action: String
    ): JsonObject {
        if (!result.isJsonObject) throw plainFailure(action)
        return result.asJsonObject
    }

    private fun resultArray(
        result: JsonElement,
        action: String
    ): JsonArray {
        if (!result.isJsonArray) throw plainFailure(action)
        return result.asJsonArray
    }

    private fun plainFailure(action: String): IllegalStateException =
        IllegalStateException(
            "Cloudflare $action returned an unreadable answer. " +
                "Nothing secret was shown."
        )

    private fun JsonObject.stringValue(name: String): String? =
        get(name)
            ?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString

    private fun JsonObject.booleanValue(name: String): Boolean? =
        get(name)
            ?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isBoolean
            }?.asBoolean

    private fun JsonElement?.isNullOrMissing(): Boolean =
        this == null || isJsonNull

    private companion object {
        const val API_BASE = "https://api.cloudflare.com/client/v4"
        const val ZONE_NAME = "novamail.store"
        const val CLOUDFLARE_SECRET_NAME = "cloudflare-token"
        const val DASHBOARD_PORT = 18790
        const val INTAKE_PORT = 18791
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val TUNNEL_ID = Regex("^[A-Za-z0-9-]{8,64}$")
        val ACCOUNT_ZONE_ID = Regex("^[A-Za-z0-9_-]{8,64}$")
    }
}

/**
 * Firebase custom token minter for the mother gate office.
 *
 * The Firebase service account JSON is read from the mother
 * phone vault through [secretProvider] for each mint. Only
 * client_email and private_key are used. The private key signs
 * one RS256 custom token JWT on this phone. It is never
 * logged, never placed in an error and never returned.
 *
 * The uid is the joining phone device id. Claims name the
 * family and node fingerprint and mark the token as an AGT
 * fleet token, so Firebase rules can scope the phone to its
 * own road. The token life is one hour.
 */
class FirebaseServiceAccountMinter(
    private val secretProvider: (String) -> String?
) : FirebaseMinter {

    override fun mint(
        deviceId: String,
        familyId: String,
        fingerprint: String,
        nowSec: Long
    ): MintedFirebase {
        if (!DEVICE_ID.matches(deviceId) ||
            !FAMILY_ID.matches(familyId) ||
            !NodeActivation.isFingerprint(fingerprint) ||
            nowSec <= 0
        ) {
            throw IllegalStateException(
                "Firebase key setup refused a damaged node record."
            )
        }
        val secret = try {
            secretProvider(FIREBASE_SECRET_NAME)
        } catch (failure: Exception) {
            null
        }
        if (secret.isNullOrBlank()) {
            throw IllegalStateException(
                "Firebase service account is not saved on the " +
                    "mother phone."
            )
        }
        try {
            val account = StrictJson.parseObject(secret)
            val clientEmail = account.stringValue("client_email")
                ?.trim()
                ?.takeIf {
                    it.length in 3..254 &&
                        it.contains("@") &&
                        it.none { character ->
                            character.isWhitespace() ||
                                character.code < 32
                        }
                }
                ?: throw IllegalStateException(
                    "Firebase service account saved on the mother " +
                        "phone is incomplete."
                )
            val privateKeyPem = account.stringValue("private_key")
                ?: throw IllegalStateException(
                    "Firebase service account saved on the mother " +
                        "phone is incomplete."
                )
            val privateKeyBytes = decodePrivateKey(privateKeyPem)
            val privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(privateKeyBytes))
            val expiresAtSec = nowSec + TOKEN_LIFE_SEC
            val header = JsonObject().apply {
                addProperty("alg", "RS256")
                addProperty("typ", "JWT")
            }
            val payload = JsonObject().apply {
                addProperty("iss", clientEmail)
                addProperty("sub", clientEmail)
                addProperty("aud", FIREBASE_AUDIENCE)
                addProperty("iat", nowSec)
                addProperty("exp", expiresAtSec)
                addProperty("uid", deviceId)
                add("claims", JsonObject().apply {
                    addProperty("agt", true)
                    addProperty("family", familyId)
                    addProperty("node", fingerprint)
                })
            }
            val unsigned = base64Url(
                header.toString().toByteArray(Charsets.UTF_8)
            ) + "." + base64Url(
                payload.toString().toByteArray(Charsets.UTF_8)
            )
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(privateKey)
            signer.update(unsigned.toByteArray(Charsets.UTF_8))
            val token = unsigned + "." + base64Url(signer.sign())
            return MintedFirebase(
                token = token,
                expiresAtSec = expiresAtSec
            )
        } catch (failure: IllegalStateException) {
            throw failure
        } catch (failure: Exception) {
            throw IllegalStateException(
                "Firebase key setup failed on the mother phone. " +
                    "Check the saved service account and try again."
            )
        }
    }

    private fun decodePrivateKey(pem: String): ByteArray {
        val body = pem
            .replace("\\n", "\n")
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("-----BEGIN RSA PRIVATE KEY-----", "")
            .replace("-----END RSA PRIVATE KEY-----", "")
            .filterNot { it.isWhitespace() }
        if (body.isBlank() || body.length > 20_000) {
            throw IllegalStateException(
                "Firebase service account saved on the mother " +
                    "phone is incomplete."
            )
        }
        return try {
            Base64.getDecoder().decode(body)
        } catch (failure: Exception) {
            throw IllegalStateException(
                "Firebase service account saved on the mother " +
                    "phone is incomplete."
            )
        }
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun JsonObject.stringValue(name: String): String? =
        get(name)
            ?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString

    private companion object {
        const val FIREBASE_SECRET_NAME = "firebase-service-account"
        const val FIREBASE_AUDIENCE =
            "https://identitytoolkit.googleapis.com/" +
                "google.identity.identitytoolkit.v1.IdentityToolkit"
        const val TOKEN_LIFE_SEC = 3600L
        val DEVICE_ID = Regex("^agt-[A-Za-z0-9]{4,32}$")
        val FAMILY_ID = Regex("^[A-Za-z0-9_]{8,64}$")
    }
}
