package com.novainc.agt.features

import com.google.gson.JsonObject
import com.novainc.agt.agent.DeviceIdentity
import java.util.Base64

/**
 * Shared fixtures for FeatureHost tests. Two Ed25519 identities: the
 * main key (the only one specs may be signed with) and an admitted
 * agent key (must never verify a spec).
 */
object FeatureTestSupport {
    const val DEVICE = "agt-test-device"
    const val APP_VERSION = 29L

    val ICONS = setOf("Squares", "Globe", "Server", "Play", "Grid", "Shield")

    val mainSeed: ByteArray = ByteArray(32) { (it + 1).toByte() }
    val agentSeed: ByteArray = ByteArray(32) { (it + 101).toByte() }

    val mainPubB64: String =
        DeviceIdentity.encodePublicKeyBase64(DeviceIdentity.derivePublicKey(mainSeed))
    val agentPubB64: String =
        DeviceIdentity.encodePublicKeyBase64(DeviceIdentity.derivePublicKey(agentSeed))

    /** The v1 capability schemas the validator tests run against. */
    val capabilities = CapabilitySchemas { id ->
        when (id) {
            "watch.link" -> CapabilitySchema(
                "watch.link",
                mapOf("agent" to ParamSchema(kind = "slug", required = true))
            )
            "xfce.link" -> CapabilitySchema(
                "xfce.link",
                mapOf("agent" to ParamSchema(kind = "slug", required = true))
            )
            else -> null
        }
    }

    fun validator(
        caps: CapabilitySchemas = capabilities,
        deploymentExists: (String) -> Boolean = { true },
        addonExists: (String) -> Boolean = { true }
    ): FeatureValidator = FeatureValidator(
        expectedDeviceId = DEVICE,
        appVersionCode = APP_VERSION,
        iconNames = ICONS,
        capabilities = caps,
        deploymentExists = deploymentExists,
        addonExists = addonExists
    )

    /** A minimal envelope around the given features array JSON. */
    fun envelope(
        version: Long,
        features: String = "[]",
        deviceId: String = DEVICE,
        minCoreVersion: Long = 1,
        specFormat: Long = 1,
        disabled: String = "[]",
        extra: String = ""
    ): String =
        """{"specFormat":$specFormat,"specVersion":$version,"deviceId":"$deviceId",""" +
            """"issuedAt":1700000000,"minCoreVersion":$minCoreVersion,""" +
            """"disabled":$disabled,"features":$features$extra}"""

    /** A minimal valid feature with one text node. */
    fun feature(
        id: String = "watch-sessions",
        title: String = "Watch Sessions",
        icon: String = "Globe",
        nodes: String = """[{"type":"text","text":"hello"}]""",
        extra: String = ""
    ): String =
        """{"id":"$id","title":"$title","icon":"$icon","version":1,"nodes":$nodes$extra}"""

    fun parse(text: String): JsonObject = StrictJson.parseObject(text)

    fun signB64(seed: ByteArray, body: JsonObject): String {
        val sig = DeviceIdentity.sign(seed, FeatureVerifier.canonicalBytes(body))
        return Base64.getEncoder().withoutPadding().encodeToString(sig)
    }

    /** A transport-ready signed spec, signed with the main key by default. */
    fun remote(
        version: Long,
        features: String = "[]",
        seed: ByteArray = mainSeed,
        deviceId: String = DEVICE,
        extra: String = ""
    ): RemoteSpec {
        val body = parse(envelope(version, features, deviceId = deviceId, extra = extra))
        return RemoteSpec(
            version = version,
            bodyJson = FeatureVerifier.canonicalBytes(body).toString(Charsets.UTF_8),
            signatureB64 = signB64(seed, body),
            sha256Hex = FeatureVerifier.sha256Hex(body)
        )
    }
}
