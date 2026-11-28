package com.novainc.agt.features

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Grammar generation 2 expressions: the parser's bounds (depth,
 * arity, closed operator and function sets, path shape) and the
 * evaluator's totality (a type error is null or false, never an
 * exception), plus template substitution.
 */
class Gen2ExprTest {

    private fun parse(json: String): Expr? =
        ExprParser.parse(JsonParser.parseString(json))

    private fun eval(json: String, scope: EvalScope = EvalScope()): Any? =
        ExprEval.eval(parse(json) ?: error("parse failed: $json"), scope)

    @Test
    fun comparisonsAgainstItemRows() {
        val scope = EvalScope(item = mapOf("restarts" to 5.0, "name" to "bot"))
        assertEquals(true, eval("""{"op":"gt","args":[{"item":"restarts"},{"lit":3}]}""", scope))
        assertEquals(false, eval("""{"op":"gt","args":[{"item":"restarts"},{"lit":9}]}""", scope))
        assertEquals(true, eval("""{"op":"eq","args":[{"item":"name"},{"lit":"bot"}]}""", scope))
        assertEquals(true, eval("""{"op":"contains","args":[{"item":"name"},{"lit":"o"}]}""", scope))
    }

    @Test
    fun fieldRefsReadTheScope() {
        val scope = EvalScope(fields = mapOf("who" to "instinct"))
        assertEquals("instinct", eval("""{"field":"who"}""", scope))
        assertEquals(null, eval("""{"field":"missing"}""", scope))
    }

    @Test
    fun booleanAlgebraAndArithmetic() {
        assertEquals(
            true,
            eval("""{"op":"and","args":[{"lit":true},{"op":"not","args":[{"lit":false}]}]}""")
        )
        assertEquals(7.0, eval("""{"op":"add","args":[{"lit":3},{"lit":4}]}"""))
        assertEquals(2.5, eval("""{"op":"div","args":[{"lit":5},{"lit":2}]}"""))
        // Division by zero is a type error: null, not a crash.
        assertEquals(null, eval("""{"op":"div","args":[{"lit":5},{"lit":0}]}"""))
    }

    @Test
    fun functionsWork() {
        assertEquals(5.0, eval("""{"fn":"len","args":[{"lit":"hello"}]}"""))
        assertEquals("ABC", eval("""{"fn":"upper","args":[{"lit":"abc"}]}"""))
        assertEquals(
            "fallback",
            eval("""{"fn":"coalesce","args":[{"field":"nope"},{"lit":"fallback"}]}""")
        )
        assertEquals("2.0 KB", eval("""{"fn":"format.bytes","args":[{"lit":2048}]}"""))
        assertEquals("1h 30m", eval("""{"fn":"format.duration","args":[{"lit":5400000}]}"""))
    }

    @Test
    fun typeErrorsAreTotal() {
        // gt between a string and a number, len of a number: all
        // evaluate to null / false rather than throwing.
        assertEquals(null, eval("""{"op":"gt","args":[{"lit":"abc"},{"lit":3}]}"""))
        assertFalse(
            ExprEval.evalBool(
                parse("""{"op":"gt","args":[{"lit":"abc"},{"lit":3}]}""")!!,
                EvalScope()
            )
        )
        assertEquals(null, eval("""{"fn":"len","args":[{"lit":42}]}"""))
    }

    @Test
    fun parserRejectsUnknownOpsAndBadArity() {
        assertNull(parse("""{"op":"exec","args":[{"lit":1}]}"""))
        assertNull(parse("""{"fn":"system","args":[{"lit":1}]}"""))
        assertNull(parse("""{"op":"gt","args":[{"lit":1}]}"""))
        assertNull(parse("""{"op":"not","args":[{"lit":true},{"lit":false}]}"""))
        assertNull(parse("""{"item":"a.b.c.d.e"}"""))
        assertNull(parse("""{"item":"bad path!"}"""))
        assertNull(parse("""{"field":"not a slug"}"""))
    }

    @Test
    fun parserBoundsDepth() {
        var json = """{"lit":true}"""
        repeat(12) { json = """{"op":"not","args":[$json]}""" }
        assertNull(parse(json))
        var ok = """{"lit":true}"""
        repeat(4) { ok = """{"op":"not","args":[$ok]}""" }
        assertTrue(parse(ok) != null)
    }

    @Test
    fun templatesSubstituteFieldsAndItems() {
        val scope = EvalScope(
            fields = mapOf("who" to "instinct"),
            item = mapOf("name" to "zaobot", "stats" to mapOf("restarts" to 3.0))
        )
        assertEquals(
            "instinct runs zaobot (3)",
            TemplateText.resolve("{who} runs {item.name} ({item.stats.restarts})", scope)
        )
        // Unknown placeholders stay literal.
        assertEquals("{nope}", TemplateText.resolve("{nope}", scope))
    }

    @Test
    fun looseNumericEquality() {
        // A field string "3" equals the number 3.
        val scope = EvalScope(fields = mapOf("n" to "3"))
        assertEquals(true, eval("""{"op":"eq","args":[{"field":"n"},{"lit":3}]}""", scope))
    }
}
