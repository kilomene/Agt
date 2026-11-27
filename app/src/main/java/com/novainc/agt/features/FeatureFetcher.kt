package com.novainc.agt.features

/**
 * A spec as transported: the raw body text exactly as published, its
 * base64 Ed25519 signature, and the sha256 of its canonical form.
 */
data class RemoteSpec(
    val version: Long,
    val bodyJson: String,
    val signatureB64: String,
    val sha256Hex: String
)

/**
 * The transport seam. Production implements this over the Supabase
 * feature_specs table and the Firebase pointer (Phase 4); tests drive
 * it with fakes. Implementations return null on any transport failure
 * and never throw.
 */
interface FeatureTransport {
    /** The pointer's current version for this host, or null. */
    fun pointerVersion(hostId: String): Long?

    /** Fetch one version's full spec, or null when unavailable. */
    fun fetchVersion(hostId: String, version: Long): RemoteSpec?

    /** Fetch the newest published spec, or null when unavailable. */
    fun fetchLatest(hostId: String): RemoteSpec?
}

/**
 * Fetch, verify and accept specs, applying the two acceptance rules
 * that are never merged:
 *
 * - Network acceptance: a spec is accepted only when its version is
 *   strictly greater than the persisted watermark. An equal or older
 *   version is ignored even when the cache is empty or corrupt, so
 *   nothing about local state can reopen the door to an old spec.
 * - Local recovery (see [FeatureCache]): may load an older accepted
 *   spec without lowering the watermark.
 *
 * Acceptance order: size cap, strict parse, hash over the canonical
 * form, main-key-only signature, full validation (Tier 0 in NETWORK
 * mode against the watermark), then atomic cache publication. Any
 * failure leaves the running spec untouched.
 *
 * No method throws: hostile or failing transport degrades to an
 * outcome, never to a crash.
 */
class FeatureFetcher(
    private val hostId: String,
    private val transport: FeatureTransport,
    private val cache: FeatureCache,
    private val validator: FeatureValidator,
    private val mainPublicKeyB64: String,
    private val onAccepted: (ValidatedSpec) -> Unit = {}
) {
    sealed class Outcome {
        data class Accepted(val spec: ValidatedSpec) : Outcome()
        object UpToDate : Outcome()
        object StalePointer : Outcome()
        data class Rejected(val reason: String) : Outcome()
        data class Unavailable(val reason: String) : Outcome()
    }

    /** React to a pointer change: fetch exactly the pointed version. */
    fun onPointerChanged(): Outcome {
        val pointed = try {
            transport.pointerVersion(hostId)
        } catch (e: Exception) {
            null
        } ?: return Outcome.Unavailable("no pointer")
        if (pointed <= cache.watermark()) return Outcome.StalePointer
        val remote = try {
            transport.fetchVersion(hostId, pointed)
        } catch (e: Exception) {
            null
        } ?: return Outcome.Unavailable("pointed version $pointed not fetchable")
        return accept(remote)
    }

    /** Fallback poll: fetch the newest spec when it beats the watermark. */
    fun poll(): Outcome {
        val remote = try {
            transport.fetchLatest(hostId)
        } catch (e: Exception) {
            null
        } ?: return Outcome.Unavailable("nothing published")
        if (remote.version <= cache.watermark()) return Outcome.UpToDate
        return accept(remote)
    }

    private fun accept(remote: RemoteSpec): Outcome {
        val watermark = cache.watermark()
        if (remote.version <= watermark) return Outcome.StalePointer
        val bodyBytes = remote.bodyJson.toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > FeatureGrammar.MAX_DOC_BYTES) {
            return Outcome.Rejected("document exceeds size cap")
        }
        val body = try {
            StrictJson.parseObject(remote.bodyJson)
        } catch (e: Exception) {
            return Outcome.Rejected("unparseable or non-strict document: ${e.message}")
        }
        val versionEl = body.get("specVersion")
        val bodyVersion = if (versionEl != null && versionEl.isJsonPrimitive &&
            versionEl.asJsonPrimitive.isNumber
        ) {
            versionEl.asLong
        } else {
            return Outcome.Rejected("body has no specVersion")
        }
        if (bodyVersion != remote.version) {
            return Outcome.Rejected(
                "transport version ${remote.version} disagrees with body $bodyVersion"
            )
        }
        if (!FeatureVerifier.hashMatches(body, remote.sha256Hex)) {
            return Outcome.Rejected("hash mismatch")
        }
        if (!FeatureVerifier.verifyMainOnly(body, remote.signatureB64, mainPublicKeyB64)) {
            return Outcome.Rejected("signature does not verify under the main key")
        }
        return when (val v = validator.validate(
            body, FeatureValidator.Mode.NETWORK, watermark
        )) {
            is FeatureValidator.Outcome.Rejected -> Outcome.Rejected(v.reason)
            is FeatureValidator.Outcome.Accepted -> {
                try {
                    cache.publish(body, remote.signatureB64, remote.sha256Hex)
                } catch (e: Exception) {
                    return Outcome.Rejected("cache publication failed: ${e.message}")
                }
                onAccepted(v.spec)
                Outcome.Accepted(v.spec)
            }
        }
    }
}
