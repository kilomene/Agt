package com.novainc.agt.features

/**
 * The generation 2 data layer: declarative queries over the
 * compiled-in sources, evaluated as pure functions over rows.
 *
 * A row is a flat map of field name to String, Double, Boolean or
 * null. Joined fields arrive already flattened by the provider
 * under dotted keys (a deployments row joined with its logs
 * carries "logs.lastLine"). Providers read local app state only;
 * this file performs no IO and executes nothing.
 */
interface DataEnv {
    /** The rows of one query's source, with its join applied. */
    fun rows(query: Query): List<Map<String, Any?>>

    /** One row of a source by its "id" field, or null. */
    fun row(source: String, id: String): Map<String, Any?>?

    /** The text of one file under a files-source root, confined
     * to that root, or null. [root] uses the query root syntax;
     * [path] is a row's "path" field. */
    fun fileText(root: String, path: String): String? = null

    /** The bytes of one file under a root, confined the same
     * way, size-capped by the implementation. */
    fun fileBytes(root: String, path: String): ByteArray? = null
}

/** An environment with no data: every source is empty. Used by
 * validation-time tooling and tests. */
object EmptyDataEnv : DataEnv {
    override fun rows(query: Query): List<Map<String, Any?>> = emptyList()
    override fun row(source: String, id: String): Map<String, Any?>? = null
}

data class QueryResult(
    val rows: List<Map<String, Any?>>,
    /** Non-null when the query groups: group key to its rows, in
     * first-appearance order. */
    val groups: List<Pair<String, List<Map<String, Any?>>>>? = null,
    /** Non-null when the query carries a scalar aggregate. */
    val scalar: Any? = null,
    /** Non-null when the query failed to run. A failure is its
     * own state and never masquerades as an empty result. */
    val error: String? = null
)

object QueryEngine {

    fun apply(
        allRows: List<Map<String, Any?>>,
        query: Query,
        scope: EvalScope,
        data: DataEnv
    ): QueryResult {
        val filtered = allRows.filter { row -> matches(row, query, scope, data) }
        val agg = query.aggregate
        if (agg != null && query.groupBy == null) {
            return QueryResult(emptyList(), scalar = aggregate(filtered, agg))
        }
        if (agg != null && query.groupBy != null) {
            val grouped = group(filtered, query.groupBy)
            val aggRows = grouped.map { (key, rows) ->
                mapOf<String, Any?>(
                    query.groupBy to key,
                    "value" to aggregate(rows, agg)
                )
            }
            return QueryResult(page(sortRows(aggRows, query), query))
        }
        val sorted = sortRows(filtered, query)
        val paged = page(sorted, query)
        return if (query.groupBy != null) {
            QueryResult(paged, groups = group(paged, query.groupBy))
        } else {
            QueryResult(paged)
        }
    }

    /** The scalar a QueryScalar binding reads. */
    fun scalar(
        allRows: List<Map<String, Any?>>,
        query: Query,
        scope: EvalScope,
        data: DataEnv
    ): Any? {
        val agg = query.aggregate ?: Aggregate("count")
        val filtered = allRows.filter { row -> matches(row, query, scope, data) }
        return aggregate(filtered, agg)
    }

    fun matches(
        row: Map<String, Any?>,
        query: Query,
        scope: EvalScope,
        data: DataEnv
    ): Boolean {
        if (query.filter.isEmpty()) return true
        val results = query.filter.map { matchesCond(row, it, scope, data) }
        return if (query.filterMode == "or") results.any { it } else results.all { it }
    }

    fun matchesCond(
        row: Map<String, Any?>,
        cond: FilterCond,
        scope: EvalScope,
        data: DataEnv
    ): Boolean {
        val fieldValue = ExprEval.rowValue(row, cond.field)
        return when (cond.op) {
            "isEmpty" -> fieldValue == null || (fieldValue is String && fieldValue.isEmpty())
            "notEmpty" -> fieldValue != null && !(fieldValue is String && fieldValue.isEmpty())
            "in" -> cond.values.any {
                ExprEval.looseEquals(fieldValue, ValueResolve.resolve(it, scope, data))
            }
            "contains" -> {
                val needle = cond.value?.let { ValueResolve.resolve(it, scope, data) }
                when (fieldValue) {
                    is String -> needle != null &&
                        fieldValue.contains(ExprEval.asText(needle), ignoreCase = true)
                    is List<*> -> fieldValue.any { ExprEval.looseEquals(it, needle) }
                    else -> false
                }
            }
            // Exact prefix, for path shapes: the rows under a
            // folder are the rows whose path starts with the
            // folder path plus a slash, which a substring test
            // cannot say without also matching sibling names.
            "startsWith" -> {
                val needle = cond.value?.let { ValueResolve.resolve(it, scope, data) }
                fieldValue is String && needle != null &&
                    fieldValue.startsWith(ExprEval.asText(needle))
            }
            "eq", "ne", "gt", "gte", "lt", "lte" -> {
                val target = cond.value?.let { ValueResolve.resolve(it, scope, data) }
                when (cond.op) {
                    "eq" -> ExprEval.looseEquals(fieldValue, target)
                    "ne" -> !ExprEval.looseEquals(fieldValue, target)
                    else -> {
                        val c = ExprEval.compare(fieldValue, target) ?: return false
                        when (cond.op) {
                            "gt" -> c > 0
                            "gte" -> c >= 0
                            "lt" -> c < 0
                            else -> c <= 0
                        }
                    }
                }
            }
            else -> false
        }
    }

