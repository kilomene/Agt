package com.novainc.agt.features

import java.util.UUID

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
 *   also confirms, showing the resolved host and the full resolved URL.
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
 *
 * Generation 2 adds its action types through the same machinery:
 * the same prepare, fingerprint, revalidation and single-flight
 * rules, with item snapshots for actions carried by a list row and
 * modifiers (spec confirmation context, the offline queue) resolved
 * at prepare time. UI-effect outcomes (clipboard, share, dialogs,
 * menus, list moves, navigation) are returned to the UI, which is
 * the only place they can happen; the executor performs no UI work.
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

    /** Generation 2: soft-delete a deployment with a restore
     * window of [windowDays] days. */
    fun delete(id: String, windowDays: Int): String =
        throw UnsupportedOperationException("soft delete is not available")

    /** Generation 2: create a deployment from a named template.
     * [params] may carry "name" and "port"; every other entry is
     * an environment override over the template's own env. */
    fun createFromTemplate(templateId: String, params: Map<String, String>): String =
        throw UnsupportedOperationException("template creation is not available")

    /** Grammar generation 4: create a deployment from a git URL.
     * [params] carries every form field: name, gitUrl, runtime,
     * command, port, env (a JSON object string), autoRestart and
     * batteryGuard ("true" or "false"). */
    fun createFromGit(params: Map<String, String>): String =
        throw UnsupportedOperationException("git creation is not available")

    /** Grammar generation 4: create a deployment from an uploaded
     * bundle. [params] is the createFromGit set with "bundle" (the
     * staged bundle file's path) in place of "gitUrl". */
    fun createFromBundle(params: Map<String, String>): String =
        throw UnsupportedOperationException("bundle creation is not available")
}

/** Where a nav action points; the UI performs the navigation. */
sealed class NavTarget {
    object Console : NavTarget()
    data class DeploymentDetail(val deploymentId: String) : NavTarget()

    /** A spec screen, with (generation 4) the params it is
     * opened with. */
    data class Screen(
        val screenId: String,
        val params: Map<String, String> = emptyMap()
    ) : NavTarget()
    data class Tab(val dest: TabDest) : NavTarget()
    data class Link(val linkId: String) : NavTarget()
    object Back : NavTarget()

    /** Grammar generation 4: the compiled diagnostic ladder. */
    object Diagnostics : NavTarget()
}

