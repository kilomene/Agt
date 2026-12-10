package com.novainc.agt.features

/**
 * Grammar generation 2 model (specFormat 3, GRAMMAR-GEN2.md).
 *
 * Everything here is validated data: the validator produces these
 * types only from a signed spec that passed every check, and the
 * renderer and executor consume nothing else. The grammar stays
 * closed and compiled-in; generation 2 is a bigger fixed set, not
 * an open one. No type here can carry code, markup, a raw intent
 * or a shell string.
 */

/** A value in a generation 2 node, action or query. Resolved at
 * render or prepare time against fields, the current list item and
 * the data layer; resolution never executes anything. */
sealed class Gen2Value {
    data class Lit(val text: String) : Gen2Value()
    data class Num(val value: Double) : Gen2Value()
    data class Bool(val value: Boolean) : Gen2Value()
    data class FieldRef(val fieldId: String) : Gen2Value()
    data class ItemRef(val path: String) : Gen2Value()

    /** A navigation parameter the screen was opened with, by
     * name. Absent parameters resolve to null. */
    data class ParamRef(val name: String) : Gen2Value()
    data class BindingRef(val source: String, val id: String, val field: String) : Gen2Value()
    data class QueryScalar(val query: Query) : Gen2Value()
    data class ExprVal(val expr: Expr) : Gen2Value()

    /** A display string with {fieldId} and {item.path} placeholders,
     * resolved at render time. Unknown placeholders stay literal. */
    data class Template(val raw: String) : Gen2Value()
}

/** A declarative query over one compiled-in data source. */
data class Query(
    val source: String,
    val filter: List<FilterCond> = emptyList(),
    /** "and" or "or": how [filter] conditions combine (one level). */
    val filterMode: String = "and",
    val sort: List<SortKey> = emptyList(),
    val groupBy: String? = null,
    val aggregate: Aggregate? = null,
    val limit: Int? = null,
    val offset: Int = 0,
    /** A named relation from [FeatureGrammar.SOURCE_JOINS]. */
    val join: String? = null,
    /** Deployments source only: include soft-deleted rows. They
     * are excluded by default everywhere, native screens and data
     * sources alike. */
    val includeDeleted: Boolean = false,
    /** For the files and screenshots sources: "deployment:<id>",
     * "agent:<id>" or "downloads". Null for row sources. */
    val root: String? = null
)

data class FilterCond(
    val field: String,
    val op: String,
    val value: Gen2Value?,
    /** For the "in" operator: the candidate set. */
    val values: List<Gen2Value> = emptyList()
)

data class SortKey(val field: String, val descending: Boolean = false)

data class Aggregate(val fn: String, val field: String? = null)

/** Generation 2 field extras: choice options, numeric bounds and
 * validation rules for one field. */
data class FieldExtras(
    val options: List<String> = emptyList(),
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val required: Boolean = false,
    val minLen: Int? = null,
    val maxLen: Int? = null,
    /** A regular expression the value must fully match. Compiled
     * by the validator; an invalid pattern rejects the feature. */
    val pattern: String? = null,
    val errorText: String? = null,
    /** For autocomplete: the data source suggestions come from. */
    val source: String? = null
)

/** Modifiers any generation 2 action occurrence may carry. */
data class ActionModifiers(
    /** Spec-written confirmation title and body. The executor
     * still appends its own locally written action description;
     * a spec can add context, never replace the local wording. */
    val confirmTitle: String? = null,
    val confirmText: String? = null,
    /** The OS credential prompt (biometric, PIN or pattern) must
     * succeed before the action executes. Enforced by the UI,
     * which owns an Activity; the executor never sees a result. */
    val authDevice: Boolean = false,
    /** When the device is offline, queue the prepared action and
     * run it on reconnect (execution revalidates it then, exactly
     * like a live action). */
    val queueWhenOnline: Boolean = false,
    /** The control is disabled while this evaluates false, and
     * hidden instead when the node asks for hiding. Evaluated by
     * the renderer only; never part of the fingerprint. */
    val whenExpr: Expr? = null
) {
    companion object {
        val NONE = ActionModifiers()
    }
}

/** How an action names its target deployment: fixed at publish
 * time, from a field, or from the list item that carried it. */
sealed class IdRef {
    data class Fixed(val id: String) : IdRef()
    data class FromField(val fieldId: String) : IdRef()
    data class FromItem(val path: String) : IdRef()
}

// ---- Generation 2 actions ----