    fun aggregate(rows: List<Map<String, Any?>>, agg: Aggregate): Any? {
        if (agg.fn == "count") return rows.size.toDouble()
        val field = agg.field ?: return null
        val nums = rows.mapNotNull { ExprEval.asDouble(ExprEval.rowValue(it, field)) }
        if (nums.isEmpty()) return if (agg.fn == "sum") 0.0 else null
        return when (agg.fn) {
            "sum" -> nums.sum()
            "avg" -> nums.sum() / nums.size
            "min" -> nums.minOrNull()
            "max" -> nums.maxOrNull()
            else -> null
        }
    }

    fun sortRows(
        rows: List<Map<String, Any?>>,
        query: Query
    ): List<Map<String, Any?>> {
        if (query.sort.isEmpty()) return rows
        val comparator = Comparator<Map<String, Any?>> { a, b ->
            var result = 0
            for (key in query.sort) {
                val va = ExprEval.rowValue(a, key.field)
                val vb = ExprEval.rowValue(b, key.field)
                val c = when {
                    va == null && vb == null -> 0
                    va == null -> 1 // nulls last, either direction
                    vb == null -> -1
                    else -> ExprEval.compare(va, vb) ?: 0
                }
                if (c != 0) {
                    result = if (key.descending) -c else c
                    break
                }
            }
            result
        }
        return rows.sortedWith(comparator)
    }

    fun group(
        rows: List<Map<String, Any?>>,
        field: String
    ): List<Pair<String, List<Map<String, Any?>>>> {
        val byKey = LinkedHashMap<String, MutableList<Map<String, Any?>>>()
        for (row in rows) {
            val key = ExprEval.asText(ExprEval.rowValue(row, field))
            byKey.getOrPut(key) { mutableListOf() }.add(row)
        }
        return byKey.map { it.key to it.value }
    }

    private fun page(
        rows: List<Map<String, Any?>>,
        query: Query
    ): List<Map<String, Any?>> {
        val from = query.offset.coerceIn(0, rows.size)
        val limit = query.limit ?: FeatureGrammar.MAX_LIST_PAGE
        val capped = limit.coerceIn(1, FeatureGrammar.MAX_LIST_PAGE)
        return rows.subList(from, minOf(rows.size, from + capped))
    }
}

/** Resolve a [Gen2Value] against a scope and the data layer. */
object ValueResolve {
    fun resolve(v: Gen2Value, scope: EvalScope, data: DataEnv): Any? = when (v) {
        is Gen2Value.Lit -> v.text
        is Gen2Value.Num -> v.value
        is Gen2Value.Bool -> v.value
        is Gen2Value.FieldRef -> scope.fields[v.fieldId]
        is Gen2Value.ItemRef -> scope.item?.let { ExprEval.rowValue(it, v.path) }
        is Gen2Value.ParamRef -> scope.params[v.name]
        is Gen2Value.BindingRef -> data.row(v.source, v.id)?.let {
            ExprEval.rowValue(it, v.field)
        }
        is Gen2Value.QueryScalar ->
            QueryEngine.scalar(data.rows(v.query), v.query, scope, data)
        is Gen2Value.ExprVal -> ExprEval.eval(
            v.expr,
            if (scope.data == null) scope.copy(data = data) else scope
        )
        is Gen2Value.Template -> TemplateText.resolve(v.raw, scope)
    }

    fun resolveText(v: Gen2Value, scope: EvalScope, data: DataEnv): String =
        ExprEval.asText(resolve(v, scope, data))

    fun resolveDouble(v: Gen2Value, scope: EvalScope, data: DataEnv): Double? =
        ExprEval.asDouble(resolve(v, scope, data))
}
