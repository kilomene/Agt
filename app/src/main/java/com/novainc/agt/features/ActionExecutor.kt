package com.novainc.agt.features

/**
 * The closed action executor: the only path from a validated feature
 * spec's button to anything happening on the device.
 *
 * Execution rules (spec sections 11 and 12):
 * - Actions run only from [execute], which the UI calls only from an
 *   explicit tap. Nothing here runs at render, recomposition, screen
 *   entry, state refresh or binding update time: this class has no
 *   lifecycle hooks at all.
 * - Mutating actions (the deployment operations) require
 *   confirmation every time; the UI asks [requiresConfirmation] and
 *   shows [confirmationText], which is written locally, never taken
 *   from the spec. A url.open whose URL is affected by field values
 *   also confirms, showing the resolved host and full resolved URL.
 * - Execution is single-flight per feature: a second execute for a
 *   feature whose action is still running returns [Outcome.Busy]
 *   and does nothing, so duplicate taps cannot duplicate effects.
 * - There are no retries anywhere in this class. An interrupted
 *   mutation is left as an open "started" entry in the action log
 *   and reconciled at service start as "interrupted, outcome
 *   unknown"; it is never re-run automatically.
 * - The executor never builds command strings and never runs a
 *   shell. Deployment operations go through [DeploymentOps], the
 *   app's existing supervisor and snapshot mechanisms.
 * - Sensitive capability results are returned as [Outcome.Sensitive]
 *   for display only. They are never passed to the action log (not
 *   even hashed), never stored, and never included in any message.
 */

/** The deployment operations a spec action may reach, implemented in
 * production over the app's ProcessSupervisor and DeploymentEngine. */
interface DeploymentOps {
    fun exists(id: String): Boolean

    /** Each returns a short human-readable outcome. Throwing is
     * treated as failure with the exception's message. */
    fun start(id: String): String
    fun stop(id: String): String
    fun restart(id: String): String
    fun snapshot(id: String): String
}

/** Where a nav action points; the UI performs the navigation. */
sealed class NavTarget {
    object Console : NavTarget()
    data class DeploymentDetail(val deploymentId: String) : NavTarget()
}

