package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Grammar generation 2 data layer: filters, sort, grouping,
 * aggregates, pagination and value resolution against a fake
 * environment. The engine never sees a source it cannot read;
 * rows are plain maps end to end.
 */
class Gen2QueryTest {

    private class FakeEnv(
        val data: Map<String, List<Map<String, Any?>>>
    ) : DataEnv {
        override fun rows(query: Query): List<Map<String, Any?>> =
            data[query.source] ?: emptyList()

        override fun row(source: String, id: String): Map<String, Any?>? =
            data[source]?.firstOrNull { it["id"] == id }
    }

    private val deployments = listOf(
        mapOf<String, Any?>("id" to "a", "name" to "alpha", "status" to "running", "restarts" to 2.0, "agent" to "phoenix"),
        mapOf<String, Any?>("id" to "b", "name" to "beta", "status" to "stopped", "restarts" to 7.0, "agent" to "phoenix"),
        mapOf<String, Any?>("id" to "c", "name" to "gamma", "status" to "running", "restarts" to 1.0, "agent" to "instinct"),
        mapOf<String, Any?>("id" to "d", "name" to "delta", "status" to "running", "restarts" to 12.0, "agent" to "instinct")
    )

    private val env = FakeEnv(mapOf("deployments" to deployments))
    private val scope = EvalScope()

    private fun run(query: Query): QueryResult =
        QueryEngine.apply(env.rows(query), query, scope, env)

    @Test
    fun filterEqAndGt() {
        val q = Query(
            source = "deployments",
            filter = listOf(
                FilterCond("status", "eq", Gen2Value.Lit("running")),
                FilterCond("restarts", "gt", Gen2Value.Num(1.5))
            )
        )
        assertEquals(listOf("a", "d"), run(q).rows.map { it["id"] })
    }

    @Test
    fun filterInAndContains() {
        val q = Query(
            source = "deployments",
            filter = listOf(
                FilterCond(
                    "id", "in", null,
                    values = listOf(Gen2Value.Lit("b"), Gen2Value.Lit("c"))
                )
            )
        )
        assertEquals(listOf("b", "c"), run(q).rows.map { it["id"] })
        val q2 = Query(
            source = "deployments",
            filter = listOf(FilterCond("name", "contains", Gen2Value.Lit("ta")))
        )
        assertEquals(listOf("b", "d"), run(q2).rows.map { it["id"] })
    }

    @Test
    fun filterCanReadAField() {
        val q = Query(
            source = "deployments",
            filter = listOf(FilterCond("agent", "eq", Gen2Value.FieldRef("who")))
        )
        val s = EvalScope(fields = mapOf("who" to "instinct"))
        val r = QueryEngine.apply(env.rows(q), q, s, env)
        assertEquals(listOf("c", "d"), r.rows.map { it["id"] })
    }

    @Test
    fun sortAndPagination() {
        val q = Query(
            source = "deployments",
            sort = listOf(SortKey("restarts", descending = true)),
            limit = 2, offset = 1
        )
        assertEquals(listOf("b", "a"), run(q).rows.map { it["id"] })
    }

    @Test
    fun scalarAggregates() {
        val count = Query(source = "deployments", aggregate = Aggregate("count"))
        assertEquals(4.0, (run(count).scalar as Number).toDouble(), 0.001)
        val sum = Query(
            source = "deployments",
            filter = listOf(FilterCond("status", "eq", Gen2Value.Lit("running"))),
            aggregate = Aggregate("sum", "restarts")
        )
        assertEquals(15.0, (run(sum).scalar as Number).toDouble(), 0.001)
    }

    @Test
    fun groupByWithAggregateProducesGroupRows() {
        val q = Query(
            source = "deployments",
            groupBy = "agent",
            aggregate = Aggregate("sum", "restarts")
        )
        val rows = run(q).rows
        assertEquals(2, rows.size)
        val byAgent = rows.associate { it["agent"] as String to (it["value"] as Number).toDouble() }
        assertEquals(9.0, byAgent["phoenix"]!!, 0.001)
        assertEquals(13.0, byAgent["instinct"]!!, 0.001)
    }

    @Test
    fun groupByWithoutAggregateProducesGroups() {
        val q = Query(source = "deployments", groupBy = "status")
        val groups = run(q).groups ?: error("expected groups")
        assertEquals(
            mapOf("running" to 3, "stopped" to 1),
            groups.associate { it.first to it.second.size }
        )
    }

    @Test
    fun valueResolution() {
        // QueryScalar: count of running deployments.
        val v = Gen2Value.QueryScalar(
            Query(
                source = "deployments",
                filter = listOf(FilterCond("status", "eq", Gen2Value.Lit("running"))),
                aggregate = Aggregate("count")
            )
        )
        assertEquals(3.0, (ValueResolve.resolve(v, scope, env) as Number).toDouble(), 0.001)
        // BindingRef: one row's field.
        val b = Gen2Value.BindingRef("deployments", "b", "name")
        assertEquals("beta", ValueResolve.resolve(b, scope, env))
        // A missing row resolves to null, not an error.
        val missing = Gen2Value.BindingRef("deployments", "zzz", "name")
        assertNull(ValueResolve.resolve(missing, scope, env))
        // Template through resolveText.
        val t = Gen2Value.Template("count is {item.n}")
        val s = EvalScope(item = mapOf("n" to 4.0))
        assertEquals("count is 4", ValueResolve.resolveText(t, s, env))
    }
}
