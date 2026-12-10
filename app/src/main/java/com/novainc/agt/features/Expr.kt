package com.novainc.agt.features

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The safe expression grammar (GRAMMAR-GEN2 section 5): a small
 * declarative language the renderer and the data layer evaluate.
 * It is not code: there are no assignments, no loops, no calls
 * into the app, and evaluation is total. Any type error produces
 * null (false in a boolean position), never an exception.
 *
 * JSON shapes:
 *   {"lit": <string|number|boolean|null>}
 *   {"field": "<fieldId>"}
 *   {"item": "<field path>"}
 *   {"param": "<nav param name>"}
 *   {"query": <query>}  (a scalar aggregate, see below)
 *   {"op": "gt", "args": [<expr>, <expr>]}
 *   {"fn": "len", "args": [<expr>]}
 *
 * Operators: eq, ne, gt, gte, lt, lte, and, or, not, add, sub,
 * mul, div, contains. Functions: len, upper, lower, round, abs,
 * coalesce, concat, join, plural, format.duration, format.bytes,
 * format.time.
 *
 * Additive forms for the Extension design, all optional and all
 * absent from older specs:
 *   concat joins the text of every argument, null reading as
 *   empty. join takes a separator literal first and joins the
 *   remaining arguments that are present and non empty, which
 *   is how a metadata line carries a folder segment only when
 *   the file has one. plural takes a count and the singular and
 *   plural words and reads as the count plus the fitting word.
 *   A query atom reads a scalar aggregate inside an expression,
 *   so a sum can be formatted where it stands:
 *   {"fn":"format.bytes","args":[{"query":{...sum query...}}]}
 *   A param atom reads a navigation parameter the screen was
 *   opened with, the value a folder tap carried across.
 */
sealed class Expr {
    data class Lit(val value: Any?) : Expr()
    data class Field(val id: String) : Expr()
    data class Item(val path: String) : Expr()
    data class Param(val name: String) : Expr()
    data class QueryScalar(val query: Query) : Expr()
    data class Op(val op: String, val args: List<Expr>) : Expr()
    data class Fn(val fn: String, val args: List<Expr>) : Expr()
}

/** What an expression can see: the screen's field values and, in
 * an item template, the current row. Nothing else exists. */
data class EvalScope(
    val fields: Map<String, String> = emptyMap(),
    val item: Map<String, Any?>? = null,
    /** Navigation parameters the screen was opened with. */
    val params: Map<String, String> = emptyMap(),
    /** The data layer a query atom reads through, when the
     * caller has one. A query atom without it reads as null. */
    val data: DataEnv? = null,
    /** Query atoms nested inside query filters count up here;
     * past the cap a query atom reads as null, so a hostile
     * document cannot recurse without bound. */
    val queryDepth: Int = 0
) {
    fun withItem(row: Map<String, Any?>): EvalScope = copy(item = row)
}

object ExprParser {
    val OPS: Map<String, IntRange> = mapOf(
        "eq" to 2..2, "ne" to 2..2, "gt" to 2..2, "gte" to 2..2,
        "lt" to 2..2, "lte" to 2..2, "contains" to 2..2,
        "and" to 2..8, "or" to 2..8, "not" to 1..1,
        "add" to 2..2, "sub" to 2..2, "mul" to 2..2, "div" to 2..2
    )

    val FNS: Map<String, IntRange> = mapOf(
        "len" to 1..1, "upper" to 1..1, "lower" to 1..1,
        "round" to 1..1, "abs" to 1..1, "coalesce" to 1..8,
        "concat" to 1..8, "join" to 2..8, "plural" to 3..3,
        "format.duration" to 1..1, "format.bytes" to 1..1,
        "format.time" to 1..1
    )

    /** Parse one expression element, or null when it is malformed,
     * names an unknown operator or function, has the wrong arity,
     * or nests deeper than [FeatureGrammar.MAX_EXPR_DEPTH]. */
    /** [queryParser] turns a query atom's object into a [Query]
     * in the caller's context; without one a query atom is
     * malformed, exactly as it was before the form existed. */
    fun parse(
        el: JsonElement?,
        depth: Int = 0,
        queryParser: ((JsonObject) -> Query?)? = null
    ): Expr? {
        if (depth > FeatureGrammar.MAX_EXPR_DEPTH) return null
        val obj = el?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return when {
            obj.has("lit") -> Expr.Lit(literal(obj.get("lit")))
            obj.has("field") -> {
                val id = obj.str("field") ?: return null
                if (!FeatureGrammar.SLUG.matches(id)) return null
                Expr.Field(id)
            }
            obj.has("item") -> {
                val path = obj.str("item") ?: return null
                if (!isPath(path)) return null
                Expr.Item(path)
            }
            obj.has("param") -> {
                val name = obj.str("param") ?: return null
                if (!FeatureGrammar.SLUG.matches(name)) return null
                Expr.Param(name)
            }
            obj.has("query") -> {
                val qo = obj.get("query")
                    ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
                val q = queryParser?.invoke(qo) ?: return null
                Expr.QueryScalar(q)
            }
            obj.has("op") -> {
                val op = obj.str("op") ?: return null
                val arity = OPS[op] ?: return null
                val args = parseArgs(obj, depth, queryParser) ?: return null
                if (args.size !in arity) return null
                Expr.Op(op, args)
            }
            obj.has("fn") -> {
                val fn = obj.str("fn") ?: return null
                val arity = FNS[fn] ?: return null
                val args = parseArgs(obj, depth, queryParser) ?: return null
                if (args.size !in arity) return null
                Expr.Fn(fn, args)
            }
            else -> null
        }
    }

