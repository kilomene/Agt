package com.novainc.agt.features

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** One capability parameter's schema, mirrored from the local registry. */
data class ParamSchema(
    /** "slug" or "text"; a value may only come from a field of this kind. */
    val kind: String = "slug",
    val required: Boolean = true
)

/** A registered capability's parameter schema. */
data class CapabilitySchema(
    val id: String,
    val params: Map<String, ParamSchema> = emptyMap()
)

/**
 * Source of capability schemas for validation. The registry itself
 * (executors, descriptions, sensitivity) is Phase 2; Phase 1 validates
 * against this interface only, so an unknown capability id is a Tier 1
 * rejection and nothing can be invoked yet.
 */
fun interface CapabilitySchemas {
    fun schemaFor(id: String): CapabilitySchema?
}

/** No capabilities registered: every capability.invoke is unknown. */
object NoCapabilities : CapabilitySchemas {
    override fun schemaFor(id: String): CapabilitySchema? = null
}

/**
 * Three-tier validation of a parsed, signature-verified spec body.
 *
 * - Tier 0 rejects the whole document: bad envelope shape, unsupported
 *   specFormat, deviceId mismatch, envelope minCoreVersion above the
 *   app, an invalid rollbackOf, and (in NETWORK mode) a specVersion
 *   that does not exceed the accepted watermark.
 * - Tier 1 rejects a single feature: grammar violations, an unknown
 *   action type, an unknown capability id, capability parameters
 *   failing schema, malformed requires. Other features still apply,
 *   and a document whose features all fail Tier 1 is accepted as an
 *   empty set, so one bad feature cannot wedge future updates.
 * - Tier 2 skips a single node: unknown node type, unknown binding
 *   source, a malformed node body. Unknown icon names degrade to the
 *   default icon instead of dropping anything. A binding to a
 *   nonexistent deployment or add-on keeps its node and renders as
 *   unavailable.
 *
 * A feature whose minCoreVersion exceeds the app is hidden, not
 * rejected; it appears after an app update without republishing.
 *
 * The validator is pure: it reads no files, touches no Android state,
 * and never throws on hostile input.
 */
