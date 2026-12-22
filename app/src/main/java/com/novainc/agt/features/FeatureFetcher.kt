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

    /**
     * Fetch the newest [limit] published specs, newest first.
     * The default degrades to the single newest spec, so existing
     * transports keep working; production overrides this over the
     * Supabase leg's recent-rows fetch.
     */
    fun fetchRecent(hostId: String, limit: Int): List<RemoteSpec> =
        listOfNotNull(fetchLatest(hostId))

    /**
     * The newest published version for this host, without any
     * spec body, or null when the transport cannot answer
     * cheaply or nothing is published. The default answers
     * null, so existing transports keep the full poll; the
     * desk transport overrides this with a version only list.
     * A null answer never means up to date: the poll falls
     * back to fetching bodies exactly as before.
     */
    fun latestVersion(hostId: String): Long? = null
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

    /**
     * Records rejected during polls, keyed by (version, sha256) with
     * the rejection reason (P1.6). A poisoned record is verified
     * once, not on every poll cycle; a later valid record, at the
     * same version with different content or at any higher version,
     * has a different key and is still attempted. In memory only:
     * a process restart re-verifies, which is safe, just slower.
     * A rejected record never advances the watermark.
     */
    private val rejectedRecords = mutableMapOf<Pair<Long, String>, String>()

    /**
     * Fallback poll: a bounded scan over the newest
     * [POLL_SCAN_LIMIT] records, newest first (P1.6). Versions at
     * or below the watermark are skipped; each candidate above the
     * watermark is attempted in turn until one accepts, so one
     * invalid high-version record cannot wedge the feed and hide
     * the latest valid spec below it. No unsigned acceptance and
     * no rollback: [accept] applies the full verification chain to
     * every candidate.
     */
    fun poll(): Outcome {
        // Version check first: when the transport can name the
        // newest published version cheaply and it is at or
        // below the watermark, no spec body is fetched at all.
        // A newer version, or no cheap answer, takes the full
        // scan below, so delivery and the poison record scan
        // keep their exact shape.
        val newest = try {
            transport.latestVersion(hostId)
        } catch (e: Exception) {
            null
        }
        if (newest != null && newest <= cache.watermark()) {
            return Outcome.UpToDate
        }
        val candidates = try {
            transport.fetchRecent(hostId, POLL_SCAN_LIMIT)
        } catch (e: Exception) {
            null
        } ?: return Outcome.Unavailable("nothing published")
        if (candidates.isEmpty()) return Outcome.Unavailable("nothing published")
        val watermark = cache.watermark()
        val above = candidates
            .filter { it.version > watermark }
            .sortedByDescending { it.version }
        if (above.isEmpty()) return Outcome.UpToDate
        var lastRejection: Outcome.Rejected? = null
        for (candidate in above) {
            val key = candidate.version to candidate.sha256Hex
            val remembered = rejectedRecords[key]
            if (remembered != null) {
                lastRejection = Outcome.Rejected(remembered)
                continue
            }
            when (val outcome = accept(candidate)) {
                is Outcome.Accepted -> return outcome
                is Outcome.Rejected -> {
                    rejectedRecords[key] = outcome.reason
                    lastRejection = outcome
                }
                else -> Unit
            }
        }
        return lastRejection ?: Outcome.UpToDate
    }

    companion object {
        /** How many newest records one poll scans past a bad head. */
        const val POLL_SCAN_LIMIT = 10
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
