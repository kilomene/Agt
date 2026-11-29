package com.novainc.agt.features

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    private val _currentFlow = MutableStateFlow<ValidatedSpec?>(null)

    /**
     * The active spec as observable state (P2.6). UI collects this
     * instead of polling [current] on a timer: a newly accepted or
     * loaded spec reaches open screens as soon as it lands.
     */
    val currentFlow: StateFlow<ValidatedSpec?> = _currentFlow.asStateFlow()

    /** The active spec, for non-UI readers. Backed by [currentFlow]. */
    val current: ValidatedSpec? get() = _currentFlow.value

    private fun setCurrent(spec: ValidatedSpec?) {
        _currentFlow.value = spec
    }

    /**
     * Grammar generation 4: the built-in default spec, parsed from
     * the app asset through the same validator as any published
     * spec. It defines the entire surface when no valid published
     * spec exists, and a published spec replaces it wholesale.
     * It is not a cache entry: it never touches the watermark,
     * the cache ladder or the network path.
     */
    @Volatile
    var builtinSpec: ValidatedSpec? = null
        private set

    /** Install the built-in default spec (called once at startup
     * with the validated asset, or null when the asset failed
     * validation, in which case the compiled default shell is
     * the last-resort fallback exactly as before). */
    fun installBuiltin(spec: ValidatedSpec?) {
        builtinSpec = spec
    }

    /** The spec the UI renders and the executor authorizes
     * against: the published spec when one is active, otherwise
     * the built-in default spec. */
    val currentOrBuiltin: ValidatedSpec? get() = current ?: builtinSpec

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
                setCurrent(outcome.spec)
                return outcome.spec
            }
        }
        setCurrent(null)
        return null
    }

    /** Adopt a spec the fetcher just accepted over the network. */
    fun onNetworkAccepted(spec: ValidatedSpec) {
        setCurrent(spec)
    }

    /**
     * The executor owner record for one shell screen of [spec]
     * (P1.3). Unlike the fabricated record the shell screen used
     * before, this one carries the real spec version, so a prepared
     * action from a screen can be revalidated against the active
     * spec at execution time, and it reflects the envelope's
     * disabled list for the screen id.
     */
    fun screenOwner(spec: ValidatedSpec, screen: ShellScreen): ValidatedFeature =
        screenOwnerFeature(spec, screen)

    /** The network watermark, exposed for fetch decisions and tests. */
    fun watermark(): Long = cache.watermark()
}

/**
 * Build the executor owner record for one shell screen of [spec]:
 * id "screen:<id>", the screen's own nodes, the spec's version as
 * the record version (never a fabricated 0), and the disabled flag
 * from the envelope's disabled list. Top-level so UI code can call
 * it with the spec it already holds.
 */
fun screenOwnerFeature(spec: ValidatedSpec, screen: ShellScreen): ValidatedFeature =
    ValidatedFeature(
        id = "screen:${screen.id}",
        title = screen.title,
        icon = "Squares",
        iconWasSubstituted = false,
        version = spec.specVersion,
        minCoreVersion = null,
        requires = FeatureRequires(),
        nodes = screen.nodes,
        hiddenByCoreVersion = false,
        disabled = screen.id in spec.disabledIds
    )

/**
 * Build the executor owner record for the shell frame itself
 * (generation 3): the drawer lives in the frame around every
 * screen, native ones included, so its actions prepare under
 * this record, id "shell:frame", with the spec's real version.
 * The frame owns no nodes; its actions authorize through the
 * executor's candidate set, which always includes the active
 * shell's drawer entries and fabs.
 */
fun shellOwnerFeature(spec: ValidatedSpec): ValidatedFeature =
    ValidatedFeature(
        id = "shell:frame",
        title = "Shell",
        icon = "Squares",
        iconWasSubstituted = false,
        version = spec.specVersion,
        minCoreVersion = null,
        requires = FeatureRequires(),
        nodes = emptyList(),
        hiddenByCoreVersion = false,
        disabled = false
    )
