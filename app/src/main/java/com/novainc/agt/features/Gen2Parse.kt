package com.novainc.agt.features

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** A generation 2 Tier 1 rejection: the feature, screen or
 * definition carrying the problem is refused, with the reason.
 * The validator converts these into the same rejection records
 * generation 1 uses. */
class Gen2Reject(reason: String) : Exception(reason)

/**
 * The generation 2 parser (specFormat 3): turns raw spec JSON into
 * the validated gen2 model, applying the same tier discipline as
 * generation 1. Node problems skip the node with a note; action
 * problems and structural problems reject the carrying feature,
 * screen or definition. Nothing here touches Android state and
 * nothing throws on hostile input except [Gen2Reject].
 *
 * Components are expanded at the JSON level before node parsing:
 * a {"type":"use"} node is spliced with the component's raw nodes,
 * every {"param":"name"} object inside them replaced by the value
 * the use site supplied. Expansion is depth-bounded and rejects
 * cycles, so the parsed model never contains a live reference.
 */
class Gen2Parse(
    private val capabilities: CapabilitySchemas,
    private val iconNames: Set<String>,
    private val defaultIcon: String = "Squares",
    private val appVersionCode: Long = 0,
    private val deploymentExists: (String) -> Boolean = { true },
    private val addonExists: (String) -> Boolean = { true },
    /** Grammar generation 3 (specFormat 4): when true, the four
     * gen3 additions parse (shell drawer, tab badges, screen and
     * shell fabs, spec icons). The validator builds this parser
     * with the effective icon set (built-in names plus the
     * document's validated spec icon names) for format 4
     * documents only; formats 1 to 3 never see gen3 keys. */
    private val gen3: Boolean = false,
    /** Grammar generation 4 (specFormat 5): when true, the gen4
     * additions parse (deployment creation actions, envRows and
     * file fields, the terminal node, the templates source,
     * screen params) and the gen4 removals apply (no native tab
     * destinations, no embed node). Only format 5 documents are
     * ever parsed with this set. */
    private val gen4: Boolean = false
) {
    private companion object {
        /** Open param names (the deployment.create family): a
         * plain identifier, so the generation 4 contract params
         * gitUrl, autoRestart and batteryGuard are expressible. */
        val PARAM_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")
    }

    /** Parse context for one feature, screen or dialog body. */
    private class Ctx(
        val ownerRef: String,
        val fields: Map<String, FeatureNode.Field>,
        val notes: MutableList<String>,
        val components: Map<String, JsonArray>,
        /** Non-null while parsing the children of a list node with
         * this key: list.move actions bind to it. */
        val listKey: String? = null,
        /** True inside a list item template: field declarations
         * are forbidden and item refs are meaningful. */
        val inTemplate: Boolean = false,
        /** Embed nodes are a shell-screen surface only. */
        val allowEmbed: Boolean = false,
        /** Top-level menus resolve their field references against
         * whichever screen opens them, so field existence is
         * checked at prepare time instead of here. */
        val lenientFields: Boolean = false
    )

    // ---- features and screens ----

    fun parseFeature(
        el: JsonElement,
        ref: String,
        seenIds: Set<String>,
        disabledIds: Set<String>,
        notes: MutableList<String>,
        components: Map<String, JsonArray>
    ): ValidatedFeature {
        val obj = el.asObjectOrNull() ?: throw Gen2Reject("feature is not an object")
        val id = obj.string("id") ?: throw Gen2Reject("feature has no id")
        if (!FeatureGrammar.SLUG.matches(id)) {
            throw Gen2Reject("feature id is not a slug: $id")
        }
        if (id in seenIds) throw Gen2Reject("duplicate feature id: $id")
        val title = obj.string("title")?.takeIf { it.isNotEmpty() }
            ?: throw Gen2Reject("feature $id has no title")
        val iconRaw = obj.string("icon")
            ?: throw Gen2Reject("feature $id has no icon")
        val iconSubstituted = iconRaw !in iconNames
        val version = obj.longOrNull("version") ?: 0L
        if (obj.has("version") && obj.longOrNull("version") == null) {
            throw Gen2Reject("feature $id version is not an integer")
        }
        val featureMinCore = obj.longOrNull("minCoreVersion")
        if (obj.has("minCoreVersion") && featureMinCore == null) {
            throw Gen2Reject("feature $id minCoreVersion is not an integer")
        }
        if (featureMinCore != null && featureMinCore < 0) {
            throw Gen2Reject("feature $id minCoreVersion is negative")
        }
        val requires = parseRequires(obj, id)
        val nodesEl = obj.get("nodes")
        if (nodesEl == null || !nodesEl.isJsonArray) {
            throw Gen2Reject("feature $id has no nodes array")
        }
        val expanded = expand(nodesEl.asJsonArray, components, emptyList(), id)
        val fields = collectFields(expanded, id)
        val ctx = Ctx(id, fields, notes, components)
        val nodes = parseNodes(expanded, ctx, "n")
        if (nodes.size > FeatureGrammar.MAX_NODES_PER_SCREEN) {
            throw Gen2Reject("feature $id exceeds the node bound")
        }
        return ValidatedFeature(
            id = id,
            title = title,
            icon = if (iconSubstituted) defaultIcon else iconRaw,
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

    fun parseScreen(
        el: JsonElement,
        ref: String,
        notes: MutableList<String>,
        components: Map<String, JsonArray>
    ): ShellScreen {
        val obj = el.asObjectOrNull() ?: throw Gen2Reject("screen is not an object")
        val id = obj.string("id") ?: throw Gen2Reject("screen has no id")
        if (!FeatureGrammar.SLUG.matches(id)) {
            throw Gen2Reject("screen id is not a slug: $id")
        }
        val title = obj.string("title")?.takeIf { it.isNotEmpty() }
            ?: throw Gen2Reject("screen $id has no title")
        val linkId = obj.string("linkId")
        if (linkId != null && !FeatureGrammar.SLUG.matches(linkId)) {
            throw Gen2Reject("screen $id linkId is not a slug: $linkId")
        }
        val nodesEl = obj.get("nodes")
        if (nodesEl == null || !nodesEl.isJsonArray) {
            throw Gen2Reject("screen $id has no nodes array")
        }
        val expanded = expand(nodesEl.asJsonArray, components, emptyList(), id)
        val fields = collectFields(expanded, id)
        val ctx = Ctx(id, fields, notes, components, allowEmbed = true)
        val nodes = parseNodes(expanded, ctx, "n")
        if (nodes.size > FeatureGrammar.MAX_NODES_PER_SCREEN) {
            throw Gen2Reject("screen $id exceeds the node bound")
        }
        // Generation 3: the screen's own fab parses in the
        // screen's context, so its action binds the screen's
        // fields like any other screen action. A bad fab is an
        // action problem in this screen and drops the screen,
        // exactly as a bad node action does.
        val fab = if (gen3) {
            obj.get("fab")?.let { parseFab(it, ctx) }
        } else {
            null
        }
        // Grammar generation 4: the params this screen must be
        // opened with, declared by name.
        val requiredParams = mutableListOf<String>()
        if (gen4) {
            obj.get("requiredParams")?.let { el ->
                if (!el.isJsonArray) {
                    throw Gen2Reject("screen $id requiredParams is not an array")
                }
                if (el.asJsonArray.size() > 8) {
                    throw Gen2Reject("screen $id declares too many required params")
                }
                for (entry in el.asJsonArray) {
                    val name = entry.asStringOrNull()
                        ?: throw Gen2Reject("screen $id required param is not a string")
                    if (!FeatureGrammar.SLUG.matches(name)) {
                        throw Gen2Reject("screen $id required param is not a slug: $name")
                    }
                    requiredParams.add(name)
                }
            }
        }
        return ShellScreen(id, title, nodes, linkId, fab, requiredParams)
    }

    private fun parseRequires(obj: JsonObject, featureId: String): FeatureRequires {
        val el = obj.get("requires") ?: return FeatureRequires()
        val ro = el.asObjectOrNull()
            ?: throw Gen2Reject("feature $featureId requires is not an object")
        fun idList(key: String, pattern: Regex): List<String> {
            val a = ro.get(key) ?: return emptyList()
            if (!a.isJsonArray) {
                throw Gen2Reject("feature $featureId requires.$key is not an array")
            }
            return a.asJsonArray.map { e ->
                val s = e.asStringOrNull()
                    ?: throw Gen2Reject("feature $featureId requires.$key entry is not a string")
                if (!pattern.matches(s)) {
                    throw Gen2Reject("feature $featureId requires.$key entry is malformed: $s")
                }
                s
            }
        }
        return FeatureRequires(
            addons = idList("addons", FeatureGrammar.SLUG),
            deployments = idList("deployments", FeatureGrammar.GENERAL_ID)
        )
    }

    // ---- component expansion (JSON level) ----

    /** The raw component table of a document: id to raw node array.
     * Malformed entries are dropped with a note; a use of a dropped
     * or unknown component rejects the carrying feature. */
    fun rawComponents(body: JsonObject, notes: MutableList<String>): Map<String, JsonArray> {
        val el = body.get("components") ?: return emptyMap()
        if (!el.isJsonArray) {
            notes.add("components: not an array, ignored")
            return emptyMap()
        }
        val out = mutableMapOf<String, JsonArray>()
        for (entry in el.asJsonArray) {
            val obj = entry.asObjectOrNull() ?: continue
            val id = obj.string("id") ?: continue
            val nodes = obj.get("nodes")
            if (!FeatureGrammar.SLUG.matches(id) || nodes == null || !nodes.isJsonArray) {
                notes.add("components: entry $id is malformed, dropped")
                continue
            }
            if (id in out) {
                notes.add("components: duplicate id $id, dropped")
                continue
            }
            out[id] = nodes.asJsonArray
        }
        return out
    }

    private fun expand(
        nodes: JsonArray,
        components: Map<String, JsonArray>,
        stack: List<String>,
        ownerRef: String
    ): JsonArray {
        if (stack.size > FeatureGrammar.MAX_COMPONENT_DEPTH) {
            throw Gen2Reject("$ownerRef: component expansion too deep")
        }
        val out = JsonArray()
        for (el in nodes) {
            val obj = el.asObjectOrNull()
            if (obj == null || obj.string("type") != "use") {
                out.add(expandDeep(el, components, stack, ownerRef))
                continue
            }
            val ref = obj.string("ref")
                ?: throw Gen2Reject("$ownerRef: use node has no ref")
            if (ref in stack) {
                throw Gen2Reject("$ownerRef: component cycle at $ref")
            }
            val body = components[ref]
                ?: throw Gen2Reject("$ownerRef: use of unknown component: $ref")
            val withObj = obj.get("with")?.asObjectOrNull() ?: JsonObject()
            val substituted = substituteParams(body, withObj)
            val expandedInner = expand(
                substituted.asJsonArray, components, stack + ref, ownerRef
            )
            for (inner in expandedInner) out.add(inner)
        }
        return out
    }

    /** Keys whose array values hold node lists, wherever they
     * appear inside a node (containers, forms, lists, dialogs). */
    private val NODE_ARRAY_KEYS = setOf("children", "itemTemplate", "nodes")

    /** Expand use nodes nested inside containers: a deep copy of
     * [el] in which every node array under a known key is itself
     * expanded. Non-node data (queries, values, params) is copied
     * structurally unchanged. */
    private fun expandDeep(
        el: JsonElement,
        components: Map<String, JsonArray>,
        stack: List<String>,
        ownerRef: String
    ): JsonElement = when {
        el.isJsonObject -> {
            val copy = JsonObject()
            for ((k, v) in el.asJsonObject.entrySet()) {
                copy.add(
                    k, when {
                        v.isJsonArray && k in NODE_ARRAY_KEYS ->
                            expand(v.asJsonArray, components, stack, ownerRef)
                        v.isJsonArray && k == "pages" -> {
                            val pages = JsonArray()
                            for (p in v.asJsonArray) {
                                pages.add(
                                    if (p.isJsonArray) {
                                        expand(p.asJsonArray, components, stack, ownerRef)
                                    } else {
                                        p
                                    }
                                )
                            }
                            pages
                        }
                        else -> expandDeep(v, components, stack, ownerRef)
                    }
                )
            }
            copy
        }
        el.isJsonArray -> {
            val copy = JsonArray()
            for (v in el.asJsonArray) {
                copy.add(expandDeep(v, components, stack, ownerRef))
            }
            copy
        }
        else -> el
    }

    /** Deep-copy [el], replacing every {"param":"name"} object with
     * the use site's value for that name. A param with no supplied
     * value rejects the feature: a half-substituted component is
     * never rendered. */
    private fun substituteParams(el: JsonElement, withObj: JsonObject): JsonElement {
        val obj = el.asObjectOrNull()
        if (obj != null && obj.size() == 1 && obj.has("param")) {
            val name = obj.string("param")
                ?: throw Gen2Reject("param reference is not a string")
            val value = withObj.get(name)
                ?: throw Gen2Reject("component param not supplied: $name")
            return value.deepCopy()
        }
        return when {
            el.isJsonObject -> {
                val copy = JsonObject()
                for ((k, v) in el.asJsonObject.entrySet()) {
                    copy.add(k, substituteParams(v, withObj))
                }
                copy
            }
            el.isJsonArray -> {
                val copy = JsonArray()
                for (v in el.asJsonArray) copy.add(substituteParams(v, withObj))
                copy
            }
            else -> el
        }
    }

    // ---- field collection over expanded raw nodes ----

    private fun collectFields(
        nodes: JsonArray,
        ownerRef: String
    ): Map<String, FeatureNode.Field> {
        val fields = mutableMapOf<String, FeatureNode.Field>()
        fun declare(obj: JsonObject) {
            val fid = obj.string("id") ?: return
            val kind = obj.string("kind") ?: return
            if (!FeatureGrammar.SLUG.matches(fid)) return
            // An unknown or deferred field kind (for example
            // qrScan, which has no backing capture stack) rejects
            // the feature rather than silently dropping the field.
            if (kind !in FeatureGrammar.FIELD_KINDS &&
                kind !in FeatureGrammar.GEN2_FIELD_KINDS &&
                !(gen4 && kind in FeatureGrammar.GEN4_FIELD_KINDS)
            ) {
                throw Gen2Reject("$ownerRef field $fid has unknown kind: $kind")
            }
            if (fields.containsKey(fid)) {
                throw Gen2Reject("$ownerRef declares field $fid twice")
            }
            fields[fid] = FeatureNode.Field(
                fid,
                obj.string("label") ?: "",
                kind,
                obj.string("initial"),
                parseFieldExtras(obj, ownerRef, fid)
            )
        }
        fun walk(arr: JsonArray, inTemplate: Boolean) {
            for (el in arr) {
                val obj = el.asObjectOrNull() ?: continue
                when (obj.string("type")) {
                    "field" -> if (!inTemplate) declare(obj)
                    "list" -> obj.get("itemTemplate")?.let {
                        if (it.isJsonArray) walk(it.asJsonArray, inTemplate = true)
                    }
                    "form", "card", "row", "column", "grid", "collapsible",
                    "stickyFooter", "conditional" ->
                        childArray(obj)?.let { walk(it, inTemplate) }
                    "flow" -> obj.get("steps")?.let { steps ->
                        if (steps.isJsonArray) for (s in steps.asJsonArray) {
                            s.asObjectOrNull()?.let { so ->
                                childArray(so)?.let { walk(it, inTemplate) }
                            }
                        }
                    }
                    "screenTabs" -> obj.get("tabs")?.let { tabs ->
                        if (tabs.isJsonArray) for (t in tabs.asJsonArray) {
                            t.asObjectOrNull()?.let { to ->
                                childArray(to)?.let { walk(it, inTemplate) }
                            }
                        }
                    }
                    "carousel" -> obj.get("pages")?.let { pages ->
                        if (pages.isJsonArray) for (p in pages.asJsonArray) {
                            if (p.isJsonArray) walk(p.asJsonArray, inTemplate)
                        }
                    }
                }
            }
        }
        walk(nodes, inTemplate = false)
        return fields
    }

    private fun childArray(obj: JsonObject): JsonArray? {
        val c = obj.get("children")
        return if (c != null && c.isJsonArray) c.asJsonArray else null
    }

    private fun parseFieldExtras(
        obj: JsonObject,
        ownerRef: String,
        fieldId: String
    ): FieldExtras? {
        val kind = obj.string("kind") ?: return null
        val hasExtras = listOf(
            "options", "min", "max", "step", "required", "minLen",
            "maxLen", "pattern", "errorText", "source"
        ).any { obj.has(it) }
        if (!hasExtras && kind in FeatureGrammar.FIELD_KINDS) return null
        val options = mutableListOf<String>()
        obj.get("options")?.let { el ->
            if (!el.isJsonArray) {
                throw Gen2Reject("$ownerRef field $fieldId options is not an array")
            }
            for (o in el.asJsonArray) {
                options.add(
                    o.asStringOrNull()
                        ?: throw Gen2Reject("$ownerRef field $fieldId option is not a string")
                )
            }
            if (options.size > FeatureGrammar.MAX_FIELD_OPTIONS) {
                throw Gen2Reject("$ownerRef field $fieldId has too many options")
            }
        }
        if (kind in setOf("radio", "select", "multiSelect", "checkbox") &&
            options.isEmpty()
        ) {
            throw Gen2Reject("$ownerRef field $fieldId of kind $kind needs options")
        }
        val pattern = obj.string("pattern")
        if (pattern != null) {
            try {
                Regex(pattern)
            } catch (e: Exception) {
                throw Gen2Reject("$ownerRef field $fieldId pattern does not compile")
            }
        }
        val source = obj.string("source")
        if (source != null && source !in FeatureGrammar.DATA_SOURCES) {
            throw Gen2Reject("$ownerRef field $fieldId names unknown source: $source")
        }
        return FieldExtras(
            options = options,
            min = obj.doubleOrNull("min"),
            max = obj.doubleOrNull("max"),
            step = obj.doubleOrNull("step"),
            required = obj.boolOrNull("required") ?: false,
            minLen = obj.longOrNull("minLen")?.toInt(),
            maxLen = obj.longOrNull("maxLen")?.toInt(),
            pattern = pattern,
            errorText = obj.string("errorText"),
            source = source
        )
    }

    // ---- node parsing ----

    private fun parseNodes(arr: JsonArray, ctx: Ctx, path: String): List<FeatureNode> {
        val out = mutableListOf<FeatureNode>()
        arr.forEachIndexed { i, el ->
            val node = parseNode(el, ctx, "$path.$i")
            if (node != null) out.add(node)
        }
        return out
    }

    private fun parseNode(el: JsonElement, ctx: Ctx, path: String): FeatureNode? {
        fun skip(reason: String): FeatureNode? {
            ctx.notes.add("${ctx.ownerRef}: skipped node $path: $reason")
            return null
        }
        val obj = el.asObjectOrNull() ?: return skip("node is not an object")
        val type = obj.string("type") ?: return skip("node has no type")
        val allTypes = FeatureGrammar.NODE_TYPES + FeatureGrammar.GEN2_NODE_TYPES +
            if (gen4) FeatureGrammar.GEN4_NODE_TYPES else emptySet()
        // The grammar is closed: an unknown node type rejects the
        // feature (Tier 1), it is never silently skipped. A spec
        // that names a node this build does not know is a spec
        // error, and rendering half of it would hide that.
        if (type !in allTypes) {
            throw Gen2Reject("${ctx.ownerRef} has unknown node type: $type")
        }
        return when (type) {
            // Generation 1 nodes, gen2 semantics for actions/fields.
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
                if (gen4) {
                    // Grammar generation 4 removes the embed node:
                    // every former embed surface is ordinary nodes
                    // over the data layer, and the console is the
                    // terminal node. A format 5 document carrying
                    // an embed is rejected at the carrying screen.
                    throw Gen2Reject(
                        "${ctx.ownerRef} uses an embed node, removed at specFormat 5"
                    )
                }
                if (!ctx.allowEmbed) {
                    return skip("embed is only valid in shell screens")
                }
                val t = obj.string("target") ?: return skip("embed has no target")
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
                val label = obj.string("label")
                    ?: return skip("keyValue has no label")
                val v = parseKeyValue(obj.get("value"), ctx)
                    ?: return skip("keyValue has a bad value")
                FeatureNode.KeyValue(label, v)
            }
            "field" -> {
                if (ctx.inTemplate) {
                    return skip("field nodes are not allowed in item templates")
                }
                val f = ctx.fields[obj.string("id")]
                    ?: return skip("field node is malformed")
                FeatureNode.Field(
                    f.id,
                    obj.string("label") ?: return skip("field node has no label"),
                    f.kind,
                    obj.string("initial"),
                    f.extras
                )
            }
            "button" -> {
                val label = obj.string("label")
                    ?: return skip("button has no label")
                var icon = obj.string("icon")
                if (icon != null && icon !in iconNames) icon = defaultIcon
                val actionEl = obj.get("action")
                    ?: throw Gen2Reject("${ctx.ownerRef} button has no action")
                val (action, mods) = parseActionWithModifiers(actionEl, ctx)
                FeatureNode.Button(label, icon, action, mods)
            }
            else -> parseGen2Node(type, obj, ctx, path)
        }
    }

    // ---- generation 2 node types ----

    private fun parseGen2Node(
        type: String,
        obj: JsonObject,
        ctx: Ctx,
        path: String
    ): FeatureNode? {
        fun skip(reason: String): FeatureNode? {
            ctx.notes.add("${ctx.ownerRef}: skipped node $path: $reason")
            return null
        }
        fun textOf(key: String = "text"): Gen2Value? {
            val el = obj.get(key) ?: return null
            return parseValue(el, ctx, asTemplate = true)
        }
        fun dataOf(key: String = "value"): Gen2Value? {
            val el = obj.get(key) ?: return null
            return parseValue(el, ctx, asTemplate = false)
        }
        fun children(key: String = "children", childCtx: Ctx = ctx): List<FeatureNode>? {
            val arr = obj.get(key)
            if (arr == null || !arr.isJsonArray) return null
            return parseNodes(arr.asJsonArray, childCtx, path)
        }
        return when (type) {
            "terminal" -> {
                // Grammar generation 4: the live shell console
                // component. It carries no configuration at all;
                // the spec only places it.
                if (!gen4) return skip("terminal is a generation 4 node")
                TerminalNode
            }
            "heading" -> {
                val level = obj.longOrNull("level") ?: 1L
                if (level !in 1..3) return skip("heading level out of range")
                val t = textOf() ?: return skip("heading has no text")
                Heading(t, level.toInt())
            }
            "caption" -> Caption(textOf() ?: return skip("caption has no text"))
            "monoText" -> MonoText(textOf() ?: return skip("monoText has no text"))
            "quote" -> Quote(textOf() ?: return skip("quote has no text"))
            "copyText" -> CopyText(textOf() ?: return skip("copyText has no text"))
            "linkText" -> {
                val t = textOf() ?: return skip("linkText has no text")
                val actionEl = obj.get("action")
                    ?: throw Gen2Reject("${ctx.ownerRef} linkText has no action")
                val (action, mods) = parseActionWithModifiers(actionEl, ctx)
                LinkText(t, action, mods)
            }
            "bulletList", "numberList", "checkList" -> {
                val arr = obj.get("items")
                if (arr == null || !arr.isJsonArray) {
                    return skip("$type has no items")
                }
                if (arr.asJsonArray.size() > 64) return skip("$type has too many items")
                val items = arr.asJsonArray.map { el ->
                    parseValue(el, ctx, asTemplate = true)
                        ?: return skip("$type has a bad item")
                }
                SimpleList(type, items)
            }
            "statusDot" -> {
                val v = dataOf() ?: return skip("statusDot has no value")
                StatusDot(v, obj.string("label"))
            }
            "labeledDivider" -> {
                val label = obj.string("label")
                    ?: return skip("labeledDivider has no label")
                LabeledDivider(label)
            }
            "spacer" -> {
                val size = obj.string("size") ?: "medium"
                if (size !in setOf("small", "medium", "large")) {
                    return skip("spacer has a bad size: $size")
                }
                SpacerNode(size)
            }
            "iconLabel" -> {
                val iconRaw = obj.string("icon")
                    ?: return skip("iconLabel has no icon")
                val icon = if (iconRaw in iconNames) iconRaw else defaultIcon
                val t = textOf() ?: return skip("iconLabel has no text")
                IconLabel(icon, t)
            }
            "avatarGroup" -> {
                val arr = obj.get("values")
                if (arr == null || !arr.isJsonArray) {
                    return skip("avatarGroup has no values")
                }
                if (arr.asJsonArray.size() > 12) {
                    return skip("avatarGroup has too many values")
                }
                val values = arr.asJsonArray.map { el ->
                    parseValue(el, ctx, asTemplate = false)
                        ?: return skip("avatarGroup has a bad value")
                }
                AvatarGroup(values)
            }
            "image" -> {
                val v = dataOf() ?: return skip("image has no value")
                val h = obj.longOrNull("height")
                if (h != null && h !in 40..600) return skip("image height out of range")
                ImageNode(v, h?.toInt())
            }
            "badge" -> {
                val t = textOf() ?: return skip("badge has no text")
                val tone = obj.string("tone") ?: "neutral"
                if (tone !in setOf("neutral", "gold", "emerald", "amber", "danger")) {
                    return skip("badge has a bad tone: $tone")
                }
                Badge(t, tone)
            }
            "chipRow" -> {
                val arr = obj.get("chips")
                if (arr == null || !arr.isJsonArray) return skip("chipRow has no chips")
                val chips = mutableListOf<ChipRow.Chip>()
                for (el in arr.asJsonArray) {
                    val co = el.asObjectOrNull() ?: return skip("chip is not an object")
                    val t = co.get("text")?.let { parseValue(it, ctx, asTemplate = true) }
                        ?: return skip("chip has no text")
                    val actionEl = co.get("action")
                    if (actionEl == null) {
                        chips.add(ChipRow.Chip(t, null))
                    } else {
                        val (action, mods) = parseActionWithModifiers(actionEl, ctx)
                        chips.add(ChipRow.Chip(t, action, mods))
                    }
                }
                ChipRow(chips)
            }
            "progressBar", "progressRing", "meter" -> {
                val v = dataOf() ?: return skip("$type has no value")
                val min = obj.doubleOrNull("min") ?: 0.0
                val max = obj.doubleOrNull("max") ?: 100.0
                if (max <= min) return skip("$type has max <= min")
                Progress(type, v, min, max, obj.string("label"))
            }
            "banner" -> {
                val kind = obj.string("kind") ?: "info"
                if (kind !in setOf("info", "warning", "danger")) {
                    return skip("banner has a bad kind: $kind")
                }
                val t = textOf() ?: return skip("banner has no text")
                val actionEl = obj.get("action")
                if (actionEl == null) {
                    Banner(kind, t, null)
                } else {
                    val (action, mods) = parseActionWithModifiers(actionEl, ctx)
                    Banner(kind, t, action, mods)
                }
            }
            "skeleton" -> Skeleton
            "emptyState" -> EmptyStateNode(
                textOf() ?: return skip("emptyState has no text")
            )
            "errorState" -> {
                val t = textOf() ?: return skip("errorState has no text")
                val actionEl = obj.get("action")
                if (actionEl == null) {
                    ErrorStateNode(t, null)
                } else {
                    val (action, mods) = parseActionWithModifiers(actionEl, ctx)
                    ErrorStateNode(t, action, mods)
                }
            }
            "row" -> RowNode(children() ?: return skip("row has no children"))
            "column" -> ColumnNode(children() ?: return skip("column has no children"))
            "card" -> CardNode(children() ?: return skip("card has no children"))
            "stickyFooter" -> StickyFooter(
                children() ?: return skip("stickyFooter has no children")
            )
            "grid" -> {
                val cols = obj.longOrNull("columns")
                if (cols == null || cols !in 2..4) {
                    return skip("grid columns out of range")
                }
                GridNode(cols.toInt(), children() ?: return skip("grid has no children"))
            }
            "collapsible" -> {
                val title = obj.string("title")
                    ?: return skip("collapsible has no title")
                Collapsible(
                    title,
                    obj.boolOrNull("open") ?: false,
                    children() ?: return skip("collapsible has no children")
                )
            }
            "screenTabs" -> {
                val arr = obj.get("tabs")
                if (arr == null || !arr.isJsonArray) {
                    return skip("screenTabs has no tabs")
                }
                val tabs = mutableListOf<ScreenTabs.Tab>()
                for (el in arr.asJsonArray) {
                    val to = el.asObjectOrNull()
                        ?: return skip("screenTabs tab is not an object")
                    val label = to.string("label")
                        ?: return skip("screenTabs tab has no label")
                    val kids = to.get("children")
                    if (kids == null || !kids.isJsonArray) {
                        return skip("screenTabs tab has no children")
                    }
                    tabs.add(
                        ScreenTabs.Tab(label, parseNodes(kids.asJsonArray, ctx, path))
                    )
                }
                if (tabs.isEmpty()) return skip("screenTabs has no usable tabs")
                ScreenTabs(tabs)
            }
            "carousel" -> {
                val arr = obj.get("pages")
                if (arr == null || !arr.isJsonArray) {
                    return skip("carousel has no pages")
                }
                val pages = mutableListOf<List<FeatureNode>>()
                for (p in arr.asJsonArray) {
                    if (!p.isJsonArray) return skip("carousel page is not an array")
                    pages.add(parseNodes(p.asJsonArray, ctx, path))
                }
                Carousel(pages)
            }
            "conditional" -> {
                val whenEl = obj.get("when")
                val expr = ExprParser.parse(whenEl)
                    ?: return skip("conditional has a bad when expression")
                Conditional(
                    expr,
                    children() ?: return skip("conditional has no children")
                )
            }
            "list" -> parseListNode(obj, ctx, path)
            "table" -> {
                val q = queryOf(obj, ctx) ?: return skip("table has a bad query")
                val arr = obj.get("columns")
                if (arr == null || !arr.isJsonArray) {
                    return skip("table has no columns")
                }
                if (arr.asJsonArray.size() !in 1..8) {
                    return skip("table column count out of range")
                }
                val columns = mutableListOf<TableNode.Column>()
                for (el in arr.asJsonArray) {
                    val co = el.asObjectOrNull()
                        ?: return skip("table column is not an object")
                    val label = co.string("label")
                        ?: return skip("table column has no label")
                    val field = co.string("field")
                    if (field == null || !ExprParser.isPath(field)) {
                        return skip("table column has a bad field")
                    }
                    columns.add(TableNode.Column(label, field))
                }
                TableNode(q, columns)
            }
            "chart" -> {
                val kind = obj.string("kind")
                if (kind == null || kind !in FeatureGrammar.CHART_KINDS) {
                    return skip("chart has a bad kind")
                }
                val q = queryOf(obj, ctx) ?: return skip("chart has a bad query")
                val valueField = obj.string("valueField")
                if (valueField == null || !ExprParser.isPath(valueField)) {
                    return skip("chart has a bad valueField")
                }
                val labelField = obj.string("labelField")
                if (labelField != null && !ExprParser.isPath(labelField)) {
                    return skip("chart has a bad labelField")
                }
                ChartNode(kind, q, labelField, valueField, obj.doubleOrNull("dangerAbove"))
            }
            "logView" -> LogView(
                queryOf(obj, ctx) ?: return skip("logView has a bad query")
            )
            "timeline" -> TimelineNode(
                queryOf(obj, ctx) ?: return skip("timeline has a bad query")
            )
            "calendar" -> {
                val q = queryOf(obj, ctx) ?: return skip("calendar has a bad query")
                val dateField = obj.string("dateField")
                if (dateField == null || !ExprParser.isPath(dateField)) {
                    return skip("calendar has a bad dateField")
                }
                CalendarNode(q, dateField)
            }
            "fileBrowser" -> {
                val q = queryOf(obj, ctx) ?: return skip("fileBrowser has a bad query")
                if (q.source != "files") {
                    return skip("fileBrowser needs the files source")
                }
                FileBrowser(q)
            }
            "exportButton" -> {
                val label = obj.string("label")
                    ?: return skip("exportButton has no label")
                ExportButton(
                    label,
                    queryOf(obj, ctx) ?: return skip("exportButton has a bad query")
                )
            }
            "sensitiveValue" -> {
                val v = dataOf() ?: return skip("sensitiveValue has no value")
                val label = obj.string("label")
                    ?: return skip("sensitiveValue has no label")
                SensitiveValue(v, label)
            }
            "qrCode" -> QrCode(dataOf() ?: return skip("qrCode has no value"))
            "mediaPlayer" -> {
                val kind = obj.string("kind")
                if (kind != "audio" && kind != "video") {
                    return skip("mediaPlayer has a bad kind")
                }
                MediaPlayer(
                    dataOf() ?: return skip("mediaPlayer has no value"), kind
                )
            }
            "screenshotView" -> {
                val q = queryOf(obj, ctx)
                    ?: return skip("screenshotView has a bad query")
                if (q.source != "screenshots") {
                    return skip("screenshotView needs the screenshots source")
                }
                ScreenshotView(q)
            }
            "form" -> {
                val id = obj.string("id")
                if (id == null || !FeatureGrammar.SLUG.matches(id)) {
                    return skip("form has a bad id")
                }
                val kids = children() ?: return skip("form has no children")
                val submitEl = obj.get("submitAction")
                var submitAction: FeatureAction? = null
                var submitMods = ActionModifiers.NONE
                if (submitEl != null) {
                    val parsed = parseActionWithModifiers(submitEl, ctx)
                    submitAction = parsed.first
                    submitMods = parsed.second
                }
                FormNode(
                    id, kids, obj.string("submitLabel"), submitAction, submitMods
                )
            }
            "flow" -> {
                val id = obj.string("id")
                if (id == null || !FeatureGrammar.SLUG.matches(id)) {
                    return skip("flow has a bad id")
                }
                val arr = obj.get("steps")
                if (arr == null || !arr.isJsonArray) {
                    return skip("flow has no steps")
                }
                val steps = mutableListOf<FlowNode.Step>()
                val stepIds = mutableSetOf<String>()
                for (el in arr.asJsonArray) {
                    val so = el.asObjectOrNull()
                        ?: return skip("flow step is not an object")
                    val sid = so.string("id")
                    if (sid == null || !FeatureGrammar.SLUG.matches(sid)) {
                        return skip("flow step has a bad id")
                    }
                    if (!stepIds.add(sid)) return skip("flow step id repeats: $sid")
                    val stitle = so.string("title")
                        ?: return skip("flow step has no title")
                    val kids = so.get("children")
                    if (kids == null || !kids.isJsonArray) {
                        return skip("flow step has no children")
                    }
                    val nextWhen = so.get("nextWhen")?.let { ExprParser.parse(it) }
                    if (so.has("nextWhen") && nextWhen == null) {
                        return skip("flow step has a bad nextWhen")
                    }
                    steps.add(
                        FlowNode.Step(
                            sid, stitle,
                            parseNodes(kids.asJsonArray, ctx, path), nextWhen
                        )
                    )
                }
                if (steps.isEmpty()) return skip("flow has no usable steps")
                FlowNode(id, steps)
            }
            "use" -> skip("use node was not expanded")
            else -> skip("unknown node type: $type")
        }
    }

    private fun parseListNode(obj: JsonObject, ctx: Ctx, path: String): FeatureNode? {
        fun skip(reason: String): FeatureNode? {
            ctx.notes.add("${ctx.ownerRef}: skipped node $path: $reason")
            return null
        }
        val query = queryOf(obj, ctx) ?: return skip("list has a bad query")
        val templateEl = obj.get("itemTemplate")
        if (templateEl == null || !templateEl.isJsonArray) {
            return skip("list has no itemTemplate")
        }
        val listKey = "${ctx.ownerRef}:$path"
        val templateCtx = Ctx(
            ctx.ownerRef, ctx.fields, ctx.notes, ctx.components,
            listKey = listKey, inTemplate = true,
            allowEmbed = false, lenientFields = ctx.lenientFields
        )
        val template = parseNodes(templateEl.asJsonArray, templateCtx, path)
        var tapAction: FeatureAction? = null
        var tapMods = ActionModifiers.NONE
        obj.get("tapAction")?.let {
            val parsed = parseActionWithModifiers(it, templateCtx)
            tapAction = parsed.first
            tapMods = parsed.second
        }
        var swipeLeft: FeatureAction? = null
        var swipeRight: FeatureAction? = null
        obj.get("swipeLeft")?.let { swipeLeft = parseAction(it, templateCtx) }
        obj.get("swipeRight")?.let { swipeRight = parseAction(it, templateCtx) }
        val menu = obj.get("menu")?.let {
            if (!it.isJsonArray) return skip("list menu is not an array")
            parseMenuItems(it.asJsonArray, templateCtx)
        }
        return ListNode(
            listKey = listKey,
            query = query,
            itemTemplate = template,
            tapAction = tapAction,
            tapModifiers = tapMods,
            menu = menu,
            swipeLeft = swipeLeft,
            swipeRight = swipeRight,
            dragReorder = obj.boolOrNull("dragReorder") ?: false,
            searchable = obj.boolOrNull("searchable") ?: false,
            emptyText = obj.string("emptyText")
        )
    }

    private fun queryOf(obj: JsonObject, ctx: Ctx): Query? {
        val q = obj.get("query")?.asObjectOrNull() ?: return null
        return parseQuery(q, ctx)
    }

    private fun parseQuery(obj: JsonObject, ctx: Ctx): Query? {
        val source = obj.string("source") ?: return null
        // An unknown or deferred data source rejects the feature:
        // a query against data that does not exist must never
        // degrade into an empty list the user cannot tell apart
        // from real emptiness.
        if (source !in FeatureGrammar.DATA_SOURCES &&
            !(gen4 && source in FeatureGrammar.GEN4_DATA_SOURCES)
        ) {
            throw Gen2Reject("${ctx.ownerRef} query names unknown source: $source")
        }
        val filter = mutableListOf<FilterCond>()
        obj.get("filter")?.let { el ->
            if (!el.isJsonArray) return null
            if (el.asJsonArray.size() > FeatureGrammar.MAX_QUERY_FILTERS) return null
            for (c in el.asJsonArray) {
                val co = c.asObjectOrNull() ?: return null
                val field = co.string("field") ?: return null
                if (!ExprParser.isPath(field)) return null
                val op = co.string("op") ?: return null
                if (op !in FeatureGrammar.FILTER_OPS) return null
                val value = co.get("value")?.let {
                    parseValue(it, ctx, asTemplate = false)
                }
                if (co.has("value") && value == null) return null
                val values = mutableListOf<Gen2Value>()
                co.get("values")?.let { vs ->
                    if (!vs.isJsonArray) return null
                    for (v in vs.asJsonArray) {
                        values.add(
                            parseValue(v, ctx, asTemplate = false) ?: return null
                        )
                    }
                }
                if (op == "in" && values.isEmpty()) return null
                filter.add(FilterCond(field, op, value, values))
            }
        }
        val filterMode = obj.string("filterMode") ?: "and"
        if (filterMode != "and" && filterMode != "or") return null
        val sort = mutableListOf<SortKey>()
        obj.get("sort")?.let { el ->
            if (!el.isJsonArray) return null
            for (s in el.asJsonArray) {
                val so = s.asObjectOrNull() ?: return null
                val field = so.string("field") ?: return null
                if (!ExprParser.isPath(field)) return null
                val dir = so.string("dir") ?: "asc"
                if (dir != "asc" && dir != "desc") return null
                sort.add(SortKey(field, dir == "desc"))
            }
        }
        val groupBy = obj.string("groupBy")
        if (groupBy != null && !ExprParser.isPath(groupBy)) return null
        var aggregate: Aggregate? = null
        obj.get("aggregate")?.let { el ->
            val ao = el.asObjectOrNull() ?: return null
            val fn = ao.string("fn") ?: return null
            if (fn !in FeatureGrammar.AGGREGATE_FNS) return null
            val field = ao.string("field")
            if (field != null && !ExprParser.isPath(field)) return null
            if (fn != "count" && field == null) return null
            aggregate = Aggregate(fn, field)
        }
        val limit = obj.longOrNull("limit")
        if (limit != null && limit !in 1..FeatureGrammar.MAX_LIST_PAGE) return null
        val offset = obj.longOrNull("offset") ?: 0L
        if (offset !in 0..100000) return null
        val join = obj.string("join")
        if (join != null && join !in (FeatureGrammar.SOURCE_JOINS[source] ?: emptySet())) {
            return null
        }
        val root = obj.string("root")
        if (source == "files" || source == "screenshots") {
            if (root == null || !isValidRoot(root)) return null
        } else if (root != null) {
            return null
        }
        return Query(
            source = source,
            filter = filter,
            filterMode = filterMode,
            sort = sort,
            groupBy = groupBy,
            aggregate = aggregate,
            limit = limit?.toInt(),
            offset = offset.toInt(),
            join = join,
            includeDeleted = obj.boolOrNull("includeDeleted") ?: false,
            root = root
        )
    }

    private fun isValidRoot(root: String): Boolean {
        if (root == "downloads") return true
        val parts = root.split(":", limit = 2)
        if (parts.size != 2) return false
        if (parts[0] != "deployment" && parts[0] != "agent") return false
        return FeatureGrammar.GENERAL_ID.matches(parts[1])
    }

    // ---- values and bindings ----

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

    /** keyValue values keep generation 1 semantics first (a plain
     * string, a status binding, a field reference) and fall back
     * to a generation 2 value. */
    private fun parseKeyValue(el: JsonElement?, ctx: Ctx): ValueSource? {
        if (el == null) return null
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            return ValueSource.Static(el.asString)
        }
        val obj = el.asObjectOrNull() ?: return null
        if (obj.has("binding")) {
            val b = parseBinding(obj.get("binding"))
            if (b != null) return ValueSource.Bound(b, bindingAvailable(b))
        }
        if (obj.has("field")) {
            val fid = obj.string("field")
            if (fid != null && fid in ctx.fields) return ValueSource.FieldRef(fid)
        }
        val v = parseValue(el, ctx, asTemplate = false) ?: return null
        return ValueSource.Gen2(v)
    }

    /** Parse a generation 2 value. Plain strings become templates
     * in display contexts and literals in data contexts. Returns
     * null on any malformation; callers skip or reject. */
    private fun parseValue(el: JsonElement, ctx: Ctx, asTemplate: Boolean): Gen2Value? {
        if (el.isJsonNull) return null
        if (el.isJsonPrimitive) {
            val p = el.asJsonPrimitive
            return when {
                p.isString -> if (asTemplate) {
                    Gen2Value.Template(p.asString)
                } else {
                    Gen2Value.Lit(p.asString)
                }
                p.isNumber -> Gen2Value.Num(p.asDouble)
                p.isBoolean -> Gen2Value.Bool(p.asBoolean)
                else -> null
            }
        }
        val obj = el.asObjectOrNull() ?: return null
        return when {
            obj.has("field") -> {
                val fid = obj.string("field") ?: return null
                if (!ctx.lenientFields && fid !in ctx.fields) return null
                if (!FeatureGrammar.SLUG.matches(fid)) return null
                Gen2Value.FieldRef(fid)
            }
            obj.has("item") -> {
                val path = obj.string("item") ?: return null
                if (!ExprParser.isPath(path)) return null
                Gen2Value.ItemRef(path)
            }
            obj.has("param") -> {
                // Grammar generation 4 screen params. (Inside a
                // component body this object is the component's
                // own substitution marker and never reaches here:
                // expansion replaces it before parsing.)
                if (!gen4) return null
                val name = obj.string("param") ?: return null
                if (!FeatureGrammar.SLUG.matches(name)) return null
                Gen2Value.ParamRef(name)
            }
            obj.has("binding") -> {
                val bo = obj.get("binding")?.asObjectOrNull() ?: return null
                val source = bo.string("source") ?: return null
                if (source !in FeatureGrammar.DATA_SOURCES) return null
                val id = bo.string("id") ?: return null
                if (!FeatureGrammar.GENERAL_ID.matches(id)) return null
                val field = bo.string("field") ?: return null
                if (!ExprParser.isPath(field)) return null
                Gen2Value.BindingRef(source, id, field)
            }
            obj.has("query") -> {
                val qo = obj.get("query")?.asObjectOrNull() ?: return null
                val q = parseQuery(qo, ctx) ?: return null
                Gen2Value.QueryScalar(q)
            }
            obj.has("expr") -> {
                val expr = ExprParser.parse(obj.get("expr")) ?: return null
                Gen2Value.ExprVal(expr)
            }
            obj.has("lit") -> {
                val s = obj.string("lit") ?: return null
                Gen2Value.Lit(s)
            }
            obj.has("template") -> {
                val s = obj.string("template") ?: return null
                Gen2Value.Template(s)
            }
            else -> null
        }
    }

    // ---- actions ----

    private fun parseActionWithModifiers(
        el: JsonElement,
        ctx: Ctx
    ): Pair<FeatureAction, ActionModifiers> {
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("${ctx.ownerRef} action is not an object")
        val mods = parseModifiers(obj, ctx)
        val action = parseAction(obj, ctx)
        return action to mods
    }

    private fun parseModifiers(obj: JsonObject, ctx: Ctx): ActionModifiers {
        var confirmTitle: String? = null
        var confirmText: String? = null
        obj.get("confirm")?.let { el ->
            val co = el.asObjectOrNull()
                ?: throw Gen2Reject("${ctx.ownerRef} confirm modifier is not an object")
            confirmTitle = co.string("title")
            confirmText = co.string("text")
        }
        var authDevice = false
        obj.string("auth")?.let { auth ->
            if (auth != "device") {
                throw Gen2Reject("${ctx.ownerRef} has unknown auth modifier: $auth")
            }
            authDevice = true
        }
        var whenExpr: Expr? = null
        obj.get("when")?.let { el ->
            whenExpr = ExprParser.parse(el)
                ?: throw Gen2Reject("${ctx.ownerRef} has a malformed when expression")
        }
        return ActionModifiers(
            confirmTitle = confirmTitle,
            confirmText = confirmText,
            authDevice = authDevice,
            queueWhenOnline = obj.boolOrNull("queueWhenOnline") ?: false,
            whenExpr = whenExpr
        )
    }

    private fun parseAction(el: JsonElement, ctx: Ctx): FeatureAction {
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("${ctx.ownerRef} action is not an object")
        return parseAction(obj, ctx)
    }

    private fun parseAction(obj: JsonObject, ctx: Ctx): FeatureAction {
        val type = obj.string("type")
            ?: throw Gen2Reject("${ctx.ownerRef} action has no type")
        val known = FeatureGrammar.ACTION_TYPES + FeatureGrammar.GEN2_ACTION_TYPES +
            if (gen4) FeatureGrammar.GEN4_ACTION_TYPES else emptySet()
        if (type !in known) {
            throw Gen2Reject("${ctx.ownerRef} has unknown action type: $type")
        }
        return when (type) {
            "capability.invoke" -> {
                val capId = obj.string("capability")
                    ?: throw Gen2Reject("${ctx.ownerRef} capability.invoke has no capability")
                val schema = capabilities.schemaFor(capId)
                    ?: throw Gen2Reject("${ctx.ownerRef} names unknown capability: $capId")
                FeatureAction.CapabilityInvoke(
                    capId, parseParams(obj, ctx, schema)
                )
            }
            "deployment.start", "deployment.stop", "deployment.restart",
            "deployment.snapshot", "deployment.delete" -> {
                val idEl = obj.get("deploymentId")
                    ?: throw Gen2Reject("${ctx.ownerRef} $type has no deploymentId")
                val idRef = parseIdRef(idEl, ctx)
                if (type == "deployment.delete") {
                    val window = obj.longOrNull("windowDays") ?: 7L
                    if (window !in 1..30) {
                        throw Gen2Reject(
                            "${ctx.ownerRef} deployment.delete windowDays out of range"
                        )
                    }
                    DeploymentRefAction(type, idRef, window.toInt())
                } else if (idRef is IdRef.Fixed) {
                    FeatureAction.Deployment(type, idRef.id)
                } else {
                    DeploymentRefAction(type, idRef)
                }
            }
            "deployment.createFromTemplate" -> {
                // Grammar generation 4: the template may be named
                // by a screen param, {"template": {"param": "x"}},
                // so one template-detail screen serves the whole
                // catalogue. Older formats keep the literal slug.
                val paramForm = if (gen4) {
                    obj.get("template")?.asObjectOrNull()?.string("param")
                } else {
                    null
                }
                if (paramForm != null) {
                    if (!FeatureGrammar.SLUG.matches(paramForm)) {
                        throw Gen2Reject(
                            "${ctx.ownerRef} createFromTemplate template param is not a slug"
                        )
                    }
                    DeploymentCreate("", parseOpenParams(obj, ctx), paramForm)
                } else {
                    val template = obj.string("template")
                        ?: throw Gen2Reject("${ctx.ownerRef} createFromTemplate has no template")
                    if (!FeatureGrammar.SLUG.matches(template)) {
                        throw Gen2Reject("${ctx.ownerRef} createFromTemplate template is not a slug")
                    }
                    DeploymentCreate(template, parseOpenParams(obj, ctx))
                }
            }
            "deployment.createFromGit" -> {
                DeploymentCreateFull("git", parseOpenParams(obj, ctx))
            }
            "deployment.createFromBundle" -> {
                DeploymentCreateFull("bundle", parseOpenParams(obj, ctx))
            }
            "nav.diagnostics" -> NavDiagnostics
            "nav.console" -> FeatureAction.NavConsole
            "nav.deployment" -> {
                val idEl = obj.get("deploymentId")
                    ?: throw Gen2Reject("${ctx.ownerRef} nav.deployment has no deploymentId")
                val idRef = parseIdRef(idEl, ctx)
                if (idRef is IdRef.Fixed) {
                    FeatureAction.NavDeployment(idRef.id)
                } else {
                    NavDeploymentRef(idRef)
                }
            }
            "nav.screen" -> {
                val screen = obj.string("screen")
                    ?: throw Gen2Reject("${ctx.ownerRef} nav.screen has no screen")
                if (!FeatureGrammar.SLUG.matches(screen)) {
                    throw Gen2Reject("${ctx.ownerRef} nav.screen screen is not a slug")
                }
                // Grammar generation 4: the params the target
                // screen is opened with.
                val params = mutableMapOf<String, Gen2Value>()
                if (gen4) {
                    obj.get("params")?.let { el ->
                        val po = el.asObjectOrNull()
                            ?: throw Gen2Reject("${ctx.ownerRef} nav.screen params is not an object")
                        if (po.size() > 8) {
                            throw Gen2Reject("${ctx.ownerRef} nav.screen has too many params")
                        }
                        for ((name, v) in po.entrySet()) {
                            if (!FeatureGrammar.SLUG.matches(name)) {
                                throw Gen2Reject(
                                    "${ctx.ownerRef} nav.screen param name is not a slug: $name"
                                )
                            }
                            params[name] = parseValue(v, ctx, asTemplate = false)
                                ?: throw Gen2Reject(
                                    "${ctx.ownerRef} nav.screen param $name has a bad value"
                                )
                        }
                    }
                }
                NavScreen(screen, params)
            }
            "nav.tab" -> {
                val destRaw = obj.string("dest")
                    ?: throw Gen2Reject("${ctx.ownerRef} nav.tab has no dest")
                val dest = ShellSpec.parseDest(destRaw)
                    ?: throw Gen2Reject("${ctx.ownerRef} nav.tab dest is malformed: $destRaw")
                if (gen4 && dest is TabDest.Native) {
                    throw Gen2Reject(
                        "${ctx.ownerRef} nav.tab names a native destination, " +
                            "removed at specFormat 5"
                    )
                }
                NavTabAction(dest)
            }
            "nav.back" -> NavBack
            "nav.link" -> {
                val link = obj.string("link")
                    ?: throw Gen2Reject("${ctx.ownerRef} nav.link has no link")
                if (!FeatureGrammar.SLUG.matches(link)) {
                    throw Gen2Reject("${ctx.ownerRef} nav.link link is not a slug")
                }
                NavLink(link)
            }
            "url.open" -> {
                val url = obj.string("url")
                    ?: throw Gen2Reject("${ctx.ownerRef} url.open has no url")
                val problem = UrlTemplate.validate(url)
                if (problem != null) {
                    throw Gen2Reject("${ctx.ownerRef} url.open: $problem")
                }
                for (ph in UrlTemplate.placeholders(url)) {
                    val ok = ph in ctx.fields || ctx.lenientFields ||
                        (ph.startsWith("item.") &&
                            ExprParser.isPath(ph.removePrefix("item.")))
                    if (!ok) {
                        throw Gen2Reject(
                            "${ctx.ownerRef} url.open references undeclared field: $ph"
                        )
                    }
                }
                FeatureAction.UrlOpen(url)
            }
            "clipboard.copy" -> ClipboardCopy(
                obj.get("value")?.let { parseValue(it, ctx, asTemplate = false) }
                    ?: throw Gen2Reject("${ctx.ownerRef} clipboard.copy has no value")
            )
            "share.text" -> ShareText(
                obj.get("value")?.let { parseValue(it, ctx, asTemplate = false) }
                    ?: throw Gen2Reject("${ctx.ownerRef} share.text has no value")
            )
            "toast.show" -> {
                val v = obj.get("value")?.let { parseValue(it, ctx, asTemplate = true) }
                    ?: obj.string("text")?.let { Gen2Value.Template(it) }
                    ?: throw Gen2Reject("${ctx.ownerRef} toast.show has no text")
                ToastShow(v)
            }
            "screen.refresh" -> ScreenRefresh
            "form.submit" -> {
                val form = obj.string("form")
                    ?: throw Gen2Reject("${ctx.ownerRef} form.submit has no form")
                if (!FeatureGrammar.SLUG.matches(form)) {
                    throw Gen2Reject("${ctx.ownerRef} form.submit form is not a slug")
                }
                val innerEl = obj.get("action")
                    ?: throw Gen2Reject("${ctx.ownerRef} form.submit has no action")
                val (inner, innerMods) = parseActionWithModifiers(innerEl, ctx)
                if (inner is FormSubmit) {
                    throw Gen2Reject("${ctx.ownerRef} form.submit cannot nest")
                }
                FormSubmit(form, inner, innerMods)
            }
            "action.chain" -> {
                val arr = obj.get("steps")
                if (arr == null || !arr.isJsonArray) {
                    throw Gen2Reject("${ctx.ownerRef} action.chain has no steps")
                }
                if (arr.asJsonArray.size() !in 1..FeatureGrammar.MAX_CHAIN_STEPS) {
                    throw Gen2Reject("${ctx.ownerRef} action.chain step count out of range")
                }
                val steps = arr.asJsonArray.map { stepEl ->
                    val (a, m) = parseActionWithModifiers(stepEl, ctx)
                    if (a is ActionChain) {
                        throw Gen2Reject("${ctx.ownerRef} action.chain cannot nest")
                    }
                    ActionChain.Step(a, m)
                }
                ActionChain(steps)
            }
            "dialog.open" -> {
                val dialog = obj.string("dialog")
                    ?: throw Gen2Reject("${ctx.ownerRef} dialog.open has no dialog")
                if (!FeatureGrammar.SLUG.matches(dialog)) {
                    throw Gen2Reject("${ctx.ownerRef} dialog.open dialog is not a slug")
                }
                DialogOpen(dialog)
            }
            "dialog.close" -> DialogClose
            "menu.open" -> {
                val menu = obj.string("menu")
                    ?: throw Gen2Reject("${ctx.ownerRef} menu.open has no menu")
                if (!FeatureGrammar.SLUG.matches(menu)) {
                    throw Gen2Reject("${ctx.ownerRef} menu.open menu is not a slug")
                }
                MenuOpen(menu)
            }
            "monitor.arm", "monitor.disarm" -> {
                val monitor = obj.string("monitor")
                    ?: throw Gen2Reject("${ctx.ownerRef} $type has no monitor")
                if (!FeatureGrammar.SLUG.matches(monitor)) {
                    throw Gen2Reject("${ctx.ownerRef} $type monitor is not a slug")
                }
                MonitorToggle(monitor, arm = type == "monitor.arm")
            }
            "list.moveUp", "list.moveDown" -> {
                val key = ctx.listKey
                    ?: throw Gen2Reject(
                        "${ctx.ownerRef} $type is only valid inside a list"
                    )
                ListMove(key, IdRef.FromItem("id"), if (type == "list.moveUp") -1 else 1)
            }
            else -> throw Gen2Reject("${ctx.ownerRef} has unknown action type: $type")
        }
    }

    private fun parseIdRef(el: JsonElement, ctx: Ctx): IdRef {
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            val id = el.asString
            if (!FeatureGrammar.GENERAL_ID.matches(id)) {
                throw Gen2Reject("${ctx.ownerRef} has malformed deploymentId")
            }
            return IdRef.Fixed(id)
        }
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("${ctx.ownerRef} has a bad deploymentId")
        if (obj.has("field")) {
            val fid = obj.string("field")
                ?: throw Gen2Reject("${ctx.ownerRef} has a bad field id ref")
            if (!ctx.lenientFields && fid !in ctx.fields) {
                throw Gen2Reject("${ctx.ownerRef} id ref names undeclared field: $fid")
            }
            return IdRef.FromField(fid)
        }
        if (obj.has("item")) {
            val path = obj.string("item")
                ?: throw Gen2Reject("${ctx.ownerRef} has a bad item id ref")
            if (!ExprParser.isPath(path)) {
                throw Gen2Reject("${ctx.ownerRef} item id ref is not a path: $path")
            }
            return IdRef.FromItem(path)
        }
        throw Gen2Reject("${ctx.ownerRef} has a bad deploymentId")
    }

    private fun parseParams(
        actionObj: JsonObject,
        ctx: Ctx,
        schema: CapabilitySchema
    ): Map<String, ParamValue> {
        val out = mutableMapOf<String, ParamValue>()
        val paramsEl = actionObj.get("params")
        if (paramsEl != null) {
            val paramsObj = paramsEl.asObjectOrNull()
                ?: throw Gen2Reject("${ctx.ownerRef} params is not an object")
            for ((name, v) in paramsObj.entrySet()) {
                val ps = schema.params[name]
                    ?: throw Gen2Reject("${ctx.ownerRef} has unknown param: $name")
                out[name] = parseParamValue(v, ctx, name, ps)
            }
        }
        for ((name, ps) in schema.params) {
            if (ps.required && name !in out) {
                throw Gen2Reject("${ctx.ownerRef} is missing required param: $name")
            }
        }
        return out
    }

    /** Params with no capability schema (the deployment.create
     * family): any identifier-named param, values literal, field,
     * item or (generation 4) param. Generation 4 widened the name
     * rule from slugs to identifiers because the contract's own
     * create params are camelCase (gitUrl, autoRestart,
     * batteryGuard); the bound itself (a plain identifier, at
     * most 64 chars) is unchanged in spirit. */
    private fun parseOpenParams(
        actionObj: JsonObject,
        ctx: Ctx
    ): Map<String, ParamValue> {
        val out = mutableMapOf<String, ParamValue>()
        val paramsEl = actionObj.get("params") ?: return out
        val paramsObj = paramsEl.asObjectOrNull()
            ?: throw Gen2Reject("${ctx.ownerRef} params is not an object")
        for ((name, v) in paramsObj.entrySet()) {
            if (!PARAM_NAME.matches(name)) {
                throw Gen2Reject("${ctx.ownerRef} has a malformed param name: $name")
            }
            out[name] = parseParamValue(v, ctx, name, ParamSchema(kind = "text"))
        }
        return out
    }

    private fun parseParamValue(
        v: JsonElement,
        ctx: Ctx,
        name: String,
        ps: ParamSchema
    ): ParamValue {
        if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
            val lit = v.asString
            if (!literalOk(lit, ps)) {
                throw Gen2Reject("${ctx.ownerRef} param $name fails schema")
            }
            return ParamValue.Literal(lit)
        }
        val obj = v.asObjectOrNull()
            ?: throw Gen2Reject("${ctx.ownerRef} param $name has an invalid value")
        if (obj.has("field")) {
            val fid = obj.string("field")
                ?: throw Gen2Reject("${ctx.ownerRef} param $name has a bad field ref")
            if (ctx.lenientFields) return ParamValue.FromField(fid)
            val field = ctx.fields[fid]
                ?: throw Gen2Reject(
                    "${ctx.ownerRef} param $name binds undeclared field $fid"
                )
            if (field.kind != ps.kind && ps.kind != "text") {
                throw Gen2Reject(
                    "${ctx.ownerRef} param $name needs a ${ps.kind} field, got ${field.kind}"
                )
            }
            return ParamValue.FromField(fid)
        }
        if (obj.has("item")) {
            val path = obj.string("item")
                ?: throw Gen2Reject("${ctx.ownerRef} param $name has a bad item ref")
            if (!ExprParser.isPath(path)) {
                throw Gen2Reject("${ctx.ownerRef} param $name item ref is not a path")
            }
            return ParamValue.FromItem(path)
        }
        if (gen4 && obj.has("param")) {
            val pname = obj.string("param")
                ?: throw Gen2Reject("${ctx.ownerRef} param $name has a bad param ref")
            if (!FeatureGrammar.SLUG.matches(pname)) {
                throw Gen2Reject("${ctx.ownerRef} param $name param ref is not a slug")
            }
            return ParamValue.FromParam(pname)
        }
        throw Gen2Reject("${ctx.ownerRef} param $name has an invalid value")
    }

    private fun literalOk(lit: String, ps: ParamSchema): Boolean = when (ps.kind) {
        "slug" -> FeatureGrammar.SLUG.matches(lit)
        else -> lit.length <= 512
    }

    // ---- menus ----

    private fun parseMenuItems(arr: JsonArray, ctx: Ctx): List<MenuItemDef> {
        if (arr.size() > 16) {
            throw Gen2Reject("${ctx.ownerRef} menu has too many items")
        }
        return arr.map { el ->
            val obj = el.asObjectOrNull()
                ?: throw Gen2Reject("${ctx.ownerRef} menu item is not an object")
            val label = obj.string("label")
                ?: throw Gen2Reject("${ctx.ownerRef} menu item has no label")
            var icon = obj.string("icon")
            if (icon != null && icon !in iconNames) icon = defaultIcon
            val actionEl = obj.get("action")
                ?: throw Gen2Reject("${ctx.ownerRef} menu item has no action")
            val (action, mods) = parseActionWithModifiers(actionEl, ctx)
            MenuItemDef(
                label = label,
                icon = icon,
                action = action,
                modifiers = mods,
                destructive = obj.boolOrNull("destructive") ?: false
            )
        }
    }

    // ---- top-level generation 2 sections ----

    fun parseTopLevel(
        body: JsonObject,
        notes: MutableList<String>,
        components: Map<String, JsonArray>
    ): ValidatedGen2 {
        // Component definitions: bodies were already expanded into
        // their use sites and validated there, in context. The
        // model keeps the declared params for the record.
        val componentDefs = mutableMapOf<String, ComponentDef>()
        body.get("components")?.let { el ->
            if (el.isJsonArray) for (entry in el.asJsonArray) {
                val obj = entry.asObjectOrNull() ?: continue
                val id = obj.string("id") ?: continue
                if (!FeatureGrammar.SLUG.matches(id) || id !in components) continue
                val params = mutableListOf<String>()
                obj.get("params")?.let { p ->
                    if (p.isJsonArray) for (x in p.asJsonArray) {
                        x.asStringOrNull()?.let { params.add(it) }
                    }
                }
                componentDefs[id] = ComponentDef(id, params, emptyList())
            }
        }

        val dialogs = mutableMapOf<String, DialogDef>()
        body.get("dialogs")?.let { el ->
            if (!el.isJsonArray) {
                notes.add("dialogs: not an array, ignored")
            } else for (entry in el.asJsonArray) {
                val obj = entry.asObjectOrNull() ?: continue
                val id = obj.string("id") ?: continue
                try {
                    val def = parseDialog(obj, components, notes)
                    if (id in dialogs) {
                        notes.add("dialogs: duplicate id $id, dropped")
                    } else {
                        dialogs[id] = def
                    }
                } catch (t: Gen2Reject) {
                    notes.add("dialogs: dialog $id dropped: ${t.message}")
                }
            }
        }

        val menus = mutableMapOf<String, MenuDef>()
        body.get("menus")?.let { el ->
            if (!el.isJsonArray) {
                notes.add("menus: not an array, ignored")
            } else for (entry in el.asJsonArray) {
                val obj = entry.asObjectOrNull() ?: continue
                val id = obj.string("id") ?: continue
                if (!FeatureGrammar.SLUG.matches(id)) {
                    notes.add("menus: entry id is not a slug, dropped")
                    continue
                }
                val itemsEl = obj.get("items")
                if (itemsEl == null || !itemsEl.isJsonArray) {
                    notes.add("menus: menu $id has no items, dropped")
                    continue
                }
                try {
                    val ctx = Ctx(
                        "menu $id", emptyMap(), notes, components,
                        lenientFields = true
                    )
                    val items = parseMenuItems(itemsEl.asJsonArray, ctx)
                    if (id in menus) {
                        notes.add("menus: duplicate id $id, dropped")
                    } else {
                        menus[id] = MenuDef(id, items)
                    }
                } catch (t: Gen2Reject) {
                    notes.add("menus: menu $id dropped: ${t.message}")
                }
            }
        }

        val monitors = mutableListOf<MonitorDef>()
        body.get("monitors")?.let { el ->
            if (!el.isJsonArray) {
                notes.add("monitors: not an array, ignored")
            } else {
                if (el.asJsonArray.size() > FeatureGrammar.MAX_MONITORS) {
                    notes.add("monitors: too many, only the first " +
                        "${FeatureGrammar.MAX_MONITORS} kept")
                }
                val seen = mutableSetOf<String>()
                for (entry in el.asJsonArray.take(FeatureGrammar.MAX_MONITORS)) {
                    val obj = entry.asObjectOrNull() ?: continue
                    val id = obj.string("id") ?: continue
                    try {
                        val def = parseMonitor(obj)
                        if (!seen.add(id)) {
                            notes.add("monitors: duplicate id $id, dropped")
                        } else {
                            monitors.add(def)
                        }
                    } catch (t: Gen2Reject) {
                        notes.add("monitors: monitor $id dropped: ${t.message}")
                    }
                }
            }
        }

        var deployMenu: DeployMenu? = null
        val deployMenuEl = body.get("shell")?.asObjectOrNull()?.get("deployMenu")
            ?: body.get("deployMenu")
        if (deployMenuEl != null) {
            deployMenu = try {
                parseDeployMenu(deployMenuEl)
            } catch (t: Gen2Reject) {
                notes.add("deployMenu dropped: ${t.message}")
                null
            }
        }

        val imageHosts = mutableListOf<String>()
        body.get("imageHosts")?.let { el ->
            if (el.isJsonArray) for (h in el.asJsonArray) {
                val host = h.asStringOrNull()
                if (host != null &&
                    host.matches(Regex("^[a-z0-9][a-z0-9.-]*[a-z0-9]$")) &&
                    imageHosts.size < 16
                ) {
                    imageHosts.add(host)
                } else {
                    notes.add("imageHosts: entry dropped")
                }
            }
        }

        return ValidatedGen2(
            components = componentDefs,
            dialogs = dialogs,
            menus = menus,
            monitors = monitors,
            deployMenu = deployMenu,
            imageHosts = imageHosts
        )
    }

    private fun parseDialog(
        obj: JsonObject,
        components: Map<String, JsonArray>,
        notes: MutableList<String>
    ): DialogDef {
        val id = obj.string("id") ?: throw Gen2Reject("dialog has no id")
        if (!FeatureGrammar.SLUG.matches(id)) {
            throw Gen2Reject("dialog id is not a slug: $id")
        }
        val title = obj.string("title")?.takeIf { it.isNotEmpty() }
            ?: throw Gen2Reject("dialog $id has no title")
        val style = obj.string("style") ?: "dialog"
        if (style !in setOf("dialog", "sheet", "fullscreen")) {
            throw Gen2Reject("dialog $id has a bad style: $style")
        }
        val nodesEl = obj.get("nodes")
        if (nodesEl == null || !nodesEl.isJsonArray) {
            throw Gen2Reject("dialog $id has no nodes array")
        }
        val expanded = expand(nodesEl.asJsonArray, components, emptyList(), id)
        val fields = collectFields(expanded, id)
        val ctx = Ctx(id, fields, notes, components)
        val nodes = parseNodes(expanded, ctx, "n")
        return DialogDef(id, title, style, nodes)
    }

    private fun parseMonitor(obj: JsonObject): MonitorDef {
        val id = obj.string("id") ?: throw Gen2Reject("monitor has no id")
        if (!FeatureGrammar.SLUG.matches(id)) {
            throw Gen2Reject("monitor id is not a slug: $id")
        }
        val source = obj.string("source")
            ?: throw Gen2Reject("monitor $id has no source")
        if (source !in FeatureGrammar.DATA_SOURCES) {
            throw Gen2Reject("monitor $id names unknown source: $source")
        }
        val ctx = Ctx("monitor $id", emptyMap(), mutableListOf(), emptyMap())
        val filter = mutableListOf<FilterCond>()
        obj.get("filter")?.let { el ->
            if (!el.isJsonArray) throw Gen2Reject("monitor $id filter is not an array")
            for (c in el.asJsonArray) {
                val co = c.asObjectOrNull()
                    ?: throw Gen2Reject("monitor $id filter entry is not an object")
                val field = co.string("field")
                    ?: throw Gen2Reject("monitor $id filter entry has no field")
                if (!ExprParser.isPath(field)) {
                    throw Gen2Reject("monitor $id filter field is not a path")
                }
                val op = co.string("op")
                    ?: throw Gen2Reject("monitor $id filter entry has no op")
                if (op !in FeatureGrammar.FILTER_OPS) {
                    throw Gen2Reject("monitor $id filter op is unknown: $op")
                }
                val value = co.get("value")?.let {
                    parseValue(it, ctx, asTemplate = false)
                }
                if (co.has("value") && value == null) {
                    throw Gen2Reject("monitor $id filter value is malformed")
                }
                filter.add(FilterCond(field, op, value))
            }
        }
        val field = obj.string("field")
            ?: throw Gen2Reject("monitor $id has no field")
        if (!ExprParser.isPath(field)) {
            throw Gen2Reject("monitor $id field is not a path")
        }
        val op = obj.string("op") ?: throw Gen2Reject("monitor $id has no op")
        if (op !in setOf("eq", "ne", "gt", "gte", "lt", "lte")) {
            throw Gen2Reject("monitor $id op is not a comparison: $op")
        }
        val value = obj.get("value")?.let { parseValue(it, ctx, asTemplate = false) }
        if (obj.has("value") && value == null) {
            throw Gen2Reject("monitor $id value is malformed")
        }
        if (value != null && value !is Gen2Value.Lit &&
            value !is Gen2Value.Num && value !is Gen2Value.Bool
        ) {
            throw Gen2Reject("monitor $id value must be a literal")
        }
        val banner = obj.string("banner")?.takeIf { it.isNotEmpty() }
            ?: throw Gen2Reject("monitor $id has no banner text")
        val screen = obj.string("screen")
        if (screen != null && !FeatureGrammar.SLUG.matches(screen)) {
            throw Gen2Reject("monitor $id screen is not a slug")
        }
        return MonitorDef(
            id = id,
            source = source,
            filter = filter,
            field = field,
            op = op,
            value = value,
            banner = banner,
            notify = obj.boolOrNull("notify") ?: false,
            screenId = screen
        )
    }

    private fun parseDeployMenu(el: JsonElement): DeployMenu {
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("deployMenu is not an object")
        val itemsEl = obj.get("items")
        if (itemsEl == null || !itemsEl.isJsonArray) {
            throw Gen2Reject("deployMenu has no items")
        }
        val items = mutableListOf<String>()
        for (entry in itemsEl.asJsonArray) {
            val name = entry.asStringOrNull()
                ?: throw Gen2Reject("deployMenu item is not a string")
            if (name !in FeatureGrammar.DEPLOY_MENU_ITEMS) {
                throw Gen2Reject("deployMenu names an unknown item: $name")
            }
            if (name !in items) items.add(name)
        }
        if (items.isEmpty()) throw Gen2Reject("deployMenu has no usable items")
        return DeployMenu(items, obj.boolOrNull("dragReorder") ?: false)
    }

    // ---- grammar generation 3 (specFormat 4) ----

    /**
     * The document's spec icons (top-level "icons"). Each entry
     * is checked on its own: a malformed name, a collision with a
     * built-in icon name (compared with case ignored, so a spec
     * can never shadow a built-in by spelling), a viewBox other
     * than 24, a path over the character bound, an icon over the
     * total bound, or any character outside the path-data set
     * drops that entry with a note. At most
     * [FeatureGrammar.MAX_SPEC_ICONS] icons survive; later entries
     * drop. The validator calls this before anything else in a
     * format 4 document and builds the effective icon set (built
     * in plus surviving spec icons) from the result, so a dropped
     * icon behaves exactly like an unknown icon everywhere else.
     *
     * This parser must be constructed with the built-in icon set
     * for the collision check to mean anything; the validator
     * does that.
     */
    fun parseSpecIcons(
        body: JsonObject,
        notes: MutableList<String>
    ): Map<String, SpecIcon> {
        val el = body.get("icons") ?: return emptyMap()
        val obj = el.asObjectOrNull()
        if (obj == null) {
            notes.add("icons: section is not an object, ignored")
            return emptyMap()
        }
        val builtinsLower = iconNames.map { it.lowercase() }.toSet()
        val out = LinkedHashMap<String, SpecIcon>()
        for ((name, entry) in obj.entrySet()) {
            fun drop(reason: String) {
                notes.add("icons: icon $name dropped: $reason")
            }
            if (out.size >= FeatureGrammar.MAX_SPEC_ICONS) {
                drop("over the spec icon cap")
                continue
            }
            if (!FeatureGrammar.SPEC_ICON_NAME.matches(name)) {
                drop("name is not a spec icon name")
                continue
            }
            if (name.lowercase() in builtinsLower) {
                drop("name collides with a built-in icon")
                continue
            }
            val io = entry.asObjectOrNull()
            if (io == null) {
                drop("entry is not an object")
                continue
            }
            val viewBox = io.longOrNull("viewBox")
                ?: FeatureGrammar.SPEC_ICON_VIEWBOX.toLong()
            if (viewBox != FeatureGrammar.SPEC_ICON_VIEWBOX.toLong()) {
                drop("viewBox is not 24")
                continue
            }
            val pathsEl = io.get("paths")
            if (pathsEl == null || !pathsEl.isJsonArray) {
                drop("has no paths array")
                continue
            }
            val rawPaths = pathsEl.asJsonArray
            if (rawPaths.size() == 0 || rawPaths.size() > FeatureGrammar.MAX_ICON_PATHS) {
                drop("path count out of range")
                continue
            }
            val paths = mutableListOf<String>()
            var total = 0
            var bad: String? = null
            for (p in rawPaths) {
                val s = p.asStringOrNull()
                if (s == null) {
                    bad = "a path is not a string"
                    break
                }
                if (s.length > FeatureGrammar.MAX_ICON_PATH_CHARS) {
                    bad = "a path exceeds the character bound"
                    break
                }
                if (!FeatureGrammar.isSpecIconPathData(s)) {
                    bad = "a path holds characters outside the path data set"
                    break
                }
                total += s.length
                paths.add(s)
            }
            if (bad != null) {
                drop(bad)
                continue
            }
            if (total > FeatureGrammar.MAX_ICON_TOTAL_CHARS) {
                drop("paths exceed the total character bound")
                continue
            }
            out[name] = SpecIcon(name, viewBox.toInt(), paths)
        }
        return out
    }

    /** A shell-level context: drawer entries and the shell fab
     * resolve their field references against whichever screen is
     * showing, so field existence is checked at prepare time,
     * exactly like top-level menus. */
    private fun shellCtx(notes: MutableList<String>, ref: String): Ctx =
        Ctx(ref, emptyMap(), notes, emptyMap(), lenientFields = true)

    /**
     * The shell drawer (shell.drawer). Returns null when the
     * shell carries no drawer. Throws [Gen2Reject] on any
     * problem: the validator drops the whole drawer with a note
     * and the shell survives, the same degradation deployMenu
     * gets. An entry or header icon that names neither a built-in
     * nor a spec icon rejects the drawer: generation 3 icon
     * positions never substitute silently.
     */
    fun parseDrawer(
        shellObj: JsonObject,
        notes: MutableList<String>
    ): DrawerDef? {
        val el = shellObj.get("drawer") ?: return null
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("drawer is not an object")
        val ctx = shellCtx(notes, "shell drawer")
        val header = obj.get("header")?.let { hel ->
            val ho = hel.asObjectOrNull()
                ?: throw Gen2Reject("drawer header is not an object")
            val icon = ho.string("icon")
            if (icon != null && icon !in iconNames) {
                throw Gen2Reject("drawer header names an unknown icon: $icon")
            }
            val titleEl = ho.get("title")
                ?: throw Gen2Reject("drawer header has no title")
            val title = parseValue(titleEl, ctx, asTemplate = true)
                ?: throw Gen2Reject("drawer header has a bad title")
            val subtitle = ho.get("subtitle")?.let {
                parseValue(it, ctx, asTemplate = true)
                    ?: throw Gen2Reject("drawer header has a bad subtitle")
            }
            DrawerHeader(icon, title, subtitle)
        }
        val itemsEl = obj.get("items")
            ?: throw Gen2Reject("drawer has no items")
        if (!itemsEl.isJsonArray) {
            throw Gen2Reject("drawer items is not an array")
        }
        val items = parseDrawerEntries(itemsEl.asJsonArray, ctx)
        val footer = obj.get("footer")?.let { fel ->
            if (!fel.isJsonArray) {
                throw Gen2Reject("drawer footer is not an array")
            }
            parseDrawerEntries(fel.asJsonArray, ctx)
        } ?: emptyList()
        if (items.isEmpty() && footer.isEmpty()) {
            throw Gen2Reject("drawer has no entries")
        }
        return DrawerDef(header, items, footer)
    }

    private fun parseDrawerEntries(
        arr: JsonArray,
        ctx: Ctx
    ): List<DrawerEntry> {
        if (arr.size() > FeatureGrammar.MAX_DRAWER_ITEMS) {
            throw Gen2Reject("drawer entry list exceeds the cap")
        }
        return arr.map { el ->
            val obj = el.asObjectOrNull()
                ?: throw Gen2Reject("drawer entry is not an object")
            val icon = obj.string("icon")
            if (icon != null && icon !in iconNames) {
                throw Gen2Reject("drawer entry names an unknown icon: $icon")
            }
            val label = obj.string("label")?.takeIf { it.isNotEmpty() }
                ?: throw Gen2Reject("drawer entry has no label")
            val actionEl = obj.get("action")
                ?: throw Gen2Reject("drawer entry has no action")
            val (action, mods) = parseActionWithModifiers(actionEl, ctx)
            val badge = obj.get("badge")?.let { parseBadge(it, ctx) }
            val hiddenWhen = obj.get("hiddenWhen")?.let {
                ExprParser.parse(it)
                    ?: throw Gen2Reject("drawer entry has a bad hiddenWhen")
            }
            DrawerEntry(icon, label, action, mods, badge, hiddenWhen)
        }
    }

    /** The shell-wide fab (shell.fab). Returns null when the
     * shell carries none. Throws [Gen2Reject] on any problem:
     * the validator drops the fab with a note and the shell
     * survives. */
    fun parseShellFab(
        shellObj: JsonObject,
        notes: MutableList<String>
    ): FabDef? {
        val el = shellObj.get("fab") ?: return null
        return parseFab(el, shellCtx(notes, "shell fab"))
    }

    /**
     * One floating action button definition. The icon must
     * resolve (built-in or spec icon); an unknown icon rejects,
     * as in every generation 3 icon position. The action parses
     * with the usual modifiers in the caller's context: a
     * screen's fields for a screen fab, the lenient shell context
     * for the shell fab.
     */
    private fun parseFab(el: JsonElement, ctx: Ctx): FabDef {
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("${ctx.ownerRef} fab is not an object")
        val icon = obj.string("icon")
            ?: throw Gen2Reject("${ctx.ownerRef} fab has no icon")
        if (icon !in iconNames) {
            throw Gen2Reject("${ctx.ownerRef} fab names an unknown icon: $icon")
        }
        val label = obj.string("label")
        if (label != null && label.isEmpty()) {
            throw Gen2Reject("${ctx.ownerRef} fab label is empty")
        }
        val actionEl = obj.get("action")
            ?: throw Gen2Reject("${ctx.ownerRef} fab has no action")
        val (action, mods) = parseActionWithModifiers(actionEl, ctx)
        val hiddenWhen = obj.get("hiddenWhen")?.let {
            ExprParser.parse(it)
                ?: throw Gen2Reject("${ctx.ownerRef} fab has a bad hiddenWhen")
        }
        val disabledWhen = obj.get("disabledWhen")?.let {
            ExprParser.parse(it)
                ?: throw Gen2Reject("${ctx.ownerRef} fab has a bad disabledWhen")
        }
        val tone = obj.string("tone") ?: "gold"
        if (tone !in FeatureGrammar.FAB_TONES) {
            throw Gen2Reject("${ctx.ownerRef} fab has a bad tone: $tone")
        }
        return FabDef(icon, label, action, mods, hiddenWhen, disabledWhen, tone)
    }

    /**
     * One badge definition, shared by shell tabs and drawer
     * entries: exactly one of {"dot": true}, {"count": n} or
     * {"bind": {...}}. The bind form takes a data source plus an
     * optional query body (filter, filterMode, sort and the rest
     * of the generation 2 query grammar) and always aggregates
     * with count; an aggregate naming anything else rejects.
     * Throws [Gen2Reject] on any problem; callers degrade the
     * badge away and keep the tab or entry.
     */
    fun parseTabBadge(el: JsonElement, notes: MutableList<String>): TabBadge =
        parseBadge(el, shellCtx(notes, "shell tab"))

    private fun parseBadge(el: JsonElement, ctx: Ctx): TabBadge {
        val obj = el.asObjectOrNull()
            ?: throw Gen2Reject("badge is not an object")
        val forms = listOf(
            obj.boolOrNull("dot") == true,
            obj.has("count"),
            obj.has("bind")
        ).count { it }
        if (forms != 1) {
            throw Gen2Reject("badge must carry exactly one of dot, count, bind")
        }
        val toneRaw = obj.string("tone")
        if (toneRaw != null && toneRaw !in FeatureGrammar.BADGE_TONES) {
            throw Gen2Reject("badge has a bad tone: $toneRaw")
        }
        val hideWhenZero = obj.boolOrNull("hideWhenZero") ?: true
        return when {
            obj.has("bind") -> {
                val bind = obj.get("bind")?.asObjectOrNull()
                    ?: throw Gen2Reject("badge bind is not an object")
                val source = bind.string("source")
                    ?: throw Gen2Reject("badge bind has no source")
                if (source !in FeatureGrammar.DATA_SOURCES) {
                    throw Gen2Reject("badge bind names unknown source: $source")
                }
                bind.get("aggregate")?.let { agg ->
                    val fn = agg.asObjectOrNull()?.string("fn")
                        ?: agg.asStringOrNull()
                    if (fn != "count") {
                        throw Gen2Reject("badge bind aggregate is not count")
                    }
                }
                // Rebuild the query in the gen2 shape: the bind's
                // own keys are the query keys, with the count
                // aggregate baked in.
                val queryObj = JsonObject()
                for ((k, v) in bind.entrySet()) {
                    if (k != "aggregate") queryObj.add(k, v.deepCopy())
                }
                val aggObj = JsonObject()
                aggObj.addProperty("fn", "count")
                queryObj.add("aggregate", aggObj)
                val query = parseQuery(queryObj, ctx)
                    ?: throw Gen2Reject("badge bind has a malformed query")
                TabBadge.Bound(query, hideWhenZero, toneRaw ?: "danger")
            }
            obj.has("count") -> {
                val n = obj.longOrNull("count")
                    ?: throw Gen2Reject("badge count is not an integer")
                if (n < 0 || n > Int.MAX_VALUE) {
                    throw Gen2Reject("badge count out of range")
                }
                TabBadge.Count(n.toInt(), hideWhenZero, toneRaw ?: "danger")
            }
            else -> TabBadge.Dot(toneRaw ?: "gold")
        }
    }

    // ---- small typed accessors (strict parser stores Long numbers) ----

    private fun JsonObject.longOrNull(key: String): Long? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asLong else null
    }

    private fun JsonObject.doubleOrNull(key: String): Double? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asDouble else null
    }

    private fun JsonObject.boolOrNull(key: String): Boolean? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) el.asBoolean else null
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
