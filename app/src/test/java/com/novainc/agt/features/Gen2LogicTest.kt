package com.novainc.agt.features

import com.novainc.agt.core.OfflineActionQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Grammar generation 2 pure logic: form rules, list ordering,
 * the offline queue file, and the monitor runner's edge
 * detection. All of it runs on the JVM with temp directories.
 */
class Gen2LogicTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- FormRules ----

    private fun field(
        id: String,
        kind: String = "text",
        extras: FieldExtras? = null
    ) = FeatureNode.Field(id, id, kind, null, extras)

    private fun formOf(vararg fields: FeatureNode.Field) = FormNode(
        id = "f1",
        children = fields.toList(),
        submitLabel = "Go",
        submitAction = ToastShow(Gen2Value.Lit("done"))
    )

    @Test
    fun requiredFieldsFailEmpty() {
        val form = formOf(field("name", extras = FieldExtras(required = true)))
        val errors = FormRules.validate(form, mapOf("name" to ""))
        assertTrue(errors.containsKey("name"))
        assertTrue(FormRules.validate(form, mapOf("name" to "x")).isEmpty())
    }

    @Test
    fun patternAndLengthRules() {
        val form = formOf(
            field("slug", extras = FieldExtras(pattern = "[a-z0-9-]+", minLen = 3, maxLen = 5))
        )
        assertTrue(FormRules.validate(form, mapOf("slug" to "Bad Slug")).containsKey("slug"))
        assertTrue(FormRules.validate(form, mapOf("slug" to "ab")).containsKey("slug"))
        assertTrue(FormRules.validate(form, mapOf("slug" to "abc-def")).containsKey("slug"))
        assertTrue(FormRules.validate(form, mapOf("slug" to "abc")).isEmpty())
    }

    @Test
    fun choiceAndNumericRules() {
        val form = formOf(
            field("color", kind = "select", extras = FieldExtras(options = listOf("red", "blue"))),
            field("n", kind = "number", extras = FieldExtras(min = 1.0, max = 10.0))
        )
        assertTrue(FormRules.validate(form, mapOf("color" to "green", "n" to "5")).containsKey("color"))
        assertTrue(FormRules.validate(form, mapOf("color" to "red", "n" to "50")).containsKey("n"))
        assertTrue(FormRules.validate(form, mapOf("color" to "red", "n" to "abc")).containsKey("n"))
        assertTrue(FormRules.validate(form, mapOf("color" to "red", "n" to "5")).isEmpty())
    }

    // ---- OrderLogic ----

    @Test
    fun appliedMergesStoredOrderWithNewIds() {
        val applied = OrderLogic.applied(listOf("c", "a"), listOf("a", "b", "c", "d"))
        assertEquals(listOf("c", "a", "b", "d"), applied)
        // Stale ids in the stored order drop out.
        assertEquals(
            listOf("b"),
            OrderLogic.applied(listOf("zzz", "b"), listOf("b"))
        )
        assertEquals(listOf("a", "b"), OrderLogic.applied(emptyList(), listOf("a", "b")))
    }

    @Test
    fun movedSwapsAndStopsAtTheEdges() {
        val ids = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), OrderLogic.moved(emptyList(), ids, "a", 1))
        assertEquals(listOf("b", "a", "c"), OrderLogic.moved(emptyList(), ids, "b", -1))
        assertEquals(ids, OrderLogic.moved(emptyList(), ids, "a", -1))
        assertEquals(ids, OrderLogic.moved(emptyList(), ids, "c", 1))
        assertEquals(ids, OrderLogic.moved(emptyList(), ids, "missing", 1))
        // A stored order is honored before the move applies.
        assertEquals(
            listOf("c", "b", "a"),
            OrderLogic.moved(listOf("c", "a", "b"), ids, "a", 1)
        )
    }

    @Test
    fun draggedRelocates() {
        val ids = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "a", "d"), OrderLogic.dragged(emptyList(), ids, 0, 2))
        assertEquals(listOf("d", "a", "b", "c"), OrderLogic.dragged(emptyList(), ids, 3, 0))
        assertEquals(ids, OrderLogic.dragged(emptyList(), ids, 1, 1))
    }

    // ---- OfflineActionQueue ----

    @Test
    fun offlineQueueRoundTripsAndCaps() {
        val queue = OfflineActionQueue(tmp.root)
        assertTrue(queue.entries().isEmpty())
        queue.enqueue(
            QueueEntry("e1", "feat", "fp1", mapOf("a" to "1"), emptyMap(), 1000L)
        )
        queue.enqueue(
            QueueEntry("e2", "feat", "fp2", emptyMap(), mapOf("id" to "x"), 2000L)
        )
        val entries = queue.entries()
        assertEquals(listOf("e1", "e2"), entries.map { it.id })
        assertEquals(mapOf("a" to "1"), entries[0].fieldSnapshot)
        queue.remove("e1")
        assertEquals(listOf("e2"), queue.entries().map { it.id })
        // A fresh instance over the same directory sees the same queue.
        assertEquals(listOf("e2"), OfflineActionQueue(tmp.root).entries().map { it.id })
    }

    // ---- MonitorRunner ----

    private class FakeEnv(var rows: List<Map<String, Any?>>) : DataEnv {
        override fun rows(query: Query): List<Map<String, Any?>> = rows
        override fun row(source: String, id: String): Map<String, Any?>? =
            rows.firstOrNull { it["id"] == id }
    }

    private fun specWithMonitor(version: Long): ValidatedSpec = ValidatedSpec(
        specFormat = 3,
        specVersion = version,
        deviceId = "agt-test-device",
        issuedAt = 1700000000,
        minCoreVersion = 32,
        rollbackOf = null,
        disabledIds = emptySet(),
        features = emptyList(),
        rejectedFeatures = emptyList(),
        nodeNotes = emptyList(),
        shell = null,
        gen2 = ValidatedGen2(
            monitors = listOf(
                MonitorDef(
                    id = "restarts-high",
                    source = "deployments",
                    filter = emptyList(),
                    field = "restarts",
                    op = "gt",
                    value = Gen2Value.Num(5.0),
                    banner = "A deployment is restart-looping",
                    notify = true,
                    screenId = null
                )
            )
        )
    )

    @Test
    fun monitorFiresOnTheEdgeOnly() {
        val env = FakeEnv(listOf(mapOf("id" to "a", "restarts" to 2.0)))
        val notifications = mutableListOf<String>()
        val runner = MonitorRunner(tmp.root, env) { title, _ -> notifications.add(title) }
        val spec = specWithMonitor(7)
        runner.toggle("restarts-high", true, setOf("restarts-high"))
        runner.evaluate(spec)
        assertNull(runner.banner.value)
        // Cross the threshold: the edge fires once.
        env.rows = listOf(mapOf("id" to "a", "restarts" to 9.0))
        runner.evaluate(spec)
        assertEquals("A deployment is restart-looping", runner.banner.value?.text)
        assertEquals(1, notifications.size)
        runner.clearBanner()
        // Staying above the threshold does not refire.
        runner.evaluate(spec)
        assertNull(runner.banner.value)
        assertEquals(1, notifications.size)
        // Falling back and crossing again is a new edge.
        env.rows = listOf(mapOf("id" to "a", "restarts" to 1.0))
        runner.evaluate(spec)
        env.rows = listOf(mapOf("id" to "a", "restarts" to 8.0))
        runner.evaluate(spec)
        assertEquals("A deployment is restart-looping", runner.banner.value?.text)
        assertEquals(2, notifications.size)
    }

    @Test
    fun monitorStaysQuietWhileDisarmed() {
        val env = FakeEnv(listOf(mapOf("id" to "a", "restarts" to 99.0)))
        val runner = MonitorRunner(tmp.root, env) { _, _ -> }
        runner.evaluate(specWithMonitor(7))
        assertNull(runner.banner.value)
        val msg = runner.toggle("nope", true, setOf("restarts-high"))
        assertTrue(msg.contains("No monitor named"))
    }
}
