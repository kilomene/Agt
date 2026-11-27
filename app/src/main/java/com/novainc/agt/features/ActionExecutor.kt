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

    /** Whether this action must be confirmed before [execute]. */
    fun requiresConfirmation(action: FeatureAction): Boolean = when (action) {
        is FeatureAction.Deployment -> true
        is FeatureAction.UrlOpen -> UrlTemplate.usesFields(action.template)
        else -> false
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

    private fun run(
        feature: ValidatedFeature,
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): Outcome = when (action) {
        is FeatureAction.CapabilityInvoke -> runCapability(feature, action, fieldValues)
        is FeatureAction.Deployment -> runDeployment(feature, action)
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
        feature: ValidatedFeature,
        action: FeatureAction.Deployment
    ): Outcome {
        log.started(
            feature.id, action.type, mapOf("deploymentId" to action.deploymentId)
        )
        if (!deployments.exists(action.deploymentId)) {
            val reason = "deployment not found: ${action.deploymentId}"
            log.failed(feature.id, action.type, reason)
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
                    log.failed(feature.id, action.type, reason)
                    return Outcome.Failed(reason)
                }
            }
            log.completed(feature.id, action.type)
            Outcome.Message(message)
        } catch (e: Exception) {
            val reason = e.message ?: "deployment action failed"
            log.failed(feature.id, action.type, reason)
            Outcome.Failed(reason)
        }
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
