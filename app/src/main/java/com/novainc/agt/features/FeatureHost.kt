package com.novainc.agt.features

/**
 * The FeatureHost runtime state holder: the currently active validated
 * spec, loaded from the cache at startup and replaced when the fetcher
 * accepts a newer one.
 *
 * Startup recovery uses the cache ladder and RECOVERY-mode validation:
 * any previously accepted, signature-valid cached spec may load,
 * including one older than the watermark, and loading it never lowers
 * the watermark. A cached body is re-validated at load; a body that
 * fails Tier 0 at load (for example a spec accepted by an older app
 * whose envelope now exceeds this build) is treated as unusable and
 * the ladder continues downward, so a hostile or stale cache can only
 * ever shrink the feature set, never break the app.
 *
 * This class holds state only. Wiring into the service, the Firebase
 * leg and telemetry belongs to later phases.
 */
class FeatureHost(
    private val cache: FeatureCache,
    private val validator: FeatureValidator
) {
    @Volatile
    var current: ValidatedSpec? = null
        private set

    /**
     * Load the startup spec from cache. Returns the active spec, or
     * null for an empty feature set. Never throws.
     */
    fun loadStartup(): ValidatedSpec? {
        for (candidate in cache.candidatesInRecoveryOrder()) {
            val outcome = validator.validate(
                candidate.body, FeatureValidator.Mode.RECOVERY
            )
            if (outcome is FeatureValidator.Outcome.Accepted) {
                current = outcome.spec
                return outcome.spec
            }
        }
        current = null
        return null
    }

    /** Adopt a spec the fetcher just accepted over the network. */
    fun onNetworkAccepted(spec: ValidatedSpec) {
        current = spec
    }

    /** The network watermark, exposed for fetch decisions and tests. */
    fun watermark(): Long = cache.watermark()
}