class FeatureValidator(
    private val expectedDeviceId: String,
    private val appVersionCode: Long,
    private val iconNames: Set<String>,
    private val capabilities: CapabilitySchemas,
    private val defaultIcon: String = "Squares",
    private val deploymentExists: (String) -> Boolean = { true },
    private val addonExists: (String) -> Boolean = { true }
) {
    enum class Mode { NETWORK, RECOVERY }

    sealed class Outcome {
        data class Accepted(val spec: ValidatedSpec) : Outcome()
        data class Rejected(val reason: String) : Outcome()
    }

    private class Tier1(val reason: String) : Exception(reason)

    fun validate(body: JsonObject, mode: Mode, watermark: Long = 0): Outcome {
        // ---- Tier 0: envelope ----
        val specFormat = body.long("specFormat")
            ?: return Outcome.Rejected("missing or non-integer specFormat")
        if (specFormat != FeatureGrammar.SPEC_FORMAT.toLong() &&
            specFormat != FeatureGrammar.SPEC_FORMAT_SHELL.toLong() &&
            specFormat != FeatureGrammar.SPEC_FORMAT_GEN2.toLong() &&
            specFormat != FeatureGrammar.SPEC_FORMAT_GEN3.toLong() &&
            specFormat != FeatureGrammar.SPEC_FORMAT_GEN4.toLong()
        ) {
            return Outcome.Rejected("unsupported specFormat: $specFormat")
        }
        // Generation 3 (format 4) is the generation 2 grammar plus
        // its four additions, so gen2Mode covers both; gen3Mode
        // gates only the additions themselves. Generation 4
        // (format 5) carries the gen2 and gen3 grammars whole, so
        // both modes are on for it; gen4Mode gates only the gen4
        // additions and removals.
        val gen4Mode = specFormat == FeatureGrammar.SPEC_FORMAT_GEN4.toLong()
        val gen3Mode = specFormat == FeatureGrammar.SPEC_FORMAT_GEN3.toLong() ||
            gen4Mode
        val gen2Mode = specFormat == FeatureGrammar.SPEC_FORMAT_GEN2.toLong() ||
            gen3Mode
        val specVersion = body.long("specVersion")
            ?: return Outcome.Rejected("missing or non-integer specVersion")
        if (specVersion < 1) return Outcome.Rejected("specVersion below 1")
        val deviceId = body.string("deviceId")
            ?: return Outcome.Rejected("missing deviceId")
        if (deviceId != expectedDeviceId) {
            return Outcome.Rejected("deviceId mismatch")
        }
        val minCore = body.long("minCoreVersion")
            ?: return Outcome.Rejected("missing or non-integer minCoreVersion")
        if (minCore < 0) return Outcome.Rejected("negative minCoreVersion")
        if (gen4Mode && minCore < 34) {
            return Outcome.Rejected(
                "specFormat 5 requires minCoreVersion 34 or above " +
                    "(Grammar Generation 4); document declares $minCore"
            )
        }
        if (minCore > appVersionCode) {
            return Outcome.Rejected("document requires app versionCode $minCore")
        }
        val issuedAt = body.longOrNull("issuedAt")
        val rollbackOf = body.longOrNull("rollbackOf")
        if (body.has("rollbackOf")) {
            if (rollbackOf == null) {
                return Outcome.Rejected("rollbackOf is not an integer")
            }
            if (rollbackOf < 1 || rollbackOf >= specVersion) {
                return Outcome.Rejected(
                    "rollbackOf must be below specVersion: $rollbackOf vs $specVersion"
                )
            }
        }
        val disabledEl = body.get("disabled")
            ?: return Outcome.Rejected("missing disabled list")
        if (!disabledEl.isJsonArray) return Outcome.Rejected("disabled is not an array")
        val disabledIds = mutableSetOf<String>()
        for (el in disabledEl.asJsonArray) {
            val id = el.asStringOrNull()
                ?: return Outcome.Rejected("disabled entry is not a string")
            if (!FeatureGrammar.SLUG.matches(id)) {
                return Outcome.Rejected("disabled entry is not a feature id: $id")
            }
            disabledIds.add(id)
        }
        val featuresEl = body.get("features")
            ?: return Outcome.Rejected("missing features")
        if (!featuresEl.isJsonArray) return Outcome.Rejected("features is not an array")
        if (mode == Mode.NETWORK && specVersion <= watermark) {
            return Outcome.Rejected(
                "non-monotonic specVersion $specVersion at watermark $watermark"
            )
        }

        // ---- Tier 1 and Tier 2: features and nodes ----
        val features = mutableListOf<ValidatedFeature>()
        val rejections = mutableListOf<FeatureRejection>()
        val notes = mutableListOf<String>()
        val seenIds = mutableSetOf<String>()
        // Generation 2: the raw component table comes first,
        // because features and screens expand their use nodes
        // against it during parsing.
        val components = if (gen2Mode) {
            gen2Parser.rawComponents(body, notes)
        } else {
            emptyMap()
        }
        // Generation 3: the spec icons parse before everything
        // else in the document, because they extend the icon set
        // every other position validates against. A throwaway
        // parser built with the built-in set runs the collision
        // check; the parser for the document itself then carries
        // the effective set (built-in plus surviving spec icons),
        // so a spec icon name resolves exactly like a built-in
        // name and a dropped icon behaves like an unknown one.
        val specIcons: Map<String, SpecIcon> = if (gen3Mode) {
            Gen2Parse(
                capabilities = capabilities,
                iconNames = iconNames,
                defaultIcon = defaultIcon,
                appVersionCode = appVersionCode,
                deploymentExists = deploymentExists,
                addonExists = addonExists,
                gen3 = true
            ).parseSpecIcons(body, notes)
        } else {
            emptyMap()
        }
        val effectiveIcons: Set<String> = iconNames + specIcons.keys
        val parser: Gen2Parse = if (gen3Mode) {
            Gen2Parse(
                capabilities = capabilities,
                iconNames = effectiveIcons,
                defaultIcon = defaultIcon,
                appVersionCode = appVersionCode,
                deploymentExists = deploymentExists,
                addonExists = addonExists,
                gen3 = true,
                gen4 = gen4Mode
            )
        } else {
            gen2Parser
        }
        featuresEl.asJsonArray.forEachIndexed { index, el ->
            val ref = el.asObjectOrNull()?.string("id") ?: "features[$index]"
            try {
                val f = if (gen2Mode) {
                    parser.parseFeature(
                        el, ref, seenIds, disabledIds, notes, components
                    )
                } else {
                    validateFeature(el, ref, seenIds, disabledIds, notes)
                }
                seenIds.add(f.id)
                features.add(f)
            } catch (t: Tier1) {
                rejections.add(FeatureRejection(ref, t.reason))
            } catch (t: Gen2Reject) {
                rejections.add(FeatureRejection(ref, t.message ?: "rejected"))
            }
        }
        // ---- The shell section (specFormat 2 and 3) ----
        // Shell problems degrade the shell, never the document: the
        // worst outcome is the built-in default shell, which is the
        // app exactly as compiled. Nothing in this section throws.
        val shell = if (specFormat == FeatureGrammar.SPEC_FORMAT_SHELL.toLong() ||
            gen2Mode
        ) {
            validateShell(
                body, features, notes, gen2Mode, components,
                parser, gen3Mode, effectiveIcons, gen4Mode
            )
        } else {
            null
        }
        // Grammar generation 4: a nav.screen action that does not
        // supply a param the target screen declares required is a
        // validation error in the owning feature. (Shell screens,
        // the drawer and the fabs are checked inside validateShell,
        // where their owners live.) The feature is dropped, the
        // document survives.
        if (gen4Mode && shell != null) {
            val byId = shell.screens
            val offenders = features.filter { f ->
                ActionWalk.actionsIn(f.nodes).any { (a, _) ->
                    a is NavScreen &&
                        byId[a.screenId]?.requiredParams
                            ?.any { it !in a.params.keys } == true
                }
            }
            for (f in offenders) {
                features.remove(f)
                rejections.add(
                    FeatureRejection(
                        f.id,
                        "nav.screen misses a required param of its target screen"
                    )
                )
            }
        }
        // ---- Generation 2 top-level sections ----
        val gen2 = if (gen2Mode) {
            parser.parseTopLevel(body, notes, components)
        } else {
            null
        }
        return Outcome.Accepted(
            ValidatedSpec(
                specFormat = specFormat,
                specVersion = specVersion,
                deviceId = deviceId,
                issuedAt = issuedAt,
                minCoreVersion = minCore,
                rollbackOf = rollbackOf,
                disabledIds = disabledIds,
                features = features,
                rejectedFeatures = rejections,
                nodeNotes = notes,
                shell = shell,
                gen2 = gen2,
                icons = specIcons
            )
        )
    }

    /** The generation 2 parser, built from the same inputs this
     * validator was constructed with. Used only for specFormat 3
     * documents; formats 1 and 2 never touch it. */
    private val gen2Parser: Gen2Parse by lazy {
        Gen2Parse(
            capabilities = capabilities,
            iconNames = iconNames,
            defaultIcon = defaultIcon,
            appVersionCode = appVersionCode,
            deploymentExists = deploymentExists,
            addonExists = addonExists
        )
    }

    /**
     * Validate the shell section of a format 2 document. Per-element
     * degradation throughout: a bad screen is dropped, a bad tab is
     * skipped, and a shell with no surviving tabs is no shell at all
     * (null: the default shell applies). Problems are recorded in
     * [notes]; this function never throws and never rejects the
     * document.
     */
    private fun validateShell(
        body: JsonObject,
        features: List<ValidatedFeature>,
        notes: MutableList<String>,
        gen2: Boolean = false,
        components: Map<String, JsonArray> = emptyMap(),
        parser: Gen2Parse = gen2Parser,
        gen3: Boolean = false,
        effectiveIcons: Set<String> = iconNames,
        gen4: Boolean = false
    ): ValidatedShell? {
        val shellEl = body.get("shell") ?: return null
        val shellObj = shellEl.asObjectOrNull()
        if (shellObj == null) {
            notes.add("shell: section is not an object, default shell applies")
            return null
        }

        // Screens first: tabs may point at them.
        val screens = mutableListOf<ShellScreen>()
        val screenIds = mutableSetOf<String>()
        val screensEl = shellObj.get("screens")
        if (screensEl != null) {
            if (!screensEl.isJsonArray) {
                notes.add("shell: screens is not an array, ignored")
            } else {
                screensEl.asJsonArray.forEachIndexed { index, el ->
                    val ref = el.asObjectOrNull()?.string("id") ?: "screens[$index]"
                    try {
                        val s = if (gen2) {
                            try {
                                parser.parseScreen(el, ref, notes, components)
                            } catch (t: Gen2Reject) {
                                throw Tier1(t.message ?: "rejected")
                            }
                        } else {
                            validateScreen(el, ref, notes)
                        }
                        if (s.id in screenIds) {
                            notes.add("shell: duplicate screen id ${s.id}, dropped")
                        } else {
                            screenIds.add(s.id)
                            screens.add(s)
                        }
                    } catch (t: Tier1) {
                        notes.add("shell: screen $ref dropped: ${t.reason}")
                    }
                }
            }
        }

        val tabsEl = shellObj.get("tabs")
        if (tabsEl == null || !tabsEl.isJsonArray) {
            notes.add("shell: no tabs array, default shell applies")
            return null
        }
        val featureIds = features.map { it.id }.toSet()
        val tabs = mutableListOf<ShellTab>()
        val seenDests = mutableSetOf<TabDest>()
        tabsEl.asJsonArray.forEachIndexed { index, el ->
            val tab = validateTab(
                el, index, featureIds, screenIds, seenDests, notes,
                parser, gen3, effectiveIcons, gen4
            ) ?: return@forEachIndexed
            seenDests.add(tab.dest)
            tabs.add(tab)
        }
        if (tabs.isEmpty()) {
            notes.add("shell: no valid tabs, default shell applies")
            return null
        }
        val capped = if (tabs.size > FeatureGrammar.MAX_TABS) {
            notes.add(
                "shell: ${tabs.size} tabs exceeds the bar cap, " +
                    "only the first ${FeatureGrammar.MAX_TABS} kept"
            )
            tabs.take(FeatureGrammar.MAX_TABS)
        } else {
            tabs
        }
        // Grammar generation 4: no native recovery route exists
        // to append, because there are no native destinations at
        // all. The tabs stand exactly as published.
        val withRecovery = if (gen4) {
            capped
        } else {
            ensureNativeRecoveryTabs(capped, notes)
        }
        // Generation 3 shell additions: each degrades on its own,
        // the way deployMenu does. A bad drawer or shell fab drops
        // with a note; the shell itself survives untouched.
        var drawer: DrawerDef? = null
        var shellFab: FabDef? = null
        if (gen3) {
            drawer = try {
                parser.parseDrawer(shellObj, notes)
            } catch (t: Gen2Reject) {
                notes.add("shell: drawer dropped: ${t.message}")
                null
            }
            shellFab = try {
                parser.parseShellFab(shellObj, notes)
            } catch (t: Gen2Reject) {
                notes.add("shell: fab dropped: ${t.message}")
                null
            }
        }
        var survivingScreens: List<ShellScreen> = screens
        if (gen4) {
            // A nav.screen action that does not supply a param
            // its target screen declares required is a validation
            // error in the owner: the owning screen is dropped,
            // and a drawer or fab carrying one drops with it.
            val byId = screens.associateBy { it.id }
            fun missesRequired(action: FeatureAction): Boolean =
                action is NavScreen &&
                    byId[action.screenId]?.requiredParams
                        ?.any { it !in action.params.keys } == true
            survivingScreens = screens.filter { s ->
                val bad = ActionWalk.actionsIn(s.nodes).any { (a, _) ->
                    missesRequired(a)
                } || (s.fab != null && missesRequired(s.fab.action))
                if (bad) {
                    notes.add(
                        "shell: screen ${s.id} dropped: nav.screen " +
                            "misses a required param of its target screen"
                    )
                }
                !bad
            }
            if (drawer != null) {
                val d = drawer
                val badEntry = (d.items + d.footer).firstOrNull {
                    missesRequired(it.action)
                }
                if (badEntry != null) {
                    notes.add(
                        "shell: drawer dropped: an entry's nav.screen " +
                            "misses a required param of its target screen"
                    )
                    drawer = null
                }
            }
            if (shellFab != null && missesRequired(shellFab.action)) {
                notes.add(
                    "shell: fab dropped: its nav.screen misses a " +
                        "required param of its target screen"
                )
                shellFab = null
            }
        }
        return ValidatedShell(
            withRecovery, survivingScreens.associateBy { it.id }, drawer, shellFab
        )
    }

    /**
     * The permanent native recovery route (P1.1): a usable shell
     * must retain a native home tab, because Home is the route back
     * to Settings and to the compiled app. When the surviving tabs
     * have no native home dest, the validator appends the native
     * recovery tabs in fixed positions, home first and settings
     * last, counting them against MAX_TABS: trailing non-home tabs
     * are dropped when the bar would otherwise overflow. A shell
     * that already carries a native home tab is left exactly as
     * published. The appended tabs are compiled-in tabs, not spec
     * data, so their labels and icons are the app's own.
     */
    private fun ensureNativeRecoveryTabs(
        tabs: List<ShellTab>,
        notes: MutableList<String>
    ): List<ShellTab> {
        if (tabs.any { it.dest == TabDest.Native("home") }) return tabs
        val homeTab = ShellTab(TabDest.Native("home"), "Host", "Home", false)
        val existingSettings = tabs.firstOrNull {
            it.dest == TabDest.Native("settings")
        }
        val settingsTab = existingSettings
            ?: ShellTab(TabDest.Native("settings"), "Settings", "Gear", false)
        val middle = tabs.filter { it.dest != TabDest.Native("settings") }
        val room = FeatureGrammar.MAX_TABS - 2
        val kept = if (middle.size > room) {
            notes.add(
                "shell: no native home tab, recovery tabs appended and " +
                    "${middle.size - room} trailing tab(s) dropped to fit the bar cap"
            )
            middle.take(room)
        } else {
            notes.add("shell: no native home tab, recovery tabs appended")
            middle
        }
        return listOf(homeTab) + kept + settingsTab
    }

    /** One tab, or null when this element is skipped (note recorded). */
    private fun validateTab(
        el: JsonElement,
        index: Int,
        featureIds: Set<String>,
        screenIds: Set<String>,
        seenDests: Set<TabDest>,
        notes: MutableList<String>,
        parser: Gen2Parse = gen2Parser,
        gen3: Boolean = false,
        effectiveIcons: Set<String> = iconNames,
        gen4: Boolean = false
    ): ShellTab? {
        fun skip(reason: String): ShellTab? {
            notes.add("shell: skipped tab $index: $reason")
            return null
        }
        val obj = el.asObjectOrNull() ?: return skip("tab is not an object")
        val destRaw = obj.string("dest") ?: return skip("tab has no dest")
        val dest = ShellSpec.parseDest(destRaw)
            ?: return skip("tab dest is malformed: $destRaw")
        if (gen4 && dest is TabDest.Native) {
            // Grammar generation 4: a shell tab dest is only
            // feature:<id> or screen:<slug>. There are no native
            // screens left for a native dest to name.
            return skip(
                "native tab destinations are removed at specFormat 5: $destRaw"
            )
        }
        when (dest) {
            is TabDest.Feature ->
                if (dest.id !in featureIds) {
                    return skip("tab points at unknown feature: ${dest.id}")
                }
            is TabDest.Screen ->
                if (dest.id !in screenIds) {
                    return skip("tab points at unknown screen: ${dest.id}")
                }
            is TabDest.Native -> Unit
        }
        if (dest in seenDests) return skip("duplicate tab dest: $destRaw")
        val label = obj.string("label")?.takeIf { it.isNotEmpty() }
            ?: return skip("tab $destRaw has no label")
        if (label.length > 24) return skip("tab label is too long: $label")
        val iconRaw = obj.string("icon") ?: return skip("tab $destRaw has no icon")
        val substituted = iconRaw !in effectiveIcons
        // Generation 3: a tab badge parses in format 4 only. A
        // bad badge drops with a note and the tab survives
        // without it; the badge never takes the tab down.
        val badge = if (gen3) {
            obj.get("badge")?.let { badgeEl ->
                try {
                    parser.parseTabBadge(badgeEl, notes)
                } catch (t: Gen2Reject) {
                    notes.add("shell: tab $destRaw badge dropped: ${t.message}")
                    null
                }
            }
        } else {
            null
        }
        return ShellTab(
            dest = dest,
            label = label,
            icon = if (substituted) defaultIcon else iconRaw,
            iconWasSubstituted = substituted,
            badge = badge
        )
    }

    /**
     * One spec screen. Node validation is the feature machinery
     * unchanged (same tiers, same closed grammar, embed blocks
     * included); a Tier 1 problem drops the whole screen, exactly
     * as it drops a whole feature.
     */
    private fun validateScreen(
        el: JsonElement,
        ref: String,
        notes: MutableList<String>
    ): ShellScreen {
        val obj = el.asObjectOrNull() ?: throw Tier1("screen is not an object")
        val id = obj.string("id") ?: throw Tier1("screen has no id")
        if (!FeatureGrammar.SLUG.matches(id)) {
            throw Tier1("screen id is not a slug: $id")
        }
        val title = obj.string("title")?.takeIf { it.isNotEmpty() }
            ?: throw Tier1("screen $id has no title")
        val nodesEl = obj.get("nodes")
        if (nodesEl == null || !nodesEl.isJsonArray) {
            throw Tier1("screen $id has no nodes array")
        }
        val nodeArr = nodesEl.asJsonArray
        val screenRef = "screen $id"

        // Field declarations first, exactly as for features.
        val fields = mutableMapOf<String, FeatureNode.Field>()
        for (n in nodeArr) {
            val no = n.asObjectOrNull() ?: continue
            if (no.string("type") != "field") continue
            val fid = no.string("id") ?: continue
            val kind = no.string("kind") ?: continue
            if (!FeatureGrammar.SLUG.matches(fid)) continue
            if (kind !in FeatureGrammar.FIELD_KINDS) continue
            if (fields.containsKey(fid)) {
                throw Tier1("screen $id declares field $fid twice")
            }
            fields[fid] = FeatureNode.Field(
                fid, no.string("label") ?: "", kind, no.string("initial")
            )
        }

        val nodes = mutableListOf<FeatureNode>()
        nodeArr.forEachIndexed { ni, n ->
            val node = validateNode(n, screenRef, fields, notes, ni, allowEmbed = true)
            if (node != null) nodes.add(node)
        }
        return ShellScreen(id, title, nodes)
    }

    private fun validateFeature(
        el: JsonElement,
        ref: String,
        seenIds: Set<String>,
        disabledIds: Set<String>,
        notes: MutableList<String>
    ): ValidatedFeature {
        val obj = el.asObjectOrNull() ?: throw Tier1("feature is not an object")
        val id = obj.string("id") ?: throw Tier1("feature has no id")
        if (!FeatureGrammar.SLUG.matches(id)) throw Tier1("feature id is not a slug: $id")
        if (id in seenIds) throw Tier1("duplicate feature id: $id")
        val title = obj.string("title")?.takeIf { it.isNotEmpty() }
            ?: throw Tier1("feature $id has no title")
        val iconRaw = obj.string("icon") ?: throw Tier1("feature $id has no icon")
        val iconSubstituted = iconRaw !in iconNames
        val icon = if (iconSubstituted) defaultIcon else iconRaw
        val version = obj.longOrNull("version") ?: 0L
        if (obj.has("version") && obj.longOrNull("version") == null) {
            throw Tier1("feature $id version is not an integer")
        }
        val featureMinCore = obj.longOrNull("minCoreVersion")
        if (obj.has("minCoreVersion") && featureMinCore == null) {
            throw Tier1("feature $id minCoreVersion is not an integer")
        }
        if (featureMinCore != null && featureMinCore < 0) {
            throw Tier1("feature $id minCoreVersion is negative")
        }
        val requires = parseRequires(obj, id)
        val nodesEl = obj.get("nodes")
        if (nodesEl == null || !nodesEl.isJsonArray) {
            throw Tier1("feature $id has no nodes array")
        }
        val nodeArr = nodesEl.asJsonArray

        // Field declarations first: actions and values bind against them.
        val fields = mutableMapOf<String, FeatureNode.Field>()
        for (n in nodeArr) {
            val no = n.asObjectOrNull() ?: continue
            if (no.string("type") != "field") continue
            val fid = no.string("id") ?: continue
            val kind = no.string("kind") ?: continue
            if (!FeatureGrammar.SLUG.matches(fid)) continue
            if (kind !in FeatureGrammar.FIELD_KINDS) continue
            if (fields.containsKey(fid)) {
                throw Tier1("feature $id declares field $fid twice")
            }
            fields[fid] = FeatureNode.Field(
                fid, no.string("label") ?: "", kind, no.string("initial")
            )
        }

        val nodes = mutableListOf<FeatureNode>()
        nodeArr.forEachIndexed { ni, n ->
            val node = validateNode(n, id, fields, notes, ni)
            if (node != null) nodes.add(node)
        }
        return ValidatedFeature(
            id = id,
            title = title,
            icon = icon,
            iconWasSubstituted = iconSubstituted,
            version = version,
            minCoreVersion = featureMinCore,
            requires = requires,
            nodes = nodes,
            hiddenByCoreVersion =
                featureMinCore != null && featureMinCore > appVersionCode,
            disabled = id in disabledIds
        )
    }

    private fun parseRequires(obj: JsonObject, featureId: String): FeatureRequires {
        val el = obj.get("requires") ?: return FeatureRequires()
        val ro = el.asObjectOrNull()
            ?: throw Tier1("feature $featureId requires is not an object")
        fun idList(key: String, pattern: Regex): List<String> {
            val a = ro.get(key) ?: return emptyList()
            if (!a.isJsonArray) throw Tier1("feature $featureId requires.$key is not an array")
            return a.asJsonArray.map { e ->
                val s = e.asStringOrNull()
                    ?: throw Tier1("feature $featureId requires.$key entry is not a string")
                if (!pattern.matches(s)) {
                    throw Tier1("feature $featureId requires.$key entry is malformed: $s")
                }
                s
            }
        }
        return FeatureRequires(
            addons = idList("addons", FeatureGrammar.SLUG),
            deployments = idList("deployments", FeatureGrammar.GENERAL_ID)
        )
    }

    /** Returns the surviving node, or null when Tier 2 skips it.
     * Embed blocks are a shell-screen node: [allowEmbed] is true
     * only when validating a screen, never a feature. */
    private fun validateNode(
        el: JsonElement,
        featureId: String,
        fields: Map<String, FeatureNode.Field>,
        notes: MutableList<String>,
        index: Int,
        allowEmbed: Boolean = false
    ): FeatureNode? {
        fun skip(reason: String): FeatureNode? {
            notes.add("feature $featureId: skipped node $index: $reason")
            return null
        }
        val obj = el.asObjectOrNull() ?: return skip("node is not an object")
        val type = obj.string("type") ?: return skip("node has no type")
        if (type !in FeatureGrammar.NODE_TYPES) return skip("unknown node type: $type")
        return when (type) {
            "section" -> {
                val t = obj.string("title") ?: return skip("section has no title")
                FeatureNode.Section(t)
            }
            "text" -> {
                val t = obj.string("text") ?: return skip("text node has no text")
                FeatureNode.Text(t)
            }
            "divider" -> FeatureNode.Divider
            "embed" -> {
                if (!allowEmbed) {
                    return skip("embed is only valid in shell screens")
                }
                val t = obj.string("target")
                    ?: return skip("embed node has no target")
                if (t !in FeatureGrammar.EMBED_TARGETS) {
                    return skip("unknown embed target: $t")
                }
                FeatureNode.Embed(t)
            }
            "status" -> {
                val b = parseBinding(obj.get("binding"))
                    ?: return skip("status node has a bad binding")
                FeatureNode.Status(b, bindingAvailable(b))
            }
            "keyValue" -> {
                val label = obj.string("label") ?: return skip("keyValue has no label")
                val v = parseValue(obj.get("value"), fields)
                    ?: return skip("keyValue has a bad value")
                FeatureNode.KeyValue(label, v)
            }
            "field" -> {
                val f = fields[obj.string("id")]
                    ?: return skip("field node is malformed")
                // Rebuild from the raw node so label/initial are exact.
                FeatureNode.Field(
                    f.id,
                    obj.string("label") ?: return skip("field node has no label"),
                    f.kind,
                    obj.string("initial")
                )
            }
            "button" -> {
                val label = obj.string("label") ?: return skip("button has no label")
                var icon = obj.string("icon")
                if (icon != null && icon !in iconNames) icon = defaultIcon
                val actionEl = obj.get("action")
                    ?: throw Tier1("feature $featureId button has no action")
                val action = parseAction(actionEl, featureId, fields)
                FeatureNode.Button(label, icon, action)
            }
            else -> skip("unknown node type: $type")
        }
    }

    private fun parseBinding(el: JsonElement?): Binding? {
        val obj = el?.asObjectOrNull() ?: return null
        val source = obj.string("source") ?: return null
        if (source !in FeatureGrammar.BINDING_SOURCES) return null
        val id = obj.string("id") ?: return null
        val pattern =
            if (source == "deployment") FeatureGrammar.GENERAL_ID else FeatureGrammar.SLUG
        if (!pattern.matches(id)) return null
        return Binding(source, id)
    }

    private fun bindingAvailable(b: Binding): Boolean =
        if (b.source == "deployment") deploymentExists(b.id) else addonExists(b.id)

    private fun parseValue(
        el: JsonElement?,
        fields: Map<String, FeatureNode.Field>
    ): ValueSource? {
        if (el == null) return null
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            return ValueSource.Static(el.asString)
        }
        val obj = el.asObjectOrNull() ?: return null
        if (obj.has("binding")) {
            val b = parseBinding(obj.get("binding")) ?: return null
            return ValueSource.Bound(b, bindingAvailable(b))
        }
        if (obj.has("field")) {
            val fid = obj.string("field") ?: return null
            if (fid !in fields) return null
            return ValueSource.FieldRef(fid)
        }
        return null
    }

    /** Action problems are Tier 1: an action is never silently skipped. */
    private fun parseAction(
        el: JsonElement,
        featureId: String,
        fields: Map<String, FeatureNode.Field>
    ): FeatureAction {
        val obj = el.asObjectOrNull()
            ?: throw Tier1("feature $featureId action is not an object")
        val type = obj.string("type")
            ?: throw Tier1("feature $featureId action has no type")
        if (type !in FeatureGrammar.ACTION_TYPES) {
            throw Tier1("feature $featureId has unknown action type: $type")
        }
        return when (type) {
            "capability.invoke" -> {
                val capId = obj.string("capability")
                    ?: throw Tier1("feature $featureId capability.invoke has no capability")
                val schema = capabilities.schemaFor(capId)
                    ?: throw Tier1("feature $featureId names unknown capability: $capId")
                FeatureAction.CapabilityInvoke(
                    capId, parseParams(obj, featureId, capId, schema, fields)
                )
            }
            "deployment.start", "deployment.stop", "deployment.restart",
            "deployment.snapshot" -> {
                val dep = obj.string("deploymentId")
                    ?: throw Tier1("feature $featureId $type has no deploymentId")
                if (!FeatureGrammar.GENERAL_ID.matches(dep)) {
                    throw Tier1("feature $featureId $type has malformed deploymentId")
                }
                FeatureAction.Deployment(type, dep)
            }
            "nav.console" -> FeatureAction.NavConsole
            "nav.deployment" -> {
                val dep = obj.string("deploymentId")
                    ?: throw Tier1("feature $featureId nav.deployment has no deploymentId")
                if (!FeatureGrammar.GENERAL_ID.matches(dep)) {
                    throw Tier1("feature $featureId nav.deployment has malformed deploymentId")
                }
                FeatureAction.NavDeployment(dep)
            }
            "url.open" -> {
                val url = obj.string("url")
                    ?: throw Tier1("feature $featureId url.open has no url")
                val problem = UrlTemplate.validate(url)
                if (problem != null) {
                    throw Tier1("feature $featureId url.open: $problem")
                }
                for (ph in UrlTemplate.placeholders(url)) {
                    if (ph !in fields) {
                        throw Tier1(
                            "feature $featureId url.open references undeclared field: $ph"
                        )
                    }
                }
                FeatureAction.UrlOpen(url)
            }
            else -> throw Tier1("feature $featureId has unknown action type: $type")
        }
    }

    private fun parseParams(
        actionObj: JsonObject,
        featureId: String,
        capId: String,
        schema: CapabilitySchema,
        fields: Map<String, FeatureNode.Field>
    ): Map<String, ParamValue> {
        val out = mutableMapOf<String, ParamValue>()
        val paramsEl = actionObj.get("params")
        if (paramsEl != null) {
            val paramsObj = paramsEl.asObjectOrNull()
                ?: throw Tier1("feature $featureId $capId params is not an object")
            for ((name, v) in paramsObj.entrySet()) {
                val ps = schema.params[name]
                    ?: throw Tier1("feature $featureId $capId has unknown param: $name")
                out[name] = parseParamValue(v, featureId, capId, name, ps, fields)
            }
        }
        for ((name, ps) in schema.params) {
            if (ps.required && name !in out) {
                throw Tier1("feature $featureId $capId is missing required param: $name")
            }
        }
        return out
    }

    private fun parseParamValue(
        v: JsonElement,
        featureId: String,
        capId: String,
        name: String,
        ps: ParamSchema,
        fields: Map<String, FeatureNode.Field>
    ): ParamValue {
        if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
            val lit = v.asString
            if (!literalOk(lit, ps)) {
                throw Tier1("feature $featureId $capId param $name fails schema")
            }
            return ParamValue.Literal(lit)
        }
        val obj = v.asObjectOrNull()
        if (obj != null && obj.has("field")) {
            val fid = obj.string("field")
                ?: throw Tier1("feature $featureId $capId param $name has a bad field ref")
            val field = fields[fid]
                ?: throw Tier1("feature $featureId $capId param $name binds undeclared field $fid")
            if (field.kind != ps.kind) {
                throw Tier1(
                    "feature $featureId $capId param $name needs a ${ps.kind} field, got ${field.kind}"
                )
            }
            return ParamValue.FromField(fid)
        }
        throw Tier1("feature $featureId $capId param $name has an invalid value")
    }

    private fun literalOk(lit: String, ps: ParamSchema): Boolean = when (ps.kind) {
        "slug" -> FeatureGrammar.SLUG.matches(lit)
        else -> lit.length <= 512
    }

    // ---- small typed accessors (strict parser stores Long numbers) ----

    private fun JsonObject.long(key: String): Long? = longOrNull(key)

    private fun JsonObject.longOrNull(key: String): Long? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asLong else null
    }

    private fun JsonObject.string(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    private fun JsonElement.asObjectOrNull(): JsonObject? =
        if (isJsonObject) asJsonObject else null

    private fun JsonElement.asStringOrNull(): String? =
        if (isJsonPrimitive && asJsonPrimitive.isString) asString else null
}
