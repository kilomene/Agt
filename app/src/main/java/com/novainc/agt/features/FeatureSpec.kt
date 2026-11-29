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
    /** The original specFormat: features only, no shell section. */
    const val SPEC_FORMAT = 1

    /**
     * The shell specFormat: the document may also carry a "shell"
     * section describing the app's own structure (bottom navigation
     * tabs and spec-defined screens) so the structure is data, not
     * compiled code. Builds that predate the shell reject format 2
     * at Tier 0 and keep their cached format 1 spec, so publishing
     * a shell spec can never break an older app.
     */
    const val SPEC_FORMAT_SHELL = 2

    /**
     * Grammar generation 2 (owner order 2026-11-28): the document
     * may use the full node, action, field and data grammar in
     * [GEN2_NODE_TYPES], [GEN2_ACTION_TYPES], [GEN2_FIELD_KINDS] and
     * [DATA_SOURCES], plus top-level components, dialogs, menus,
     * monitors and a deployMenu section. The grammar stays closed:
     * generation 2 is a bigger fixed set, audited the same way, with
     * the same permanent exclusions (no WebView, no remote HTML, no
     * arbitrary code or shell from a spec, no raw intents). Format 3
     * requires a build that carries this grammar; older builds
     * reject it at Tier 0 and keep their cached spec.
     */
    const val SPEC_FORMAT_GEN2 = 3

    /**
     * Grammar generation 3 (owner order 2026-11-28): the document
     * may additionally carry a shell drawer, badges on shell tabs,
     * a floating action button on shell screens (per-screen or
     * shell-wide), and a top-level "icons" map defining spec icons
     * from SVG path data (GRAMMAR-GEN3.md). Exactly those four
     * additions; the node, action, field and source sets are
     * unchanged from generation 2, and the same permanent
     * exclusions hold. Format 4 requires a build that carries this
     * grammar; older builds reject it at Tier 0 and keep their
     * cached spec.
     */
    const val SPEC_FORMAT_GEN3 = 4

    /**
     * Grammar generation 4 (owner order 2026-11-28): every screen
     * in the app is a spec screen; there are no native screens.
     * Format 5 adds the deployment creation actions, the envRows
     * and file field kinds, the terminal node, the templates data
     * source and formal screen params, and removes the native tab
     * destinations and the embed node (GRAMMAR-GEN4.md). The app
     * ships a built-in default spec in this format that defines
     * the entire surface. Format 5 requires a build that carries
     * this grammar; older builds reject it at Tier 0 and keep
     * their cached spec.
     */
    const val SPEC_FORMAT_GEN4 = 5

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
        "section", "text", "status", "keyValue", "field", "button", "divider",
        "embed"
    )

    /**
     * The native app surfaces an embed node may place inside a spec
     * screen. Each target is an existing compiled screen used as a
     * block; the spec arranges blocks and nodes, it does not invent
     * surfaces. A target outside this set is a Tier 2 skip.
     */
    val EMBED_TARGETS = setOf(
        "home", "deployments", "console", "agent", "templates"
    )

    /** The native destinations a shell tab may name directly. */
    val NATIVE_TABS = setOf(
        "home", "deployments", "console", "agent", "templates", "settings"
    )

    /** Bottom bar sanity cap: more tabs than this is a bad shell. */
    const val MAX_TABS = 7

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

    // ---- Grammar generation 2 (specFormat 3) ----

    /** Generation 2 node types, in addition to [NODE_TYPES]. The
     * contract is GRAMMAR-GEN2.md; a name outside both sets is a
     * Tier 2 skip, exactly as in generation 1. */
    val GEN2_NODE_TYPES = setOf(
        // Tier 1: display
        "heading", "caption", "linkText", "monoText", "quote",
        "bulletList", "numberList", "checkList",
        "statusDot", "labeledDivider", "spacer",
        "iconLabel", "avatarGroup", "copyText",
        "image", "badge", "chipRow",
        "progressBar", "progressRing", "meter",
        "banner", "skeleton", "emptyState", "errorState",
        // Tier 2: layout and richer screens
        "row", "column", "grid", "card", "collapsible", "screenTabs",
        "carousel", "stickyFooter", "timeline", "calendar",
        "fileBrowser", "exportButton",
        // Tier 3: data and advanced blocks
        "chart", "list", "table", "logView", "sensitiveValue",
        "qrCode", "mediaPlayer", "screenshotView",
        // Structure
        "form", "flow", "use", "conditional"
    )

    /** Generation 2 action types, in addition to [ACTION_TYPES]. */
    val GEN2_ACTION_TYPES = setOf(
        "deployment.delete", "deployment.createFromTemplate",
        "nav.screen", "nav.tab", "nav.back", "nav.link",
        "clipboard.copy", "share.text", "toast.show", "screen.refresh",
        "form.submit", "action.chain", "dialog.open", "dialog.close",
        "menu.open", "monitor.arm", "monitor.disarm",
        "list.moveUp", "list.moveDown"
    )

    /** Generation 2 actions that always need confirmation. */
    val GEN2_MUTATING_ACTIONS = setOf(
        "deployment.delete", "deployment.createFromTemplate"
    )

    /** Generation 2 field kinds, in addition to [FIELD_KINDS]. */
    val GEN2_FIELD_KINDS = setOf(
        "number", "multiline", "password", "otp", "toggle", "checkbox",
        "radio", "select", "multiSelect", "slider", "stepper",
        "date", "time", "search", "chips", "autocomplete"
    )

    /** The compiled-in data sources a generation 2 query, list,
     * table, chart or binding may read. Rows come from local app
     * state only; a source outside this set does not exist. */
    val DATA_SOURCES = setOf(
        "deployments", "deploymentLogs", "agents", "addons", "jobs",
        "exitRecords", "hostTelemetry", "actionLog", "files",
        "screenshots"
    )

    // ---- Grammar generation 4 (specFormat 5) ----

    /** Generation 4 node types, in addition to [NODE_TYPES] and
     * [GEN2_NODE_TYPES]. The terminal node places the live shell
     * console component inside a spec screen; it is the only
     * component that replaces a former embed target. */
    val GEN4_NODE_TYPES = setOf("terminal")

    /** Generation 4 action types, in addition to [ACTION_TYPES]
     * and [GEN2_ACTION_TYPES]. */
    val GEN4_ACTION_TYPES = setOf(
        "deployment.createFromGit", "deployment.createFromBundle",
        "nav.diagnostics"
    )

    /** Generation 4 actions that always need confirmation. */
    val GEN4_MUTATING_ACTIONS = setOf(
        "deployment.createFromGit", "deployment.createFromBundle"
    )

    /** Generation 4 field kinds, in addition to [FIELD_KINDS] and
     * [GEN2_FIELD_KINDS]. */
    val GEN4_FIELD_KINDS = setOf("envRows", "file")

    /** Generation 4 data sources, in addition to [DATA_SOURCES]. */
    val GEN4_DATA_SOURCES = setOf("templates")

    /** The one-level joins the data layer offers, by source. A join
     * name outside the set for its source is a validation error;
     * there are no free joins. */
    val SOURCE_JOINS: Map<String, Set<String>> = mapOf(
        "deployments" to setOf("logs", "screenshot"),
        "agents" to setOf("jobs")
    )

    /** Query filter operators. */
    val FILTER_OPS = setOf(
        "eq", "ne", "gt", "gte", "lt", "lte", "contains", "in",
        "isEmpty", "notEmpty"
    )

    /** Aggregate functions for scalar query bindings. */
    val AGGREGATE_FNS = setOf("count", "sum", "avg", "min", "max")

    /** Chart kinds. */
    val CHART_KINDS = setOf("line", "bar", "pie", "gauge", "heatmap", "sparkline")

    /** The fixed item set the native Deploy list's spec-driven
     * long-press menu may name (GRAMMAR-GEN2 section 8). */
    val DEPLOY_MENU_ITEMS = setOf(
        "open", "delete", "moveUp", "moveDown",
        "start", "stop", "restart", "snapshot"
    )

    // Generation 2 bounds. None of these may be weakened to make a
    // spec pass; they are part of the closed grammar.
    const val MAX_NODES_PER_SCREEN = 400
    const val MAX_LIST_PAGE = 200
    const val MAX_EXPR_DEPTH = 8
    const val MAX_CHAIN_STEPS = 8
    const val MAX_MONITORS = 32
    const val MAX_COMPONENT_DEPTH = 6
    const val MAX_QUERY_FILTERS = 16
    const val MAX_FIELD_OPTIONS = 64

    // ---- Grammar generation 3 (specFormat 4) ----

    /** Spec icon names: lowercase, so they can never shadow a
     * built-in icon name by spelling; the validator additionally
     * rejects any name that collides with a built-in name when
     * case is ignored. */
    val SPEC_ICON_NAME = Regex("^[a-z][a-z0-9-]*$")

    /** The one viewBox generation 3 admits for spec icons. */
    const val SPEC_ICON_VIEWBOX = 24

    // Generation 3 bounds (GRAMMAR-GEN3 section 4). None of these
    // may be weakened to make a spec pass.
    const val MAX_SPEC_ICONS = 64
    const val MAX_ICON_PATHS = 16
    const val MAX_ICON_PATH_CHARS = 2048
    const val MAX_ICON_TOTAL_CHARS = 8192

    /** Drawer entry cap per list (items and footer separately),
     * matching the menu item cap generation 2 already applies. */
    const val MAX_DRAWER_ITEMS = 16

    /** The tones a tab or drawer badge may carry. */
    val BADGE_TONES = setOf("neutral", "gold", "amber", "danger")

    /** The tones a floating action button may carry: the badge
     * node's tone set, which is the design system's full set. */
    val FAB_TONES = setOf("neutral", "gold", "emerald", "amber", "danger")

    /** The SVG path commands a spec icon path may use, absolute
     * and relative. Path data containing any other letter is not
     * path data at all in this grammar. */
    val SPEC_ICON_PATH_COMMANDS = setOf(
        'M', 'L', 'H', 'V', 'C', 'S', 'Q', 'T', 'A', 'Z',
        'm', 'l', 'h', 'v', 'c', 's', 'q', 't', 'a', 'z'
    )

    /** Every character legal in spec icon path data: the commands
     * above, digits, the number punctuation SVG allows, commas
     * and whitespace. Anything else is a hard reject. */
    fun isSpecIconPathData(data: String): Boolean {
        if (data.isEmpty()) return false
        for (c in data) {
            val ok = c in SPEC_ICON_PATH_COMMANDS ||
                c in '0'..'9' || c == '.' || c == ',' || c == '+' ||
                c == '-' || c == ' ' || c == '\t' || c == '\n' || c == '\r'
            if (!ok) return false
        }
        return true
    }
}

