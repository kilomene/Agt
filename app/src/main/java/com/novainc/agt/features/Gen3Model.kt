package com.novainc.agt.features

/**
 * Grammar generation 3 model (specFormat 4, GRAMMAR-GEN3.md).
 *
 * Exactly four additions over generation 2, all validated data:
 * a shell drawer, badges on shell tabs (and on drawer entries),
 * a floating action button on shell screens, and spec-defined
 * icons drawn from SVG path data. Nothing here can carry code,
 * markup, a raw intent or a shell string: an icon is path data
 * over a fixed command set, checked character by character at
 * validation time, and every action is a generation 2 action with
 * its usual modifiers.
 */

/** One spec-defined icon: a name, the generation 3 viewBox (24)
 * and a bounded list of SVG path data strings. The renderer draws
 * the paths with the same stroke style, stroke width and tint
 * rules as the built-in hand-drawn set. */
data class SpecIcon(
    val name: String,
    val viewBox: Int,
    val paths: List<String>
)

/** A badge on a shell tab or a drawer entry (GRAMMAR-GEN3
 * sections 1 and 2). Tones come from
 * [FeatureGrammar.BADGE_TONES]. */
sealed class TabBadge {
    abstract val tone: String

    /** A small dot on the icon; [hideWhenZero] does not apply. */
    data class Dot(override val tone: String) : TabBadge()

    /** A literal non-negative count. */
    data class Count(
        val count: Int,
        val hideWhenZero: Boolean,
        override val tone: String
    ) : TabBadge()

    /** A live count: the generation 2 query grammar over one
     * data source with the count aggregate baked in at validation
     * time. Re-evaluated with the same streams the UI uses; a
     * binding that fails to evaluate renders nothing. */
    data class Bound(
        val query: Query,
        val hideWhenZero: Boolean,
        override val tone: String
    ) : TabBadge()
}

/** The drawer's optional header: an icon and two text templates,
 * resolved like any spec text at render time. */
data class DrawerHeader(
    val icon: String?,
    val title: Gen2Value,
    val subtitle: Gen2Value?
)

/** One drawer entry. Tapping it runs [action] (any generation 2
 * action, with its modifiers) and closes the drawer. The entry
 * renders active when its action targets the currently shown tab
 * or screen. [hiddenWhen] follows the generation 2 placement
 * rule: the entry is hidden while the expression is false. */
data class DrawerEntry(
    val icon: String?,
    val label: String,
    val action: FeatureAction,
    val modifiers: ActionModifiers = ActionModifiers.NONE,
    val badge: TabBadge? = null,
    val hiddenWhen: Expr? = null
)

/** The shell side menu (GRAMMAR-GEN3 section 1). [footer]
 * entries render pinned at the bottom of the drawer. */
data class DrawerDef(
    val header: DrawerHeader?,
    val items: List<DrawerEntry>,
    val footer: List<DrawerEntry>
)

/** A floating action button on a spec screen (GRAMMAR-GEN3
 * section 3). With a [label] the button renders extended (icon
 * plus text), without one it renders round. Position is fixed by
 * the design standard: bottom end, above the bottom bar, clear
 * of the screen's sticky footer when it has one. [hiddenWhen]
 * and [disabledWhen] follow the generation 2 placement rule:
 * the button is hidden, or disabled, while the expression is
 * false. Tone comes from [FeatureGrammar.FAB_TONES]. */
data class FabDef(
    val icon: String,
    val label: String?,
    val action: FeatureAction,
    val modifiers: ActionModifiers = ActionModifiers.NONE,
    val hiddenWhen: Expr? = null,
    val disabledWhen: Expr? = null,
    val tone: String = "gold"
)