/** A deployment operation whose target is an [IdRef]:
 * deployment.start, stop, restart, snapshot or delete with a
 * field- or item-supplied id. Fixed-id actions keep the
 * generation 1 [FeatureAction.Deployment] shape. */
data class DeploymentRefAction(
    val type: String,
    val id: IdRef,
    /** deployment.delete only: the soft-delete restore window in
     * days (1 to 30). */
    val windowDays: Int = 7
) : FeatureAction()

data class DeploymentCreate(
    val templateId: String,
    val params: Map<String, ParamValue>
) : FeatureAction()

object NavBack : FeatureAction()

/** nav.screen, optionally carrying parameters into the target
 * screen. Parameter values are literals, field values or item
 * values, resolved at prepare time like capability params; the
 * target reads them back as {"param":"name"} values, param
 * expression atoms and {param.name} template placeholders. A
 * folder row taps through with its path this way, and the
 * target query filters on the parameter. */
data class NavScreen(
    val screenId: String,
    val params: Map<String, ParamValue> = emptyMap()
) : FeatureAction()

/** nav.deployment whose target is an [IdRef]: the natural row
 * tap inside a list of deployments. */
data class NavDeploymentRef(val id: IdRef) : FeatureAction()
data class NavTabAction(val dest: TabDest) : FeatureAction()
data class NavLink(val linkId: String) : FeatureAction()
data class ClipboardCopy(val value: Gen2Value) : FeatureAction()
data class ShareText(val value: Gen2Value) : FeatureAction()
data class ToastShow(val text: Gen2Value) : FeatureAction()
object ScreenRefresh : FeatureAction()

/** Validate the named form's fields from the snapshot, then run
 * the wrapped action with the full field map. */
data class FormSubmit(
    val formId: String,
    val action: FeatureAction,
    val innerModifiers: ActionModifiers = ActionModifiers.NONE
) : FeatureAction()

data class ActionChain(val steps: List<Step>) : FeatureAction() {
    data class Step(val action: FeatureAction, val modifiers: ActionModifiers)
}

data class DialogOpen(val dialogId: String) : FeatureAction()
object DialogClose : FeatureAction()
data class MenuOpen(val menuId: String) : FeatureAction()
data class MonitorToggle(val monitorId: String, val arm: Boolean) : FeatureAction()

/** Move one item inside the list that carried the action. The
 * validator bakes [listKey] in at parse time; the UI applies the
 * move to that list's persisted order. */
data class ListMove(
    val listKey: String,
    val itemId: IdRef,
    /** -1 for up, +1 for down. */
    val direction: Int
) : FeatureAction()

// ---- Generation 2 nodes: display ----

data class Heading(
    val text: Gen2Value,
    val level: Int,
    /** Optional line cap. Null keeps the older uncapped drawing. */
    val maxLines: Int? = null
) : FeatureNode()
data class Caption(
    val text: Gen2Value,
    /** Optional line cap. Null keeps the older uncapped drawing. */
    val maxLines: Int? = null
) : FeatureNode()
data class MonoText(val text: Gen2Value) : FeatureNode()
data class Quote(val text: Gen2Value) : FeatureNode()
data class LinkText(
    val text: Gen2Value,
    val action: FeatureAction,
    val modifiers: ActionModifiers = ActionModifiers.NONE
) : FeatureNode()

data class CopyText(val text: Gen2Value) : FeatureNode()

/** bulletList, numberList or checkList, display only. */
data class SimpleList(val kind: String, val items: List<Gen2Value>) : FeatureNode()
data class StatusDot(val value: Gen2Value, val label: String?) : FeatureNode()
data class LabeledDivider(val label: String) : FeatureNode()

/** spacer: size is "small", "medium" or "large". */
data class SpacerNode(val size: String) : FeatureNode()
data class IconLabel(val icon: String, val text: Gen2Value) : FeatureNode()

/**
 * The approved file row: a 40dp rounded icon tile at the start,
 * a bold name beside it and one dim metadata line under the
 * name. [iconByExt] picks the glyph by the item's extension
 * (the item ext field, else the name suffix), so one template
 * draws folder, image, archive and document rows; [icon] is
 * the fallback and the folder glyph. An empty subtitle draws
 * no second line.
 */
data class IconTile(
    val icon: String,
    val iconByExt: Map<String, String> = emptyMap(),
    val title: Gen2Value,
    val subtitle: Gen2Value? = null
) : FeatureNode()