/** A binding to local app state. Bindings never execute anything. */
data class Binding(val source: String, val id: String)

/** Where a keyValue node's displayed value comes from. */
sealed class ValueSource {
    data class Static(val text: String) : ValueSource()
    data class Bound(val binding: Binding, val targetAvailable: Boolean) : ValueSource()
    data class FieldRef(val fieldId: String) : ValueSource()

    /** Generation 2: any [Gen2Value], resolved by the gen2 renderer.
     * Generation 1 validation never produces this. */
    data class Gen2(val value: Gen2Value) : ValueSource()
}

/** A capability parameter value: a validated literal or a field binding. */
sealed class ParamValue {
    data class Literal(val value: String) : ParamValue()
    data class FromField(val fieldId: String) : ParamValue()

    /** Generation 2: the value of one field of the list item whose
     * menu or row carried the action. Resolved at prepare time from
     * the item snapshot the UI supplies, exactly like a field. */
    data class FromItem(val path: String) : ParamValue()

    /** Grammar generation 4: the value of one of the screen's
     * declared params, supplied by the navigation that opened the
     * screen. Resolved at prepare time from the param snapshot
     * the UI supplies, exactly like a field. */
    data class FromParam(val name: String) : ParamValue()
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
        val initial: String?,
        /** Generation 2 field extras (options for choice kinds,
         * numeric bounds, validation rules). Null for generation 1
         * fields and for kinds that carry no extras. */
        val extras: FieldExtras? = null
    ) : FeatureNode()

    data class Button(
        val label: String,
        val icon: String?,
        val action: FeatureAction,
        /** Generation 2 action modifiers (confirm override, device
         * auth, offline queue, visibility expression). Generation 1
         * buttons carry [ActionModifiers.NONE]. */
        val modifiers: ActionModifiers = ActionModifiers.NONE
    ) : FeatureNode()

    object Divider : FeatureNode()

    /** A native app surface placed as a block inside a spec screen.
     * [target] is one of [FeatureGrammar.EMBED_TARGETS]. */
    data class Embed(val target: String) : FeatureNode()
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
    val nodeNotes: List<String>,
    /** The validated shell section (specFormat 2), or null when the
     * document carries no usable shell: the app then renders its
     * built-in default shell, which is the app exactly as compiled.
     * A bad shell can fail to change the app; it can never break it. */
    val shell: ValidatedShell? = null,
    /** The validated generation 2 sections (specFormat 3):
     * components, dialogs, menus, monitors, the deploy menu and
     * the image host allowlist. Null for formats 1 and 2. */
    val gen2: ValidatedGen2? = null,
    /** The validated spec icons (specFormat 4): the document's
     * own icon definitions by name, each already checked against
     * the path-data rules and the generation 3 bounds. Empty for
     * formats 1 to 3 and for format 4 documents that define no
     * icons. Entries that failed validation are absent; a name
     * absent here resolves exactly like an unknown icon. */
    val icons: Map<String, SpecIcon> = emptyMap()
) {
    val visibleFeatures: List<ValidatedFeature> get() = features.filter { it.visible }

    /** The shell the app renders: the spec's, or the default. */
    val activeShell: ValidatedShell get() = shell ?: ShellSpec.DEFAULT
}