class ActionExecutor(
    private val registry: CapabilityRegistry,
    private val deployments: DeploymentOps,
    private val log: ActionLog,
    private val dataEnv: DataEnv = EmptyDataEnv,
    private val offlineQueue: PreparedActionQueue? = null,
    private val online: () -> Boolean = { true },
    private val monitorToggle: (String, Boolean) -> String = { _, _ ->
        "Monitor control is not available"
    }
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

        /** The UI should copy this text to the clipboard. */
        data class CopyText(val text: String) : Outcome()

        /** The UI should offer this text through the share sheet. */
        data class ShareText(val text: String) : Outcome()

        /** The UI should reload its screen state now. */
        object Refresh : Outcome()

        /** The UI should open the named dialog from the spec. */
        data class OpenDialog(val dialogId: String) : Outcome()

        /** The UI should close the open dialog. */
        object CloseDialog : Outcome()

        /** The UI should open the named menu from the spec. */
        data class OpenMenu(val menuId: String) : Outcome()

        /** The UI should apply a move to a list's persisted order. */
        data class MoveInList(
            val listKey: String,
            val itemId: String,
            val direction: Int
        ) : Outcome()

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
     * Generation 2: [itemSnapshot] is the same record for the list
     * item that carried the action, and [modifiers] the action
     * occurrence's validated modifiers.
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
        val confirmationText: String,
        val modifiers: ActionModifiers = ActionModifiers.NONE,
        val itemSnapshot: Map<String, String> = emptyMap(),
        /** Grammar generation 4: the screen params the action was
         * prepared under, so execution-time revalidation resolves
         * param references against the same values. */
        val paramSnapshot: Map<String, String> = emptyMap(),
        internal val resolvedFull: Resolved = Resolved()
    )

    /** Whether this action must be confirmed before it executes.
     * Deployment actions always confirm; a url.open whose URL is
     * affected by field values confirms; and a capability whose
     * registry entry marks its result sensitive confirms, because
     * its outcome is a display-only secret the user should expect
     * before it is produced. */
    fun requiresConfirmation(action: FeatureAction): Boolean = when (action) {
        is FeatureAction.Deployment -> true
        is DeploymentRefAction -> true
        is DeploymentCreate -> true
        is DeploymentCreateFull -> true
        is FeatureAction.UrlOpen -> UrlTemplate.usesFields(action.template)
        is FeatureAction.CapabilityInvoke ->
            registry.capability(action.capabilityId)?.sensitiveResult == true
        is FormSubmit -> requiresConfirmation(action.action)
        is ActionChain -> action.steps.any { requiresConfirmation(it.action) }
        else -> false
    }

    /** Confirmation with the occurrence's modifiers: a spec that
     * asks for a confirmation (title or body) always gets one. */
    fun requiresConfirmation(
        action: FeatureAction,
        modifiers: ActionModifiers
    ): Boolean = requiresConfirmation(action) ||
        modifiers.confirmTitle != null || modifiers.confirmText != null

    /**
     * Resolve [action] once against [fieldValues] (and, for an
     * action carried by a list row, [itemValues]) and return the
     * immutable [PreparedAction], or null when the action cannot
     * be prepared (a missing field value, an unresolvable URL, a
     * form that fails validation). Nothing executes here. Screens
     * must use prepare plus [executePrepared] for every action;
     * the legacy [execute] entry point remains only for existing
     * callers and tests.
     */
    fun prepare(
        feature: ValidatedFeature,
        specVersion: Long,
        action: FeatureAction,
        fieldValues: Map<String, String>,
        modifiers: ActionModifiers = ActionModifiers.NONE,
        itemValues: Map<String, String> = emptyMap(),
        screenParams: Map<String, String> = emptyMap()
    ): PreparedAction? = prepareCore(
        featureId = feature.id,
        specVersion = specVersion,
        action = action,
        modifiers = modifiers,
        fieldValues = fieldValues,
        itemValues = itemValues,
        ownerNodes = feature.nodes,
        screenParams = screenParams
    )

    private fun prepareCore(
        featureId: String,
        specVersion: Long,
        action: FeatureAction,
        modifiers: ActionModifiers,
        fieldValues: Map<String, String>,
        itemValues: Map<String, String>,
        ownerNodes: List<FeatureNode>,
        screenParams: Map<String, String> = emptyMap()
    ): PreparedAction? {
        if (action is FormSubmit) {
            val form = ActionWalk.formIn(ownerNodes, action.formId)
                ?: return null
            if (FormRules.validate(form, fieldValues).isNotEmpty()) return null
        }
        val resolved = resolve(action, fieldValues, itemValues, screenParams)
            ?: return null
        var text = confirmationText(action, fieldValues, itemValues, screenParams)
            ?: fallbackText(action, resolved) ?: return null
        if (modifiers.confirmText != null) {
            text = text + "\n" + modifiers.confirmText
        }
        return PreparedAction(
            featureId = featureId,
            specVersion = specVersion,
            action = action,
            fingerprint = fingerprintOf(action, resolved),
            resolvedParams = resolved.params,
            resolvedUrl = resolved.url,
            resolvedHost = resolved.host,
            fieldSnapshot = resolved.fieldSnapshot,
            confirmationText = text,
            modifiers = modifiers,
            itemSnapshot = resolved.itemSnapshot,
            paramSnapshot = resolved.paramSnapshot,
            resolvedFull = resolved
        )
    }

    /** Locally written fallback confirmation text for actions
     * whose [confirmationText] is null. Only shown when a
     * confirmation is actually required. */
    private fun fallbackText(action: FeatureAction, resolved: Resolved): String? =
        when (action) {
            is FeatureAction.NavConsole -> "Open the console?"
            is FeatureAction.NavDeployment ->
                "Open deployment ${action.deploymentId}?"
            is NavDeploymentRef ->
                "Open deployment ${resolved.deploymentId ?: ""}?"
            is NavBack -> "Go back?"
            is NavScreen -> "Open ${action.screenId}?"
            is NavDiagnostics -> "Open diagnostics?"
            is NavTabAction -> "Switch tabs?"
            is NavLink -> "Open the linked screen?"
            is ClipboardCopy -> "Copy to the clipboard?"
            is ShareText -> "Share this text?"
            is ToastShow -> "Show this message?"
            is ScreenRefresh -> "Refresh the screen?"
            is DialogOpen -> "Open ${action.dialogId}?"
            is DialogClose -> "Close this dialog?"
            is MenuOpen -> "Open ${action.menuId}?"
            is MonitorToggle ->
                if (action.arm) "Turn monitor ${action.monitorId} on?"
                else "Turn monitor ${action.monitorId} off?"
            is ListMove -> "Move this item?"
            is FormSubmit -> fallbackText(action.action, resolved.inner ?: Resolved())
            else -> null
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
     *
     * An action carrying the queueWhenOnline modifier, prepared
     * while the device is offline, is queued instead of run; the
     * queue drains on reconnect through [drainQueue], which
     * revalidates each entry again before executing it.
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
        if (prepared.modifiers.queueWhenOnline && !online()) {
            val queue = offlineQueue
            if (queue != null) {
                queue.enqueue(
                    QueueEntry(
                        id = UUID.randomUUID().toString(),
                        featureId = prepared.featureId,
                        fingerprint = prepared.fingerprint,
                        fieldSnapshot = prepared.fieldSnapshot,
                        itemSnapshot = prepared.itemSnapshot,
                        queuedAt = System.currentTimeMillis()
                    )
                )
                log.started(prepared.featureId, "offline.queue", emptyMap())
                log.completed(prepared.featureId, "offline.queue", "queued")
                return Outcome.Message(
                    "Queued: it will run when the connection returns"
                )
            }
        }
        synchronized(inFlight) {
            if (!inFlight.add(prepared.featureId)) return Outcome.Busy
        }
        try {
            return runResolved(prepared.featureId, prepared.action, prepared.resolvedFull)
        } finally {
            synchronized(inFlight) { inFlight.remove(prepared.featureId) }
        }
    }

    /**
     * Run every queued action the current spec still authorizes,
     * in queue order, and drop the rest. Called by the service
     * when connectivity returns. Returns how many entries ran to
     * a non-Busy outcome. A queued action whose fingerprint no
     * longer resolves in the active spec is dropped as revoked:
     * it is never retried and never run on stale authority.
     */
    fun drainQueue(currentSpecProvider: () -> ValidatedSpec?): Int {
        val queue = offlineQueue ?: return 0
        val current = currentSpecProvider() ?: return 0
        var ran = 0
        for (entry in queue.entries()) {
            var executed = false
            val ownerNodes = ownerNodesFor(entry.featureId, current)
            if (ownerNodes != null) {
                val candidates = authorizedCandidates(entry.featureId, current)
                for ((candidate, mods) in candidates) {
                    val resolved = resolve(
                        candidate, entry.fieldSnapshot, entry.itemSnapshot
                    ) ?: continue
                    if (fingerprintOf(candidate, resolved) != entry.fingerprint) {
                        continue
                    }
                    val prepared = prepareCore(
                        featureId = entry.featureId,
                        specVersion = current.specVersion,
                        action = candidate,
                        modifiers = mods.copy(queueWhenOnline = false),
                        fieldValues = entry.fieldSnapshot,
                        itemValues = entry.itemSnapshot,
                        ownerNodes = ownerNodes
                    ) ?: continue
                    val outcome = executePrepared(prepared, currentSpecProvider)
                    executed = outcome !is Outcome.Busy
                    break
                }
            }
            if (!executed) {
                log.started(entry.featureId, "offline.queue", emptyMap())
                log.failed(entry.featureId, "offline.queue", "revoked")
            }
            queue.remove(entry.id)
            if (executed) ran++
        }
        return ran
    }

    /** The node list that owns actions prepared under [ownerId]:
     * a feature, a "screen:<id>" shell screen, a "dialog:<id>"
     * dialog definition or the "shell:" frame owner (generation
     * 3: the drawer and the fabs, which own no nodes of their own
     * and authorize through [authorizedCandidates] instead). Null
     * when the owner is gone or disabled. */
    private fun ownerNodesFor(
        ownerId: String,
        current: ValidatedSpec
    ): List<FeatureNode>? = when {
        ownerId.startsWith("shell:") -> emptyList()
        ownerId.startsWith("screen:") -> {
            val screenId = ownerId.removePrefix("screen:")
            if (screenId in current.disabledIds) {
                null
            } else {
                current.activeShell.screens[screenId]?.nodes
            }
        }
        ownerId.startsWith("dialog:") -> {
            current.gen2?.dialogs?.get(ownerId.removePrefix("dialog:"))?.nodes
        }
        else -> {
            val feature = current.features.firstOrNull { it.id == ownerId }
            if (feature == null || !feature.visible) null else feature.nodes
        }
    }

    /** Every action occurrence that could authorize a prepared
     * action for [ownerId] in [current]: the owner's own actions,
     * plus every dialog's and menu's actions, because a dialog or
     * menu opened from this owner executes its own actions under
     * the owner's id. Generation 3 adds the shell frame's actions
     * on the same reasoning: the drawer and the fabs belong to
     * the frame around every owner, so their actions authorize
     * under whichever owner is showing when they are tapped. */
    private fun authorizedCandidates(
        ownerId: String,
        current: ValidatedSpec
    ): List<Pair<FeatureAction, ActionModifiers>> {
        val ownerNodes = ownerNodesFor(ownerId, current) ?: return emptyList()
        val all = mutableListOf<Pair<FeatureAction, ActionModifiers>>()
        all += ActionWalk.actionsIn(ownerNodes)
        current.gen2?.dialogs?.values?.forEach {
            all += ActionWalk.actionsIn(it.nodes)
        }
        current.gen2?.menus?.values?.forEach { def ->
            def.items.forEach { all += it.action to it.modifiers }
        }
        val shell = current.shell
        if (shell != null) {
            shell.drawer?.let { drawer ->
                (drawer.items + drawer.footer).forEach {
                    all += it.action to it.modifiers
                }
            }
            shell.fab?.let { all += it.action to it.modifiers }
            shell.screens.values.forEach { screen ->
                screen.fab?.let { all += it.action to it.modifiers }
            }
        }
        return all
    }

    private fun isStillAuthorized(
        prepared: PreparedAction,
        current: ValidatedSpec
    ): Boolean {
        val candidates = authorizedCandidates(prepared.featureId, current)
        if (candidates.isEmpty()) return false
        return candidates.any { (candidate, _) ->
            val resolved = resolve(
                candidate, prepared.fieldSnapshot, prepared.itemSnapshot,
                prepared.paramSnapshot
            )
            resolved != null &&
                fingerprintOf(candidate, resolved) == prepared.fingerprint
        }
    }

    /** The resolved form of one action against one field map. */
    data class Resolved(
        val params: Map<String, String> = emptyMap(),
        val url: String? = null,
        val host: String? = null,
        val fieldSnapshot: Map<String, String> = emptyMap(),
        val itemSnapshot: Map<String, String> = emptyMap(),
        /** Grammar generation 4: the screen params used during
         * resolution, recorded like the field snapshot. */
        val paramSnapshot: Map<String, String> = emptyMap(),
        /** The resolved target deployment id, for actions whose
         * target comes from an [IdRef]. */
        val deploymentId: String? = null,
        /** The resolved display text, for value-carrying actions. */
        val value: String? = null,
        /** FormSubmit: the wrapped action's resolution. */
        val inner: Resolved? = null,
        val innerFingerprint: String? = null,
        /** ActionChain: the steps' resolutions and fingerprints. */
        val steps: List<Resolved> = emptyList(),
        val stepFingerprints: List<String> = emptyList()
    )

    private fun resolveIdRef(
        idRef: IdRef,
        fieldValues: Map<String, String>,
        itemValues: Map<String, String>,
        usedFields: MutableMap<String, String>,
        usedItems: MutableMap<String, String>
    ): String? {
        val id = when (idRef) {
            is IdRef.Fixed -> idRef.id
            is IdRef.FromField -> {
                val v = fieldValues[idRef.fieldId] ?: return null
                usedFields[idRef.fieldId] = v
                v
            }
            is IdRef.FromItem -> {
                val v = itemValues[idRef.path] ?: return null
                usedItems[idRef.path] = v
                v
            }
        }
        return if (FeatureGrammar.GENERAL_ID.matches(id)) id else null
    }

    private fun resolveParams(
        params: Map<String, ParamValue>,
        fieldValues: Map<String, String>,
        itemValues: Map<String, String>,
        screenParams: Map<String, String>,
        usedFields: MutableMap<String, String>,
        usedItems: MutableMap<String, String>,
        usedParams: MutableMap<String, String>
    ): Map<String, String>? {
        val out = mutableMapOf<String, String>()
        for ((name, pv) in params) {
            when (pv) {
                is ParamValue.Literal -> out[name] = pv.value
                is ParamValue.FromField -> {
                    val v = fieldValues[pv.fieldId] ?: return null
                    out[name] = v
                    usedFields[pv.fieldId] = v
                }
                is ParamValue.FromItem -> {
                    val v = itemValues[pv.path] ?: return null
                    out[name] = v
                    usedItems[pv.path] = v
                }
                is ParamValue.FromParam -> {
                    val v = screenParams[pv.name] ?: return null
                    out[name] = v
                    usedParams[pv.name] = v
                }
            }
        }
        return out
    }

    private fun resolve(
        action: FeatureAction,
        fieldValues: Map<String, String>,
        itemValues: Map<String, String>,
        screenParams: Map<String, String> = emptyMap()
    ): Resolved? {
        val usedFields = mutableMapOf<String, String>()
        val usedItems = mutableMapOf<String, String>()
        val usedParams = mutableMapOf<String, String>()
        fun base(
            params: Map<String, String> = emptyMap(),
            url: String? = null,
            host: String? = null,
            deploymentId: String? = null,
            value: String? = null,
            inner: Resolved? = null,
            innerFingerprint: String? = null,
            steps: List<Resolved> = emptyList(),
            stepFingerprints: List<String> = emptyList()
        ) = Resolved(
            params = params,
            url = url,
            host = host,
            fieldSnapshot = usedFields.toMap(),
            itemSnapshot = usedItems.toMap(),
            paramSnapshot = usedParams.toMap(),
            deploymentId = deploymentId,
            value = value,
            inner = inner,
            innerFingerprint = innerFingerprint,
            steps = steps,
            stepFingerprints = stepFingerprints
        )
        return when (action) {
            is FeatureAction.CapabilityInvoke -> {
                val params = resolveParams(
                    action.params, fieldValues, itemValues, screenParams,
                    usedFields, usedItems, usedParams
                ) ?: return null
                base(params = params)
            }
            is FeatureAction.UrlOpen -> {
                val effective = fieldValues +
                    itemValues.mapKeys { "item.${it.key}" }
                val r = UrlTemplate.resolve(action.template, effective)
                    ?: return null
                for (ph in UrlTemplate.placeholders(action.template)) {
                    if (ph.startsWith("item.")) {
                        val path = ph.removePrefix("item.")
                        itemValues[path]?.let { usedItems[path] = it }
                    } else {
                        fieldValues[ph]?.let { usedFields[ph] = it }
                    }
                }
                base(url = r.url, host = r.host)
            }
            is FeatureAction.Deployment -> base(deploymentId = action.deploymentId)
            is DeploymentRefAction -> {
                val id = resolveIdRef(
                    action.id, fieldValues, itemValues, usedFields, usedItems
                ) ?: return null
                base(deploymentId = id)
            }
            is DeploymentCreate -> {
                val params = resolveParams(
                    action.params, fieldValues, itemValues, screenParams,
                    usedFields, usedItems, usedParams
                ) ?: return null
                // Grammar generation 4: the template may be named
                // by a screen param; the effective id is what the
                // fingerprint and the ops call both use.
                val effectiveTemplate = if (action.templateParam != null) {
                    val v = screenParams[action.templateParam] ?: return null
                    usedParams[action.templateParam] = v
                    v
                } else {
                    action.templateId
                }
                if (effectiveTemplate.isBlank()) return null
                base(params = params, deploymentId = effectiveTemplate)
            }
            is DeploymentCreateFull -> {
                val params = resolveParams(
                    action.params, fieldValues, itemValues, screenParams,
                    usedFields, usedItems, usedParams
                ) ?: return null
                base(params = params)
            }
            is FeatureAction.NavDeployment -> base(deploymentId = action.deploymentId)
            is NavDeploymentRef -> {
                val id = resolveIdRef(
                    action.id, fieldValues, itemValues, usedFields, usedItems
                ) ?: return null
                base(deploymentId = id)
            }
            is ClipboardCopy, is ShareText, is ToastShow -> {
                val value = when (action) {
                    is ClipboardCopy -> action.value
                    is ShareText -> action.value
                    else -> (action as ToastShow).text
                }
                val scope = EvalScope(
                    fields = fieldValues,
                    item = itemValues.mapValues { it.value as Any? },
                    params = screenParams
                )
                base(value = ValueResolve.resolveText(value, scope, dataEnv))
            }
            is NavScreen -> {
                // Grammar generation 4: resolve the params the
                // target screen is opened with, against the same
                // scope a display value would see.
                val scope = EvalScope(
                    fields = fieldValues,
                    item = itemValues.mapValues { it.value as Any? },
                    params = screenParams
                )
                val resolved = mutableMapOf<String, String>()
                for ((name, v) in action.params) {
                    resolved[name] = ValueResolve.resolveText(v, scope, dataEnv)
                    if (v is Gen2Value.ParamRef) {
                        screenParams[v.name]?.let { usedParams[v.name] = it }
                    }
                }
                base(params = resolved)
            }
            is ListMove -> {
                val itemId = itemValues["id"] ?: return null
                usedItems["id"] = itemId
                base(params = mapOf("itemId" to itemId))
            }
            is FormSubmit -> {
                val innerResolved = resolve(
                    action.action, fieldValues, itemValues, screenParams
                ) ?: return null
                // The inner resolution already recorded its used
                // fields and items into its own snapshot; the
                // wrapper's snapshot is the full field map, because
                // the form gate reads every form field.
                val innerFingerprint = fingerprintOf(action.action, innerResolved)
                Resolved(
                    params = innerResolved.params,
                    url = innerResolved.url,
                    host = innerResolved.host,
                    // The wrapper's snapshot is the full field map:
                    // the form gate reads every form field, so a
                    // candidate in a newer spec must be resolved
                    // against all of them to compare fingerprints.
                    fieldSnapshot = fieldValues,
                    itemSnapshot = innerResolved.itemSnapshot,
                    paramSnapshot = innerResolved.paramSnapshot,
                    deploymentId = innerResolved.deploymentId,
                    value = innerResolved.value,
                    inner = innerResolved,
                    innerFingerprint = innerFingerprint
                )
            }
            is ActionChain -> {
                val stepResolved = mutableListOf<Resolved>()
                val stepFingerprints = mutableListOf<String>()
                for (step in action.steps) {
                    val r = resolve(
                        step.action, fieldValues, itemValues, screenParams
                    ) ?: return null
                    stepResolved.add(r)
                    stepFingerprints.add(fingerprintOf(step.action, r))
                    usedFields.putAll(r.fieldSnapshot)
                    usedItems.putAll(r.itemSnapshot)
                    usedParams.putAll(r.paramSnapshot)
                }
                base(steps = stepResolved, stepFingerprints = stepFingerprints)
            }
            is FeatureAction.NavConsole, is NavBack, is ScreenRefresh,
            is DialogClose, is NavDiagnostics -> base()
            is NavTabAction, is NavLink,
            is DialogOpen, is MenuOpen, is MonitorToggle -> base()
        }
    }

    private fun destString(dest: TabDest): String = when (dest) {
        is TabDest.Native -> dest.name
        is TabDest.Feature -> "feature:${dest.id}"
        is TabDest.Screen -> "screen:${dest.id}"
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
            is DeploymentRefAction ->
                canonical.append("ref|").append(action.type).append('|')
                    .append(resolved.deploymentId ?: "").append('|')
                    .append(action.windowDays)
            is DeploymentCreate -> {
                canonical.append("deployment.createFromTemplate|")
                    .append(resolved.deploymentId ?: action.templateId)
                for ((name, value) in resolved.params.toSortedMap()) {
                    canonical.append('|').append(name).append('=').append(value)
                }
            }
            is DeploymentCreateFull -> {
                canonical.append(
                    if (action.kind == "git") {
                        "deployment.createFromGit|"
                    } else {
                        "deployment.createFromBundle|"
                    }
                )
                for ((name, value) in resolved.params.toSortedMap()) {
                    canonical.append('|').append(name).append('=').append(value)
                }
            }
            is FeatureAction.UrlOpen ->
                canonical.append("url.open|").append(resolved.url ?: "")
            is FeatureAction.NavConsole -> canonical.append("nav.console")
            is FeatureAction.NavDeployment ->
                canonical.append("nav.deployment|").append(action.deploymentId)
            is NavDeploymentRef ->
                canonical.append("nav.deployment|")
                    .append(resolved.deploymentId ?: "")
            is NavBack -> canonical.append("nav.back")
            is NavScreen -> {
                canonical.append("nav.screen|").append(action.screenId)
                for ((name, value) in resolved.params.toSortedMap()) {
                    canonical.append('|').append(name).append('=').append(value)
                }
            }
            is NavDiagnostics -> canonical.append("nav.diagnostics")
            is NavTabAction ->
                canonical.append("nav.tab|").append(destString(action.dest))
            is NavLink -> canonical.append("nav.link|").append(action.linkId)
            is ClipboardCopy ->
                canonical.append("clipboard.copy|").append(resolved.value ?: "")
            is ShareText ->
                canonical.append("share.text|").append(resolved.value ?: "")
            is ToastShow ->
                canonical.append("toast.show|").append(resolved.value ?: "")
            is ScreenRefresh -> canonical.append("screen.refresh")
            is FormSubmit ->
                canonical.append("form.submit|").append(action.formId).append('|')
                    .append(resolved.innerFingerprint ?: "")
            is ActionChain ->
                canonical.append("action.chain|")
                    .append(resolved.stepFingerprints.joinToString(","))
            is DialogOpen -> canonical.append("dialog.open|").append(action.dialogId)
            is DialogClose -> canonical.append("dialog.close")
            is MenuOpen -> canonical.append("menu.open|").append(action.menuId)
            is MonitorToggle ->
                canonical.append(if (action.arm) "monitor.arm|" else "monitor.disarm|")
                    .append(action.monitorId)
            is ListMove ->
                canonical.append("list.move|").append(action.listKey).append('|')
                    .append(action.direction).append('|')
                    .append(resolved.params["itemId"] ?: "")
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
    ): String? = confirmationText(action, fieldValues, emptyMap())

    private fun confirmationText(
        action: FeatureAction,
        fieldValues: Map<String, String>,
        itemValues: Map<String, String>,
        screenParams: Map<String, String> = emptyMap()
    ): String? = when (action) {
        is FeatureAction.Deployment -> deploymentText(action.type, action.deploymentId)
        is DeploymentRefAction -> {
            val usedFields = mutableMapOf<String, String>()
            val usedItems = mutableMapOf<String, String>()
            val id = resolveIdRef(action.id, fieldValues, itemValues, usedFields, usedItems)
            if (id == null) {
                null
            } else if (action.type == "deployment.delete") {
                "Delete deployment $id? It stays restorable from " +
                    "Settings for ${action.windowDays} days."
            } else {
                deploymentText(action.type, id)
            }
        }
        is DeploymentCreate -> {
            val effective = if (action.templateParam != null) {
                screenParams[action.templateParam]
            } else {
                action.templateId
            }
            if (effective.isNullOrBlank()) {
                null
            } else {
                "Create a deployment from the $effective template?"
            }
        }
        is DeploymentCreateFull -> {
            val resolved = resolve(action, fieldValues, itemValues, screenParams)
            if (resolved == null) {
                null
            } else {
                val name = resolved.params["name"]?.takeIf { it.isNotBlank() }
                    ?: "a deployment"
                if (action.kind == "git") {
                    "Create $name from ${resolved.params["gitUrl"] ?: "a git URL"}?"
                } else {
                    val bundle = resolved.params["bundle"]
                        ?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                        ?: "the picked bundle"
                    "Create $name from the bundle $bundle?"
                }
            }
        }
        is FeatureAction.UrlOpen -> {
            val effective = fieldValues + itemValues.mapKeys { "item.${it.key}" }
            val resolved = UrlTemplate.resolve(action.template, effective)
            if (resolved == null) null
            else "Open ${resolved.url} in your browser? Host: ${resolved.host}"
        }
        is FeatureAction.CapabilityInvoke -> {
            val resolved = resolve(action, fieldValues, itemValues, screenParams)
            if (resolved == null) null
            else {
                val desc = registry.description(action.capabilityId)
                    ?: "Run ${action.capabilityId}?"
                if (resolved.params.isEmpty()) desc
                else desc + " (" + resolved.params.entries
                    .joinToString(", ") { "${it.key}: ${it.value}" } + ")"
            }
        }
        is FormSubmit -> confirmationText(
            action.action, fieldValues, itemValues, screenParams
        )
        is ActionChain -> {
            val first = action.steps.firstOrNull()?.let {
                confirmationText(it.action, fieldValues, itemValues, screenParams)
            }
            if (first == null) null
            else if (action.steps.size == 1) first
            else "$first (step 1 of ${action.steps.size})"
        }
        else -> null
    }

    private fun deploymentText(type: String, deploymentId: String): String? =
        when (type) {
            "deployment.start" -> "Start deployment $deploymentId?"
            "deployment.stop" -> "Stop deployment $deploymentId?"
            "deployment.restart" -> "Restart deployment $deploymentId?"
            "deployment.snapshot" -> "Snapshot deployment $deploymentId?"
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
    private fun runResolved(
        featureId: String,
        action: FeatureAction,
        resolved: Resolved
    ): Outcome = when (action) {
        is FeatureAction.CapabilityInvoke -> {
            log.started(featureId, "capability.invoke", resolved.params)
            when (val r = registry.invoke(action.capabilityId, resolved.params)) {
                is CapabilityResult.Value -> {
                    log.completed(featureId, "capability.invoke")
                    if (r.sensitive) Outcome.Sensitive(r.text)
                    else Outcome.Message(r.text)
                }
                is CapabilityResult.Unavailable -> {
                    log.completed(featureId, "capability.invoke", "unavailable")
                    Outcome.Message(r.reason)
                }
                is CapabilityResult.Failure -> {
                    log.failed(featureId, "capability.invoke", r.reason)
                    Outcome.Failed(r.reason)
                }
            }
        }
        is FeatureAction.Deployment ->
            runDeployment(featureId, action.type, action.deploymentId, 7)
        is DeploymentRefAction -> {
            val id = resolved.deploymentId
            if (id == null) {
                Outcome.Failed("deployment could not be resolved")
            } else {
                runDeployment(featureId, action.type, id, action.windowDays)
            }
        }
        is DeploymentCreate -> {
            val effectiveTemplate = resolved.deploymentId ?: action.templateId
            log.started(
                featureId, "deployment.createFromTemplate",
                mapOf("template" to effectiveTemplate) + resolved.params
            )
            try {
                val message = deployments.createFromTemplate(
                    effectiveTemplate, resolved.params
                )
                log.completed(featureId, "deployment.createFromTemplate")
                Outcome.Message(message)
            } catch (e: Exception) {
                val reason = e.message ?: "template creation failed"
                log.failed(featureId, "deployment.createFromTemplate", reason)
                Outcome.Failed(reason)
            }
        }
        is DeploymentCreateFull -> {
            val type = if (action.kind == "git") {
                "deployment.createFromGit"
            } else {
                "deployment.createFromBundle"
            }
            log.started(featureId, type, resolved.params)
            try {
                val message = if (action.kind == "git") {
                    deployments.createFromGit(resolved.params)
                } else {
                    deployments.createFromBundle(resolved.params)
                }
                log.completed(featureId, type)
                Outcome.Message(message)
            } catch (e: Exception) {
                val reason = e.message ?: "creation failed"
                log.failed(featureId, type, reason)
                Outcome.Failed(reason)
            }
        }
        is FeatureAction.NavConsole -> {
            log.started(featureId, "nav.console", emptyMap())
            log.completed(featureId, "nav.console")
            Outcome.Navigate(NavTarget.Console)
        }
        is FeatureAction.NavDeployment -> {
            log.started(
                featureId, "nav.deployment",
                mapOf("deploymentId" to action.deploymentId)
            )
            log.completed(featureId, "nav.deployment")
            Outcome.Navigate(NavTarget.DeploymentDetail(action.deploymentId))
        }
        is NavDeploymentRef -> {
            val id = resolved.deploymentId
            if (id == null) {
                Outcome.Failed("deployment could not be resolved")
            } else {
                log.started(featureId, "nav.deployment", mapOf("deploymentId" to id))
                log.completed(featureId, "nav.deployment")
                Outcome.Navigate(NavTarget.DeploymentDetail(id))
            }
        }
        is NavScreen -> Outcome.Navigate(
            NavTarget.Screen(action.screenId, resolved.params)
        )
        is NavDiagnostics -> {
            log.started(featureId, "nav.diagnostics", emptyMap())
            log.completed(featureId, "nav.diagnostics")
            Outcome.Navigate(NavTarget.Diagnostics)
        }
        is NavTabAction -> Outcome.Navigate(NavTarget.Tab(action.dest))
        is NavLink -> Outcome.Navigate(NavTarget.Link(action.linkId))
        is NavBack -> Outcome.Navigate(NavTarget.Back)
        is FeatureAction.UrlOpen -> {
            log.started(featureId, "url.open", emptyMap())
            val url = resolved.url
            val host = resolved.host
            if (url == null || host == null) {
                val reason = "url could not be resolved safely"
                log.failed(featureId, "url.open", reason)
                Outcome.Failed(reason)
            } else {
                log.completed(featureId, "url.open")
                Outcome.OpenUrl(url, host)
            }
        }
        is ClipboardCopy -> Outcome.CopyText(resolved.value ?: "")
        is ShareText -> Outcome.ShareText(resolved.value ?: "")
        is ToastShow -> Outcome.Message(resolved.value ?: "")
        is ScreenRefresh -> Outcome.Refresh
        is DialogOpen -> Outcome.OpenDialog(action.dialogId)
        is DialogClose -> Outcome.CloseDialog
        is MenuOpen -> Outcome.OpenMenu(action.menuId)
        is MonitorToggle -> {
            val type = if (action.arm) "monitor.arm" else "monitor.disarm"
            log.started(featureId, type, mapOf("monitor" to action.monitorId))
            try {
                val message = monitorToggle(action.monitorId, action.arm)
                log.completed(featureId, type)
                Outcome.Message(message)
            } catch (e: Exception) {
                val reason = e.message ?: "monitor control failed"
                log.failed(featureId, type, reason)
                Outcome.Failed(reason)
            }
        }
        is ListMove -> {
            val itemId = resolved.params["itemId"]
            if (itemId == null) {
                Outcome.Failed("the item is gone")
            } else {
                Outcome.MoveInList(action.listKey, itemId, action.direction)
            }
        }
        is FormSubmit -> {
            val inner = resolved.inner
            if (inner == null) {
                Outcome.Failed("the form action could not be resolved")
            } else {
                runResolved(featureId, action.action, inner)
            }
        }
        is ActionChain -> {
            // Steps run in order; a failure or a sensitive result
            // stops the chain and becomes its outcome.
            var last: Outcome = Outcome.Message("Done")
            var stop: Outcome? = null
            for ((index, step) in action.steps.withIndex()) {
                if (stop != null) break
                val stepResolved = resolved.steps.getOrNull(index)
                if (stepResolved == null) {
                    stop = Outcome.Failed("a step could not be resolved")
                    break
                }
                val outcome = runResolved(featureId, step.action, stepResolved)
                last = outcome
                if (outcome is Outcome.Failed || outcome is Outcome.Sensitive) {
                    stop = outcome
                }
            }
            stop ?: last
        }
    }

    private fun run(
        feature: ValidatedFeature,
        action: FeatureAction,
        fieldValues: Map<String, String>
    ): Outcome = when (action) {
        is FeatureAction.CapabilityInvoke -> runCapability(feature, action, fieldValues)
        is FeatureAction.Deployment ->
            runDeployment(feature.id, action.type, action.deploymentId, 7)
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
        else -> {
            val resolved = resolve(action, fieldValues, emptyMap())
            if (resolved == null) {
                Outcome.Failed("action could not be resolved")
            } else {
                runResolved(feature.id, action, resolved)
            }
        }
    }

    private fun runCapability(
        feature: ValidatedFeature,
        action: FeatureAction.CapabilityInvoke,
        fieldValues: Map<String, String>
    ): Outcome {
        val resolved = resolve(action, fieldValues, emptyMap())
            ?: return Outcome.Failed("action could not be resolved")
        log.started(feature.id, "capability.invoke", resolved.params)
        return when (val r = registry.invoke(action.capabilityId, resolved.params)) {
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
        type: String,
        deploymentId: String,
        windowDays: Int
    ): Outcome {
        log.started(featureId, type, mapOf("deploymentId" to deploymentId))
        if (!deployments.exists(deploymentId)) {
            val reason = "deployment not found: $deploymentId"
            log.failed(featureId, type, reason)
            return Outcome.Failed(reason)
        }
        return try {
            val message = when (type) {
                "deployment.start" -> deployments.start(deploymentId)
                "deployment.stop" -> deployments.stop(deploymentId)
                "deployment.restart" -> deployments.restart(deploymentId)
                "deployment.snapshot" -> deployments.snapshot(deploymentId)
                "deployment.delete" -> deployments.delete(deploymentId, windowDays)
                else -> {
                    val reason = "unknown deployment action: $type"
                    log.failed(featureId, type, reason)
                    return Outcome.Failed(reason)
                }
            }
            log.completed(featureId, type)
            Outcome.Message(message)
        } catch (e: Exception) {
            val reason = e.message ?: "deployment action failed"
            log.failed(featureId, type, reason)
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
