package com.novainc.agt.features

/**
 * Pure drawing decisions the renderer shares with its tests:
 * status tones, search matching, chart ordering and tones, and
 * the vertical rhythm between sibling nodes. Nothing here knows
 * about Compose; the renderer maps tone names to colors and
 * node classes to kind names.
 *
 * The rhythm numbers mirror the approved Extension previews:
 * section titles sit 20dp below whatever came before and 8dp
 * above what follows, cards leave 12dp, buttons and list cards
 * leave 10dp, and a keyValue row carries its own 4dp vertical
 * padding so rows pitch tight with no extra gap.
 */
object RenderLogic {

    /** The tone a status word draws in. Running words are
     * emerald, stopped and crash words are danger, transitional
     * words are amber, and anything unrecognised stays dim. */
    fun statusToneOf(value: String): String {
        val v = value.lowercase().trim().replace('_', '-')
        return when {
            v.contains("crash") || v.contains("error") ||
                v.contains("fail") || v.contains("stop") ||
                v.contains("down") || v.contains("dead") -> "danger"
            v.contains("start") || v.contains("pending") ||
                v.contains("wait") || v.contains("warn") ||
                v.contains("restart") || v.contains("queued") -> "amber"
            v.contains("run") || v.contains("online") ||
                v.contains("connected") || v.contains("live") ||
                v == "ok" || v.contains("done") ||
                v.contains("success") || v.contains("healthy") -> "emerald"
            else -> "dim"
        }
    }

    /** Fields a search box looks at when a row carries any of
     * them. A search is a name search: ports, timestamps, ids,
     * slugs, owners and sizes never match when the row has a
     * name like field to search instead. */
    val SEARCH_FIELDS = listOf("name", "title", "label")

    fun searchMatches(row: Map<String, Any?>, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        val primary = SEARCH_FIELDS.filter { row[it] != null }
        val fields = if (primary.isNotEmpty()) primary else row.keys.toList()
        return fields.any { field ->
            ExprEval.asText(row[field]).contains(q, ignoreCase = true)
        }
    }

    /** Chart groups in the approved order: largest count first,
     * ties broken by label so the order never depends on which
     * row arrived first. */
    fun chartOrder(pairs: List<Pair<String, Double>>): List<Pair<String, Double>> =
        pairs.sortedWith(
            compareByDescending<Pair<String, Double>> { it.second }
                .thenBy { it.first.lowercase() }
        )

    /** Label tones that hold regardless of arrival order. The
     * approved jobs pie is done in gold and failed in emerald;
     * status words keep their status meaning. */
    private val CHART_LABEL_TONES = mapOf(
        "done" to "gold",
        "failed" to "emerald",
        "running" to "emerald",
        "online" to "emerald",
        "stopped" to "danger",
        "error" to "danger",
        "crash-looping" to "danger",
        "starting" to "amber",
        "pending" to "amber"
    )

    private val CHART_PALETTE =
        listOf("gold", "emerald", "amber", "goldSoft", "dim", "danger")

    /** One tone per label, in the order [pairs] carries them.
     * Known labels keep their fixed tone; unknown labels take
     * palette tones by their rank among the unknown labels, so
     * a known label arriving late never shifts another slice. */
    fun chartTones(pairs: List<Pair<String, Double>>): List<String> {
        var unknownRank = 0
        return pairs.map { (label, _) ->
            val fixed = CHART_LABEL_TONES[label.lowercase().trim()]
            if (fixed != null) {
                fixed
            } else {
                CHART_PALETTE[unknownRank++ % CHART_PALETTE.size]
            }
        }
    }

    /**
     * The gap in dp between two sibling nodes, by kind name.
     * The renderer adds no gap before the first sibling and none
     * after the last, so a first section inside a card sits at
     * the card padding exactly as approved, and a list template
     * card leaves its gap to the list itself.
     */
    fun gapAfterDp(prevKind: String, nextKind: String): Int {
        if (nextKind == "spacer" || prevKind == "spacer") return 0
        if (prevKind == "divider") return 0
        if (nextKind == "section") return 20
        if (prevKind == "section") return 8
        return when (prevKind) {
            "card" -> 12
            "button" -> 10
            "searchField" -> 12
            "grid" -> 12
            "logView" -> 12
            "heading1" -> 12
            "heading3" -> when (nextKind) {
                "row" -> 7
                "keyValue" -> 0
                "caption" -> 4
                else -> 8
            }
            "heading2" -> 6
            "caption" -> when (nextKind) {
                "heading2" -> 3
                else -> 8
            }
            "keyValue" -> 0
            "row" -> when (nextKind) {
                "caption" -> 5
                else -> 6
            }
            "list", "chart", "timeline", "table", "fileBrowser" -> 10
            "field" -> 12
            "statusDot", "iconLabel", "text", "status", "embed" -> 10
            else -> 10
        }
    }
}