/**
 * One quiet search box with its placeholder inside it, bound to
 * screen search state under [id]. Lists naming the same id in
 * their searchField key filter on this one box and draw no box
 * of their own, so one field can serve grouped lists.
 */
data class SearchFieldNode(
    val id: String,
    val placeholder: String = "Search"
) : FeatureNode()
data class AvatarGroup(val values: List<Gen2Value>) : FeatureNode()
data class ImageNode(val value: Gen2Value, val heightDp: Int?) : FeatureNode()

/** badge: tone is neutral, gold, emerald, amber or danger. */
data class Badge(val text: Gen2Value, val tone: String) : FeatureNode()

data class ChipRow(val chips: List<Chip>) : FeatureNode() {
    data class Chip(
        val text: Gen2Value,
        val action: FeatureAction?,
        val modifiers: ActionModifiers = ActionModifiers.NONE
    )
}

/** progressBar, progressRing or meter over [min]..[max]. */
data class Progress(
    val kind: String,
    val value: Gen2Value,
    val min: Double,
    val max: Double,
    val label: String?
) : FeatureNode()

/** banner: kind is info, warning or danger. */
data class Banner(
    val kind: String,
    val text: Gen2Value,
    val action: FeatureAction?,
    val modifiers: ActionModifiers = ActionModifiers.NONE
) : FeatureNode()

object Skeleton : FeatureNode()
data class EmptyStateNode(val text: Gen2Value) : FeatureNode()
data class ErrorStateNode(
    val text: Gen2Value,
    val action: FeatureAction?,
    val modifiers: ActionModifiers = ActionModifiers.NONE
) : FeatureNode()

// ---- Generation 2 nodes: layout ----

/**
 * A horizontal row. The default alignment is the legacy equal
 * split. The additive alignments draw children at natural width:
 * "spaceBetween" pins the first child to the start and the last
 * to the end, which is the approved service card meta row, and
 * "start", "center" and "end" pack children with a fixed gap.
 * [weights], when present, runs parallel to [children]: a
 * positive weight takes that share of the leftover width and a
 * zero weight keeps natural width.
 */
data class RowNode(
    val children: List<FeatureNode>,
    val align: String = "equal",
    val weights: List<Double> = emptyList()
) : FeatureNode()
data class ColumnNode(val children: List<FeatureNode>) : FeatureNode()
data class GridNode(val columns: Int, val children: List<FeatureNode>) : FeatureNode()
/**
 * A card. Padding defaults to the design card padding; a spec
 * may tighten it per axis, bounded by the parser, for the
 * approved compact service and file cards.
 */
data class CardNode(
    val children: List<FeatureNode>,
    val padX: Int = 16,
    val padY: Int = 16
) : FeatureNode()
data class Collapsible(
    val title: String,
    val startsOpen: Boolean,
    val children: List<FeatureNode>
) : FeatureNode()

data class ScreenTabs(val tabs: List<Tab>) : FeatureNode() {
    data class Tab(val label: String, val children: List<FeatureNode>)
}

data class Carousel(val pages: List<List<FeatureNode>>) : FeatureNode()
data class StickyFooter(val children: List<FeatureNode>) : FeatureNode()
data class Conditional(val whenExpr: Expr, val children: List<FeatureNode>) : FeatureNode()

// ---- Generation 2 nodes: data ----

data class MenuItemDef(
    val label: String,
    val icon: String?,
    val action: FeatureAction,
    val modifiers: ActionModifiers = ActionModifiers.NONE,
    val destructive: Boolean = false
)

data class ListNode(
    /** Stable identity for this list's persisted order and state:
     * assigned by the validator as owner id plus node path. */
    val listKey: String,
    val query: Query,
    val itemTemplate: List<FeatureNode>,
    val tapAction: FeatureAction?,
    val tapModifiers: ActionModifiers = ActionModifiers.NONE,
    val menu: List<MenuItemDef>? = null,
    val swipeLeft: FeatureAction? = null,
    val swipeRight: FeatureAction? = null,
    val dragReorder: Boolean = false,
    val searchable: Boolean = false,
    val emptyText: String? = null,
    /** The id of a searchField node elsewhere on the screen
     * whose text filters this list. The list draws no search
     * box of its own when this is set. */
    val searchFieldId: String? = null
) : FeatureNode()

data class TableNode(val query: Query, val columns: List<Column>) : FeatureNode() {
    data class Column(val label: String, val field: String)
}

/** chart: kind from [FeatureGrammar.CHART_KINDS]; rows supply
 * [valueField] and, for line, bar, pie and heatmap, [labelField]. */
