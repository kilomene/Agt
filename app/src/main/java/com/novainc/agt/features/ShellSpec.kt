package com.novainc.agt.features

/**
 * The shell model: the app's own structure as validated spec data.
 *
 * A shell (specFormat 2) describes the bottom navigation and any
 * number of spec-defined screens:
 *
 *   "shell": {
 *     "tabs": [
 *       {"dest": "home", "label": "Host", "icon": "Home"},
 *       {"dest": "feature:watch-sessions", "label": "Watch", "icon": "Globe"},
 *       {"dest": "screen:panel", "label": "Panel", "icon": "Pulse"}
 *     ],
 *     "screens": [
 *       {"id": "panel", "title": "Panel", "nodes": [ ...nodes... ]}
 *     ]
 *   }
 *
 * A tab's dest is one of:
 * - a native destination name ([FeatureGrammar.NATIVE_TABS]): the
 *   compiled screen of that name, reached exactly as today;
 * - "feature:<id>": a published feature's screen, as a tab;
 * - "screen:<id>": a screen defined in this same shell, composed
 *   of the closed node grammar plus embed blocks that place native
 *   surfaces (the console above all) inside a spec screen.
 *
 * The app renders the active spec's shell. A document with no
 * usable shell renders [ShellSpec.DEFAULT], which is the app
 * exactly as it was compiled: the same five tabs, same labels,
 * same icons, same order. The default is the permanent fallback:
 * a bad shell can fail to change the app, never break it.
 */

/** Where a bottom bar tab leads. */
sealed class TabDest {
    /** A compiled screen, named by [FeatureGrammar.NATIVE_TABS]. */
    data class Native(val name: String) : TabDest()

    /** A published feature's screen. */
    data class Feature(val id: String) : TabDest()

    /** A screen defined in the same shell document. */
    data class Screen(val id: String) : TabDest()
}

/** One bottom bar tab, as data. */
data class ShellTab(
    val dest: TabDest,
    val label: String,
    /** Icon name after validation; unknown names are substituted. */
    val icon: String,
    val iconWasSubstituted: Boolean,
    /** Generation 3: the tab's badge (dot, literal count or live
     * bound count), rendered on the tab icon in the bottom bar
     * only. Null when the tab carries no badge. */
    val badge: TabBadge? = null
)

/** One spec-defined screen: a title and the closed node grammar. */
data class ShellScreen(
    val id: String,
    val title: String,
    val nodes: List<FeatureNode>,
    /** Generation 2: the deep-link id that opens this screen
     * (agt://screen/<linkId>), unique per spec. Null when the
     * screen is not link-addressable. */
    val linkId: String? = null,
    /** Generation 3: this screen's floating action button. When
     * set it replaces the shell-wide fab for this screen; when
     * null the shell's fab (if any) applies. */
    val fab: FabDef? = null,
    /** Grammar generation 4: the params this screen must be
     * opened with. A nav.screen action that does not supply one
     * is a validation error in the owning screen or feature, and
     * opening the screen without one renders a notice instead of
     * the screen. */
    val requiredParams: List<String> = emptyList()
)

/** A validated shell: tabs in bar order, screens by id. */
data class ValidatedShell(
    val tabs: List<ShellTab>,
    val screens: Map<String, ShellScreen>,
    /** Generation 3: the shell's side menu. Null when the spec
     * defines no drawer: the frame then has no menu button, no
     * edge swipe and no drawer, exactly as before. */
    val drawer: DrawerDef? = null,
    /** Generation 3: the shell-wide floating action button,
     * shown on every spec screen that does not define its own.
     * Native screens never show it. */
    val fab: FabDef? = null
)

object ShellSpec {
    /**
     * The built-in default shell: the app exactly as compiled.
     * Five tabs (Host, Deploy, Console, Agent, Templates), the
     * labels and icons the owner approved, no spec screens. Used
     * whenever the active document carries no usable shell.
     */
    val DEFAULT: ValidatedShell = ValidatedShell(
        tabs = listOf(
            ShellTab(TabDest.Native("home"), "Host", "Home", false),
            ShellTab(TabDest.Native("deployments"), "Deploy", "Layers", false),
            ShellTab(TabDest.Native("console"), "Console", "Console", false),
            ShellTab(TabDest.Native("agent"), "Agent", "Flame", false),
            ShellTab(TabDest.Native("templates"), "Templates", "Grid", false)
        ),
        screens = emptyMap()
    )

    /** Parse a tab dest string, or null when it names nothing the
     * shell may point at. Pure grammar; existence of the named
     * feature or screen is the validator's check, not this one's. */
    fun parseDest(raw: String): TabDest? = when {
        raw in FeatureGrammar.NATIVE_TABS -> TabDest.Native(raw)
        raw.startsWith("feature:") -> {
            val id = raw.removePrefix("feature:")
            if (FeatureGrammar.SLUG.matches(id)) TabDest.Feature(id) else null
        }
        raw.startsWith("screen:") -> {
            val id = raw.removePrefix("screen:")
            if (FeatureGrammar.SLUG.matches(id)) TabDest.Screen(id) else null
        }
        else -> null
    }
}