    /** A dotted field path: segments of word characters, dash or
     * underscore, at most four deep. */
    fun isPath(path: String): Boolean {
        if (path.isEmpty() || path.length > 96) return false
        val segments = path.split('.')
        if (segments.size > 4) return false
        return segments.all { it.matches(Regex("[A-Za-z0-9_-]+")) }
    }

    private fun parseArgs(
        obj: JsonObject,
        depth: Int,
        queryParser: ((JsonObject) -> Query?)?
    ): List<Expr>? {
        val arr = obj.get("args")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return null
        val out = mutableListOf<Expr>()
        for (a in arr) out.add(parse(a, depth + 1, queryParser) ?: return null)
        return out
    }

    private fun literal(el: JsonElement?): Any? {
        if (el == null || el.isJsonNull) return null
        if (!el.isJsonPrimitive) return null
        val p = el.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isNumber -> p.asDouble
            p.isString -> p.asString
            else -> null
        }
    }

    private fun JsonObject.str(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }
}

object ExprEval {
    /** Query atoms may nest through query filters this deep. */
    const val MAX_QUERY_DEPTH = 4

    /** Evaluate to a String, Double, Boolean or null. */
    fun eval(expr: Expr, scope: EvalScope): Any? = when (expr) {
        is Expr.Lit -> expr.value
        is Expr.Field -> scope.fields[expr.id]
        is Expr.Item -> scope.item?.let { rowValue(it, expr.path) }
        is Expr.Param -> scope.params[expr.name]
        is Expr.QueryScalar -> {
            val data = scope.data
            if (data == null || scope.queryDepth >= MAX_QUERY_DEPTH) {
                null
            } else {
                val inner = scope.copy(queryDepth = scope.queryDepth + 1)
                QueryEngine.scalar(data.rows(expr.query), expr.query, inner, data)
            }
        }
        is Expr.Op -> evalOp(expr, scope)
        is Expr.Fn -> evalFn(expr, scope)
    }

    fun evalBool(expr: Expr, scope: EvalScope): Boolean =
        truthy(eval(expr, scope))

    fun truthy(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toDouble() != 0.0
        is String -> v.isNotEmpty() && !v.equals("false", ignoreCase = true)
        null -> false
        else -> true
    }

    /** A row field by dotted path; rows are flat maps whose keys
     * may themselves be dotted (joined fields), so a direct key
     * hit wins over segment walking. */
    fun rowValue(row: Map<String, Any?>, path: String): Any? {
        if (row.containsKey(path)) return row[path]
        var cur: Any? = row
        for (seg in path.split('.')) {
            cur = (cur as? Map<*, *>)?.get(seg) ?: return null
        }
        return cur
    }

    fun asDouble(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        is Boolean -> if (v) 1.0 else 0.0
        else -> null
    }

    fun asText(v: Any?): String = when (v) {
        null -> ""
        is String -> v
        is Boolean -> if (v) "true" else "false"
        is Number -> {
            val d = v.toDouble()
            if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else d.toString()
        }
        else -> v.toString()
    }

    private fun evalOp(expr: Expr.Op, scope: EvalScope): Any? {
        val args = expr.args
        return when (expr.op) {
            "and" -> args.all { truthy(eval(it, scope)) }
            "or" -> args.any { truthy(eval(it, scope)) }
            "not" -> !truthy(eval(args[0], scope))
            "eq" -> looseEquals(eval(args[0], scope), eval(args[1], scope))
            "ne" -> !looseEquals(eval(args[0], scope), eval(args[1], scope))
            "gt", "gte", "lt", "lte" -> {
                val c = compare(eval(args[0], scope), eval(args[1], scope))
                    ?: return null
                when (expr.op) {
                    "gt" -> c > 0
                    "gte" -> c >= 0
                    "lt" -> c < 0
                    else -> c <= 0
                }
            }
            "contains" -> {
                val hay = eval(args[0], scope) ?: return null
                val needle = asText(eval(args[1], scope))
                when (hay) {
                    is String -> hay.contains(needle, ignoreCase = true)
                    is List<*> -> hay.any { looseEquals(it, eval(args[1], scope)) }
                    else -> null
                }
            }
            "add", "sub", "mul", "div" -> {
                val a = asDouble(eval(args[0], scope)) ?: return null
                val b = asDouble(eval(args[1], scope)) ?: return null
                when (expr.op) {
                    "add" -> a + b
                    "sub" -> a - b
                    "mul" -> a * b
                    else -> if (b == 0.0) null else a / b
                }
            }
            else -> null
        }
    }