data class ChartNode(
    val kind: String,
    val query: Query,
    val labelField: String?,
    val valueField: String,
    /** Gauge and meter danger threshold: at or above it the
     * value renders in the danger tone. */
    val dangerAbove: Double? = null,
    /** Group order for bar and pie charts: "valueDesc", the
     * approved largest first order and the default, or "query"
     * to keep the order the query produced. */
    val order: String = "valueDesc"
) : FeatureNode()

/** A live-tailing log: rows from a log-shaped source, each row's
 * "text" field is one line. */
data class LogView(val query: Query) : FeatureNode()
data class TimelineNode(val query: Query) : FeatureNode()
data class CalendarNode(val query: Query, val dateField: String) : FeatureNode()

/** A workspace file browser over the files source. */
data class FileBrowser(val query: Query) : FeatureNode()
data class ExportButton(val label: String, val query: Query) : FeatureNode()
data class SensitiveValue(val value: Gen2Value, val label: String) : FeatureNode()
data class QrCode(val value: Gen2Value) : FeatureNode()

/** mediaPlayer: kind is "audio" or "video"; the value resolves to
 * a local file path inside an app workspace. Remote media does
 * not exist in this grammar. */
data class MediaPlayer(val value: Gen2Value, val kind: String) : FeatureNode()

/** The latest screenshot a query over the screenshots source
 * returns, rendered as an image. */
data class ScreenshotView(val query: Query) : FeatureNode()

// ---- Generation 2 nodes: structure ----

data class FormNode(
    val id: String,
    val children: List<FeatureNode>,
    val submitLabel: String?,
    val submitAction: FeatureAction?,
    val submitModifiers: ActionModifiers = ActionModifiers.NONE
) : FeatureNode()

data class FlowNode(val id: String, val steps: List<Step>) : FeatureNode() {
    /** [nextWhen] gates leaving the step: null means always. */
    data class Step(
        val id: String,
        val title: String,
        val children: List<FeatureNode>,
        val nextWhen: Expr? = null
    )
}

/** A component reference. The validator expands these before the
 * renderer ever sees them, substituting [params]; expansion is
 * depth-bounded and cycle-free by construction. */
data class UseNode(val ref: String, val params: Map<String, Gen2Value>) : FeatureNode()

// ---- Top-level generation 2 definitions ----

data class ComponentDef(
    val id: String,
    val params: List<String>,
    val nodes: List<FeatureNode>
)

data class DialogDef(
    val id: String,
    val title: String,
    /** dialog, sheet or fullscreen. */
    val style: String,
    val nodes: List<FeatureNode>
)

data class MenuDef(val id: String, val items: List<MenuItemDef>)

/** A declarative status watcher (GRAMMAR-GEN2 section 7): when a
 * row of [source] matching [filter] has its [field] cross to the
 * compared value (an edge, not a level), raise [banner] on the
 * named screen and, when [notify], a local notification. */
data class MonitorDef(
    val id: String,
    val source: String,
    val filter: List<FilterCond>,
    val field: String,
    val op: String,
    val value: Gen2Value?,
    val banner: String,
    val notify: Boolean,
    val screenId: String?
)

/** The native Deploy list's spec-driven long-press menu
 * (GRAMMAR-GEN2 section 8). Item names come from
 * [FeatureGrammar.DEPLOY_MENU_ITEMS]. */
data class DeployMenu(val items: List<String>, val dragReorder: Boolean)

data class ValidatedGen2(
    val components: Map<String, ComponentDef> = emptyMap(),
    val dialogs: Map<String, DialogDef> = emptyMap(),
    val menus: Map<String, MenuDef> = emptyMap(),
    val monitors: List<MonitorDef> = emptyList(),
    val deployMenu: DeployMenu? = null,
    /** Hosts an image node's remote URL template may resolve to.
     * Empty means images are local (data-source) only. */
    val imageHosts: List<String> = emptyList()
)

/** Every action occurrence inside a node tree, with its modifiers.
 * Used by execution-time revalidation so an action is authorized
 * wherever the grammar lets it live (a button, a list item menu, a
 * form submit, a chain step), not only on buttons. Generation 1
 * trees yield exactly their button actions. */
