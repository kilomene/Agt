package com.novainc.agt.features

/**
 * FeatureHost document model and grammar constants.
 *
 * A feature spec is one signed JSON document per device. The grammar is
 * a closed set: node types, binding sources, field kinds and action
 * types are exactly the ones listed here, and anything outside the set
 * is handled by the validation tiers in [FeatureValidator], never by
 * extending the grammar at runtime. There is no shell action, no probe
 * binding and no markup node, by design and permanently.
 *
 * JSON shapes (all objects; field names are part of the format):
 *
 * Envelope: {specFormat, specVersion, deviceId, issuedAt,
 *   minCoreVersion, rollbackOf?, disabled: [featureId], features: []}
 *
 * Feature: {id, title, icon, version, minCoreVersion?,
 *   requires?: {addons?: [id], deployments?: [id]}, nodes: []}
 *
 * Nodes:
 *   {"type":"section","title":str}
 *   {"type":"text","text":str}
 *   {"type":"status","binding":{"source":"deployment"|"addon","id":str}}
 *   {"type":"keyValue","label":str,
 *      "value":str | {"binding":{...}} | {"field":fieldId}}
 *   {"type":"field","id":slug,"label":str,"kind":"slug"|"text",
 *      "initial"?:str}
 *   {"type":"button","label":str,"icon"?:str,"action":{...}}
 *   {"type":"divider"}
 *
 * Actions:
 *   {"type":"capability.invoke","capability":id,
 *      "params":{name: str | {"field":fieldId}}}
 *   {"type":"deployment.start"|"deployment.stop"|"deployment.restart"|
 *      "deployment.snapshot","deploymentId":str}
 *   {"type":"nav.console"}
 *   {"type":"nav.deployment","deploymentId":str}
 *   {"type":"url.open","url":template}
 */
object FeatureGrammar {
    /** The only specFormat this build understands. */
    const val SPEC_FORMAT = 1

    /** Whole-document size cap, in bytes of the raw body (spec section 4). */
    const val MAX_DOC_BYTES = 256 * 1024

    /** Every number in a document is an integer within plus/minus 2^53. */
    const val MAX_ABS_INT = 9007199254740992L // 2^53

    val SLUG = Regex("^[a-z0-9][a-z0-9-]{0,31}$")

    /**
     * Deployment ids are UUIDs (36 chars), longer than a slug; add-on
     * ids and feature ids use [SLUG], deployment references use this.
     */
    val GENERAL_ID = Regex("^[A-Za-z0-9][A-Za-z0-9-]{0,63}$")

    val NODE_TYPES = setOf(
        "section", "text", "status", "keyValue", "field", "button", "divider"
    )

    val BINDING_SOURCES = setOf("deployment", "addon")

    val FIELD_KINDS = setOf("slug", "text")

    val ACTION_TYPES = setOf(
        "capability.invoke",
        "deployment.start", "deployment.stop", "deployment.restart",
        "deployment.snapshot",
        "nav.console", "nav.deployment",
        "url.open"
    )

    /** Actions that mutate device state and always need confirmation. */
    val MUTATING_ACTIONS = setOf(
        "deployment.start", "deployment.stop", "deployment.restart",
        "deployment.snapshot"
    )
}

/** A binding to local app state. Bindings never execute anything. */
data class Binding(val source: String, val id: String)

/** Where a keyValue node's displayed value comes from. */
sealed class ValueSource {
    data class Static(val text: String) : ValueSource()
    data class Bound(val binding: Binding, val targetAvailable: Boolean) : ValueSource()
    data class FieldRef(val fieldId: String) : ValueSource()
}

/** A capability parameter value: a validated literal or a field binding. */
sealed class ParamValue {
    data class Literal(val value: String) : ParamValue()
    data class FromField(val fieldId: String) : ParamValue()
}

sealed class FeatureAction {
    data class CapabilityInvoke(
        val capabilityId: String,
        val params: Map<String, ParamValue>
    ) : FeatureAction()

    /** deployment.start / stop / restart / snapshot. */
    data class Deployment(val type: String, val deploymentId: String) : FeatureAction()

    object NavConsole : FeatureAction()
    data class NavDeployment(val deploymentId: String) : FeatureAction()

    /** The raw, validated template; field values substitute at tap time. */
    data class UrlOpen(val template: String) : FeatureAction()
}

sealed class FeatureNode {
    data class Section(val title: String) : FeatureNode()
    data class Text(val text: String) : FeatureNode()
    data class Status(val binding: Binding, val targetAvailable: Boolean) : FeatureNode()
    data class KeyValue(val label: String, val value: ValueSource) : FeatureNode()
    data class Field(
        val id: String,
        val label: String,
        val kind: String,
        val initial: String?
    ) : FeatureNode()

    data class Button(
        val label: String,
        val icon: String?,
        val action: FeatureAction
    ) : FeatureNode()

    object Divider : FeatureNode()
}

data class FeatureRequires(
    val addons: List<String> = emptyList(),
    val deployments: List<String> = emptyList()
)

data class ValidatedFeature(
    val id: String,
    val title: String,
    /** Icon name after validation; an unknown name becomes the default. */
    val icon: String,
    val iconWasSubstituted: Boolean,
    val version: Long,
    val minCoreVersion: Long?,
    val requires: FeatureRequires,
    val nodes: List<FeatureNode>,
    /** True when the feature's minCoreVersion is above this app build. */
    val hiddenByCoreVersion: Boolean,
    /** True when the envelope's disabled list names this feature. */
    val disabled: Boolean
) {
    val visible: Boolean get() = !hiddenByCoreVersion && !disabled
}

/** One Tier 1 rejection: a single feature refused, with the reason. */
data class FeatureRejection(val featureRef: String, val reason: String)

/**
 * A document that passed Tier 0 and per-feature validation. Features
 * that failed Tier 1 are absent from [features] and recorded in
 * [rejectedFeatures]; nodes dropped by Tier 2 are absent from their
 * feature's node list and recorded in [nodeNotes]. An accepted document
 * may legitimately contain zero features.
 */
data class ValidatedSpec(
    val specFormat: Long,
    val specVersion: Long,
    val deviceId: String,
    val issuedAt: Long?,
    val minCoreVersion: Long,
    val rollbackOf: Long?,
    val disabledIds: Set<String>,
    val features: List<ValidatedFeature>,
    val rejectedFeatures: List<FeatureRejection>,
    val nodeNotes: List<String>
) {
    val visibleFeatures: List<ValidatedFeature> get() = features.filter { it.visible }
}