class ActionExecutor(
    private val registry: CapabilityRegistry,
    private val deployments: DeploymentOps,
    private val log: ActionLog
) {
    sealed class Outcome {
        /** A plain result message to show the user. */
        data class Message(val text: String) : Outcome()

        /** A sensitive value for display on the feature screen only. */
        data class Sensitive(val value: String) : Outcome()

        /** The UI should navigate. */
        data class Navigate(val target: NavTarget) : Outcome()

        /** The UI should open this URL in the system browser. */
        data class OpenUrl(val url: String, val host: String) : Outcome()

        /** The action was refused or failed; [reason] is safe to show. */
        data class Failed(val reason: String) : Outcome()

        /** Another action for this feature is already running. */
        object Busy : Outcome()
    }

    private val inFlight = mutableSetOf<String>()

    /** True while any action for [featureId] is executing. */
    fun isRunning(featureId: String): Boolean = synchronized(inFlight) {
        featureId in inFlight
    }

    /**
     * An immutable, fully resolved action, prepared once at tap
     * time (P1.2). Every field reference has already been resolved
     * against the field values as they stood when the user tapped;
     * [executePrepared] runs only this snapshot and never re-reads
     * live field state, so editing a field under an open
     * confirmation cannot change what executes.
     *
     * [fingerprint] is a stable hash of the action type plus the
     * fully resolved parameters, URL or deployment id. It is what
     * execution-time revalidation (P1.3) compares against the
     * action the currently active spec still authorizes.
     * [fieldSnapshot] holds exactly the field values used during
     * resolution, so a candidate action in a newer spec can be
     * resolved the same way and its fingerprint compared.
     */
    data class PreparedAction(
        val featureId: String,
        val specVersion: Long,
        val action: FeatureAction,
        val fingerprint: String,
        val resolvedParams: Map<String, String>,
        val resolvedUrl: String?,
        val resolvedHost: String?,
        val fieldSnapshot: Map<String, String>,
        val confirmationText: String
    )

    /** Whether this action must be confirmed before it executes.
     * Deployment actions always confirm; a url.open whose URL is
     * affected by field values confirms; and a capability whose
     * registry entry marks its result sensitive confirms, because
     * its outcome is a display-only secret the user should expect
     * before it is produced. */
    fun requiresConfirmation(action: FeatureAction): Boolean = when (action) {
        is FeatureAction.Deployment -> true
        is FeatureAction.UrlOpen -> UrlTemplate.usesFields(action.template)
        is FeatureAction.CapabilityInvoke ->
            registry.capability(action.capabilityId)?.sensitiveResult == true
        else -> false
    }

    /**
     * Resolve [action] once against [fieldValues] and return the
     * immutable [PreparedAction], or null when the action cannot
     * be prepared (a missing field value, an unresolvable URL).
     * Nothing executes here. Screens must use prepare plus
     * [executePrepared] for every action; the legacy [execute]
     * entry point remains only for existing callers and tests.
     */
    fun prepare(
        feature: ValidatedFeature,
        specVersion: Long,
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): PreparedAction? {
        val resolved = resolve(action, fieldValues) ?: return null
        val text = confirmationText(action, fieldValues) ?: when (action) {
            is FeatureAction.NavConsole -> "Open the console?"
            is FeatureAction.NavDeployment ->
                "Open deployment ${action.deploymentId}?"
            else -> return null
        }
        return PreparedAction(
            featureId = feature.id,
            specVersion = specVersion,
            action = action,
            fingerprint = fingerprintOf(action, resolved),
            resolvedParams = resolved.params,
            resolvedUrl = resolved.url,
            resolvedHost = resolved.host,
            fieldSnapshot = resolved.fieldSnapshot,
            confirmationText = text
        )
    }

    /**
     * Execute a prepared action after revalidating it against the
     * currently active spec (P1.3). [currentSpecProvider] returns
     * the active spec at execution time. The prepared action runs
     * only when that spec still contains the feature or screen,
     * does not disable it, and still authorizes an action whose
     * fingerprint, resolved against the prepared field snapshot,
     * matches. On any mismatch the outcome is Failed with a
     * revoked message and nothing runs.
     */
    fun executePrepared(
        prepared: PreparedAction,
        currentSpecProvider: () -> ValidatedSpec?
    ): Outcome {
        val current = currentSpecProvider()
            ?: return Outcome.Failed(REVOKED_MESSAGE)
        if (!isStillAuthorized(prepared, current)) {
            return Outcome.Failed(REVOKED_MESSAGE)
        }
        synchronized(inFlight) {
            if (!inFlight.add(prepared.featureId)) return Outcome.Busy
        }
        try {
            return runPrepared(prepared)
        } finally {
            synchronized(inFlight) { inFlight.remove(prepared.featureId) }
        }
    }

    private fun isStillAuthorized(
        prepared: PreparedAction,
        current: ValidatedSpec
    ): Boolean {
        val ownerId = prepared.featureId
        val candidates: List<FeatureAction> = if (ownerId.startsWith("screen:")) {
            val screenId = ownerId.removePrefix("screen:")
            if (screenId in current.disabledIds) return false
            val screen = current.activeShell.screens[screenId] ?: return false
            screen.nodes.filterIsInstance<FeatureNode.Button>().map { it.action }
        } else {
            val feature = current.features.firstOrNull { it.id == ownerId }
                ?: return false
            if (!feature.visible) return false
            feature.nodes.filterIsInstance<FeatureNode.Button>().map { it.action }
        }
        return candidates.any { candidate ->
            val resolved = resolve(candidate, prepared.fieldSnapshot)
            resolved != null &&
                fingerprintOf(candidate, resolved) == prepared.fingerprint
        }
    }

    /** The resolved form of one action against one field map. */
    private data class Resolved(
        val params: Map<String, String> = emptyMap(),
        val url: String? = null,
        val host: String? = null,
        val fieldSnapshot: Map<String, String> = emptyMap()
    )

    private fun resolve(
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): Resolved? = when (action) {
        is FeatureAction.CapabilityInvoke -> {
            val params = mutableMapOf<String, String>()
            val used = mutableMapOf<String, String>()
            for ((name, pv) in action.params) {
                when (pv) {
                    is ParamValue.Literal -> params[name] = pv.value
                    is ParamValue.FromField -> {
                        val v = fieldValues[pv.fieldId] ?: return null
                        params[name] = v
                        used[pv.fieldId] = v
                    }
                }
            }
            Resolved(params = params, fieldSnapshot = used)
        }
        is FeatureAction.UrlOpen -> {
            val r = UrlTemplate.resolve(action.template, fieldValues)
                ?: return null
            val used = UrlTemplate.placeholders(action.template)
                .mapNotNull { ph -> fieldValues[ph]?.let { ph to it } }
                .toMap()
            Resolved(url = r.url, host = r.host, fieldSnapshot = used)
        }
        is FeatureAction.Deployment -> Resolved()
        is FeatureAction.NavConsole -> Resolved()
        is FeatureAction.NavDeployment -> Resolved()
    }

    private fun fingerprintOf(action: FeatureAction, resolved: Resolved): String {
        val canonical = StringBuilder()
        when (action) {
            is FeatureAction.CapabilityInvoke -> {
                canonical.append("capability.invoke|").append(action.capabilityId)
                for ((name, value) in resolved.params.toSortedMap()) {
                    canonical.append('|').append(name).append('=').append(value)
                }
            }
            is FeatureAction.Deployment ->
                canonical.append(action.type).append('|').append(action.deploymentId)
            is FeatureAction.UrlOpen ->
                canonical.append("url.open|").append(resolved.url ?: "")
            is FeatureAction.NavConsole -> canonical.append("nav.console")
            is FeatureAction.NavDeployment ->
                canonical.append("nav.deployment|").append(action.deploymentId)
        }
        return ActionLog.sha256Hex(canonical.toString())
    }

    /**
     * The locally written confirmation text. For a field-affected
     * url.open it carries the resolved host and the full resolved
     * URL; for deployment actions, the operation and target. Returns
     * null when the action cannot be prepared (a missing field
     * value, an unresolvable URL), in which case [execute] will fail
     * the same way.
     */
    fun confirmationText(
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): String? = when (action) {
        is FeatureAction.Deployment -> when (action.type) {
            "deployment.start" -> "Start deployment ${action.deploymentId}?"
            "deployment.stop" -> "Stop deployment ${action.deploymentId}?"
            "deployment.restart" -> "Restart deployment ${action.deploymentId}?"
            "deployment.snapshot" -> "Snapshot deployment ${action.deploymentId}?"
            else -> null
        }
        is FeatureAction.UrlOpen -> {
            val resolved = UrlTemplate.resolve(action.template, fieldValues)
            if (resolved == null) null
            else "Open ${resolved.url} in your browser? Host: ${resolved.host}"
        }
        is FeatureAction.CapabilityInvoke -> {
            val resolved = resolve(action, fieldValues)
            if (resolved == null) null
            else {
                val desc = registry.description(action.capabilityId)
                    ?: "Run ${action.capabilityId}?"
                if (resolved.params.isEmpty()) desc
                else desc + " (" + resolved.params.entries
                    .joinToString(", ") { "${it.key}: ${it.value}" } + ")"
            }
        }
        else -> null
    }

    /**
     * The locally written description of what a capability.invoke
     * will do, from the registry. Specs cannot supply this text.
     */
    fun capabilityDescription(capabilityId: String): String? =
        registry.description(capabilityId)

    /**
     * Execute one action for one feature. Called only from an
     * explicit user tap, after confirmation when
     * [requiresConfirmation] says so. Synchronous: the UI runs it on
     * a background dispatcher. Never throws.
     *
     * Legacy entry point: it resolves field values at execution
     * time and performs no spec revalidation. Screens must use
     * [prepare] plus [executePrepared] for every action, so a
     * confirmation always binds to an immutable snapshot and a
     * revoked action can never run. This entry point remains for
     * existing callers and tests only.
     */
    fun execute(
        feature: ValidatedFeature,
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): Outcome {
        synchronized(inFlight) {
            if (!inFlight.add(feature.id)) return Outcome.Busy
        }
        try {
            return run(feature, action, fieldValues)
        } finally {
            synchronized(inFlight) { inFlight.remove(feature.id) }
        }
    }

    /** Execute a prepared action from its resolved snapshot only.
     * Live field state is never consulted here. */
    private fun runPrepared(prepared: PreparedAction): Outcome =
        when (val action = prepared.action) {
            is FeatureAction.CapabilityInvoke -> {
                log.started(
                    prepared.featureId, "capability.invoke", prepared.resolvedParams
                )
                when (val r = registry.invoke(
                    action.capabilityId, prepared.resolvedParams
                )) {
                    is CapabilityResult.Value -> {
                        log.completed(prepared.featureId, "capability.invoke")
                        if (r.sensitive) Outcome.Sensitive(r.text)
                        else Outcome.Message(r.text)
                    }
                    is CapabilityResult.Unavailable -> {
                        log.completed(
                            prepared.featureId, "capability.invoke", "unavailable"
                        )
                        Outcome.Message(r.reason)
                    }
                    is CapabilityResult.Failure -> {
                        log.failed(prepared.featureId, "capability.invoke", r.reason)
                        Outcome.Failed(r.reason)
                    }
                }
            }
            is FeatureAction.Deployment -> runDeployment(prepared.featureId, action)
            is FeatureAction.NavConsole -> {
                log.started(prepared.featureId, "nav.console", emptyMap())
                log.completed(prepared.featureId, "nav.console")
                Outcome.Navigate(NavTarget.Console)
            }
            is FeatureAction.NavDeployment -> {
                log.started(
                    prepared.featureId, "nav.deployment",
                    mapOf("deploymentId" to action.deploymentId)
                )
                log.completed(prepared.featureId, "nav.deployment")
                Outcome.Navigate(NavTarget.DeploymentDetail(action.deploymentId))
            }
            is FeatureAction.UrlOpen -> {
                log.started(prepared.featureId, "url.open", emptyMap())
                val url = prepared.resolvedUrl
                val host = prepared.resolvedHost
                if (url == null || host == null) {
                    val reason = "url could not be resolved safely"
                    log.failed(prepared.featureId, "url.open", reason)
                    Outcome.Failed(reason)
                } else {
                    log.completed(prepared.featureId, "url.open")
                    Outcome.OpenUrl(url, host)
                }
            }
        }

    private fun run(
        feature: ValidatedFeature,
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): Outcome = when (action) {
        is FeatureAction.CapabilityInvoke -> runCapability(feature, action, fieldValues)
        is FeatureAction.Deployment -> runDeployment(feature.id, action)
        is FeatureAction.NavConsole -> {
            log.started(feature.id, "nav.console", emptyMap())
            log.completed(feature.id, "nav.console")
            Outcome.Navigate(NavTarget.Console)
        }
        is FeatureAction.NavDeployment -> {
            log.started(
                feature.id, "nav.deployment",
                mapOf("deploymentId" to action.deploymentId)
            )
            log.completed(feature.id, "nav.deployment")
            Outcome.Navigate(NavTarget.DeploymentDetail(action.deploymentId))
        }
        is FeatureAction.UrlOpen -> runUrlOpen(feature, action, fieldValues)
    }

    private fun runCapability(
        feature: ValidatedFeature,
        action: FeatureAction.CapabilityInvoke,
        fieldValues: Map<String, String>
    ): Outcome {
        val resolved = mutableMapOf<String, String>()
        for ((name, pv) in action.params) {
            when (pv) {
                is ParamValue.Literal -> resolved[name] = pv.value
                is ParamValue.FromField -> {
                    val v = fieldValues[pv.fieldId]
                        ?: return Outcome.Failed("field ${pv.fieldId} has no value")
                    resolved[name] = v
                }
            }
        }
        log.started(feature.id, "capability.invoke", resolved)
        return when (val r = registry.invoke(action.capabilityId, resolved)) {
            is CapabilityResult.Value -> {
                // The result itself is never logged, hashed or not.
                log.completed(feature.id, "capability.invoke")
                if (r.sensitive) Outcome.Sensitive(r.text) else Outcome.Message(r.text)
            }
            is CapabilityResult.Unavailable -> {
                log.completed(feature.id, "capability.invoke", "unavailable")
                Outcome.Message(r.reason)
            }
            is CapabilityResult.Failure -> {
                log.failed(feature.id, "capability.invoke", r.reason)
                Outcome.Failed(r.reason)
            }
        }
    }

    private fun runDeployment(
        featureId: String,
        action: FeatureAction.Deployment
    ): Outcome {
        log.started(
            featureId, action.type, mapOf("deploymentId" to action.deploymentId)
        )
        if (!deployments.exists(action.deploymentId)) {
            val reason = "deployment not found: ${action.deploymentId}"
            log.failed(featureId, action.type, reason)
            return Outcome.Failed(reason)
        }
        return try {
            val message = when (action.type) {
                "deployment.start" -> deployments.start(action.deploymentId)
                "deployment.stop" -> deployments.stop(action.deploymentId)
                "deployment.restart" -> deployments.restart(action.deploymentId)
                "deployment.snapshot" -> deployments.snapshot(action.deploymentId)
                else -> {
                    val reason = "unknown deployment action: ${action.type}"
                    log.failed(featureId, action.type, reason)
                    return Outcome.Failed(reason)
                }
            }
            log.completed(featureId, action.type)
            Outcome.Message(message)
        } catch (e: Exception) {
            val reason = e.message ?: "deployment action failed"
            log.failed(featureId, action.type, reason)
            Outcome.Failed(reason)
        }
    }

    companion object {
        /** Shown when a prepared action no longer matches the
         * active spec at execution time. Nothing runs in that case. */
        const val REVOKED_MESSAGE =
            "This action was revoked by a newer spec and was not run."
    }

    private fun runUrlOpen(
        feature: ValidatedFeature,
        action: FeatureAction.UrlOpen,
        fieldValues: Map<String, String>
    ): Outcome {
        log.started(feature.id, "url.open", emptyMap())
        val resolved = UrlTemplate.resolve(action.template, fieldValues)
        if (resolved == null) {
            val reason = "url could not be resolved safely"
            log.failed(feature.id, "url.open", reason)
            return Outcome.Failed(reason)
        }
        log.completed(feature.id, "url.open")
        return Outcome.OpenUrl(resolved.url, resolved.host)
    }
}