object ActionWalk {
    fun actionsIn(nodes: List<FeatureNode>): List<Pair<FeatureAction, ActionModifiers>> {
        val out = mutableListOf<Pair<FeatureAction, ActionModifiers>>()
        fun visitAction(a: FeatureAction, m: ActionModifiers) {
            out.add(a to m)
            when (a) {
                is ActionChain -> a.steps.forEach { visitAction(it.action, it.modifiers) }
                is FormSubmit -> visitAction(a.action, a.innerModifiers)
                else -> Unit
            }
        }
        fun visit(ns: List<FeatureNode>) {
            for (n in ns) when (n) {
                is FeatureNode.Button -> visitAction(n.action, n.modifiers)
                is LinkText -> visitAction(n.action, n.modifiers)
                is ChipRow -> n.chips.forEach {
                    if (it.action != null) visitAction(it.action, it.modifiers)
                }
                is Banner -> if (n.action != null) visitAction(n.action, n.modifiers)
                is ErrorStateNode -> if (n.action != null) visitAction(n.action, n.modifiers)
                is ListNode -> {
                    if (n.tapAction != null) visitAction(n.tapAction, n.tapModifiers)
                    n.menu?.forEach { visitAction(it.action, it.modifiers) }
                    if (n.swipeLeft != null) visitAction(n.swipeLeft, ActionModifiers.NONE)
                    if (n.swipeRight != null) visitAction(n.swipeRight, ActionModifiers.NONE)
                    // Item templates hold display nodes; their only
                    // actions are the list-level ones above.
                }
                is FormNode -> {
                    // The renderer submits a form by preparing the
                    // FormSubmit wrapper around the stored action,
                    // so the wrapper itself must be an authorized
                    // candidate or execution-time revalidation
                    // would refuse every form submit as revoked.
                    // visitAction also visits the wrapped action.
                    if (n.submitAction != null) {
                        visitAction(
                            FormSubmit(n.id, n.submitAction, n.submitModifiers),
                            n.submitModifiers
                        )
                    }
                    visit(n.children)
                }
                is FlowNode -> n.steps.forEach { visit(it.children) }
                is RowNode -> visit(n.children)
                is ColumnNode -> visit(n.children)
                is GridNode -> visit(n.children)
                is CardNode -> visit(n.children)
                is Collapsible -> visit(n.children)
                is ScreenTabs -> n.tabs.forEach { visit(it.children) }
                is Carousel -> n.pages.forEach { visit(it) }
                is StickyFooter -> visit(n.children)
                is Conditional -> visit(n.children)
                else -> Unit
            }
        }
        visit(nodes)
        return out
    }

    /** The form with [id] anywhere in a node tree, or null. */
    fun formIn(nodes: List<FeatureNode>, id: String): FormNode? {
        for (n in nodes) {
            val found: FormNode? = when (n) {
                is FormNode -> if (n.id == id) n else formIn(n.children, id)
                is FlowNode -> n.steps.firstNotNullOfOrNull { formIn(it.children, id) }
                is RowNode -> formIn(n.children, id)
                is ColumnNode -> formIn(n.children, id)
                is GridNode -> formIn(n.children, id)
                is CardNode -> formIn(n.children, id)
                is Collapsible -> formIn(n.children, id)
                is ScreenTabs -> n.tabs.firstNotNullOfOrNull { formIn(it.children, id) }
                is Carousel -> n.pages.firstNotNullOfOrNull { formIn(it, id) }
                is StickyFooter -> formIn(n.children, id)
                is Conditional -> formIn(n.children, id)
                else -> null
            }
            if (found != null) return found
        }
        return null
    }

    /** Every field declared anywhere fields may live: top level and
     * inside containers, forms and flow steps. List item templates
     * are excluded by design: a template renders rows, it does not
     * declare screen fields. */
    fun fieldsIn(nodes: List<FeatureNode>): List<FeatureNode.Field> {
        val out = mutableListOf<FeatureNode.Field>()
        fun visit(ns: List<FeatureNode>) {
            for (n in ns) when (n) {
                is FeatureNode.Field -> out.add(n)
                is FormNode -> visit(n.children)
                is FlowNode -> n.steps.forEach { visit(it.children) }
                is RowNode -> visit(n.children)
                is ColumnNode -> visit(n.children)
                is GridNode -> visit(n.children)
                is CardNode -> visit(n.children)
                is Collapsible -> visit(n.children)
                is ScreenTabs -> n.tabs.forEach { visit(it.children) }
                is Carousel -> n.pages.forEach { visit(it) }
                is StickyFooter -> visit(n.children)
                is Conditional -> visit(n.children)
                else -> Unit
            }
        }
        visit(nodes)
        return out
    }
}