    private fun evalFn(expr: Expr.Fn, scope: EvalScope): Any? {
        val args = expr.args
        return when (expr.fn) {
            "len" -> when (val v = eval(args[0], scope)) {
                is String -> v.length.toDouble()
                is List<*> -> v.size.toDouble()
                is Map<*, *> -> v.size.toDouble()
                else -> null
            }
            "upper" -> eval(args[0], scope)?.let { asText(it).uppercase() }
            "lower" -> eval(args[0], scope)?.let { asText(it).lowercase() }
            "round" -> asDouble(eval(args[0], scope))?.let { Math.round(it).toDouble() }
            "abs" -> asDouble(eval(args[0], scope))?.let { Math.abs(it) }
            "coalesce" -> args.firstNotNullOfOrNull { eval(it, scope) }
            "concat" -> args.joinToString("") { asText(eval(it, scope)) }
            "join" -> {
                val separator = asText(eval(args[0], scope))
                args.drop(1)
                    .map { asText(eval(it, scope)) }
                    .filter { it.isNotEmpty() }
                    .joinToString(separator)
            }
            "plural" -> {
                val count = asDouble(eval(args[0], scope))
                if (count == null) {
                    null
                } else {
                    val word = if (count == 1.0) {
                        asText(eval(args[1], scope))
                    } else {
                        asText(eval(args[2], scope))
                    }
                    asText(count) + " " + word
                }
            }
            "format.duration" -> asDouble(eval(args[0], scope))?.let { formatDuration(it.toLong()) }
            "format.bytes" -> asDouble(eval(args[0], scope))?.let { formatBytes(it.toLong()) }
            "format.time" -> asDouble(eval(args[0], scope))?.let { formatTime(it.toLong()) }
            else -> null
        }
    }

    /** Equality that treats numbers numerically and everything
     * else by its text form, so a field string "3" equals 3. */
    fun looseEquals(a: Any?, b: Any?): Boolean {
        if (a == null || b == null) return a == b
        val da = asDouble(a)
        val db = asDouble(b)
        if (da != null && db != null) return da == db
        return asText(a) == asText(b)
    }

    /** Ordering comparison: numbers numerically (numeric strings
     * included), strings textually. A mixed or unsupported pair is
     * a type error and returns null, per the grammar contract:
     * any type error makes the expression false, never a coerced
     * cross-type ordering. */
    fun compare(a: Any?, b: Any?): Int? {
        if (a == null || b == null) return null
        val da = asDouble(a)
        val db = asDouble(b)
        if (da != null && db != null) return da.compareTo(db)
        if (a is String && b is String) return a.compareTo(b)
        return null
    }

    fun formatDuration(ms: Long): String {
        if (ms < 0) return "0s"
        val s = ms / 1000
        val d = s / 86400
        val h = (s % 86400) / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${sec}s"
            else -> "${sec}s"
        }
    }

    fun formatBytes(n: Long): String {
        if (n < 1024) return "$n B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = n.toDouble()
        var i = -1
        while (v >= 1024 && i < units.lastIndex) {
            v /= 1024
            i++
        }
        return String.format(Locale.US, "%.1f %s", v, units[i])
    }

    fun formatTime(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs)) + " UTC"
    }
}

/** {placeholder} resolution for generation 2 display text:
 * {fieldId} resolves from fields, {item.path} from the current
 * row and {param.name} from the navigation parameters the
 * screen was opened with. Unknown placeholders are left exactly
 * as written. */
object TemplateText {
    private val PLACEHOLDER = Regex("""\{([A-Za-z0-9_.-]+)\}""")

    fun resolve(raw: String, scope: EvalScope): String =
        PLACEHOLDER.replace(raw) { m ->
            val key = m.groupValues[1]
            when {
                key.startsWith("item.") ->
                    scope.item?.let {
                        ExprEval.asText(ExprEval.rowValue(it, key.removePrefix("item.")))
                    } ?: m.value
                key.startsWith("param.") ->
                    scope.params[key.removePrefix("param.")] ?: m.value
                scope.fields.containsKey(key) -> scope.fields.getValue(key)
                else -> m.value
            }
        }

    fun placeholders(raw: String): List<String> =
        PLACEHOLDER.findAll(raw).map { it.groupValues[1] }.toList()
}
