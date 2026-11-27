package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * Strict parsing: duplicate keys, non-integer numbers and out-of-range
 * integers are rejected at every depth, because plain Gson parsing
 * would collapse duplicates silently and render floats unstably.
 */
class StrictJsonTest {

    private fun rejected(text: String) {
        try {
            StrictJson.parse(text)
            fail("expected rejection: $text")
        } catch (e: StrictJsonException) {
            // expected
        }
    }

    @Test
    fun duplicateKeysRejectedAtEveryLevel() {
        rejected("""{"a":1,"a":2}""")
        rejected("""{"outer":{"x":1,"x":2}}""")
        rejected("""{"arr":[{"k":1,"k":2}]}""")
    }

    @Test
    fun nonIntegerNumbersRejected() {
        rejected("""{"n":1.5}""")
        rejected("""{"n":1.0}""")
        rejected("""{"n":1e3}""")
        rejected("""{"n":1E3}""")
        rejected("""{"n":01}""")
        rejected("""{"n":-}""")
        rejected("""{"n":1.}""")
    }

    @Test
    fun integerRangeEnforced() {
        rejected("""{"n":9007199254740993}""")
        rejected("""{"n":-9007199254740993}""")
        rejected("""{"n":99999999999999999999999}""")
        val ok = StrictJson.parseObject("""{"n":9007199254740992}""")
        assertEquals(9007199254740992L, ok.get("n").asLong)
        val okNeg = StrictJson.parseObject("""{"n":-9007199254740992}""")
        assertEquals(-9007199254740992L, okNeg.get("n").asLong)
    }

    @Test
    fun trailingContentRejected() {
        rejected("""{"a":1} {"b":2}""")
        rejected("""{"a":1}xyz""")
    }

    @Test
    fun rootMustBeObjectForSpecs() {
        try {
            StrictJson.parseObject("""[1,2,3]""")
            fail("expected rejection of array root")
        } catch (e: StrictJsonException) {
            // expected
        }
        try {
            StrictJson.parseObject("""42""")
            fail("expected rejection of scalar root")
        } catch (e: StrictJsonException) {
            // expected
        }
    }

    @Test
    fun excessiveDepthRejected() {
        val deep = "[".repeat(150) + "]".repeat(150)
        rejected(deep)
    }

    @Test
    fun ordinaryDocumentsParse() {
        val doc = StrictJson.parseObject(
            """{"a":[1,2,{"b":"x"}],"c":null,"d":false}"""
        )
        assertEquals("x", doc.getAsJsonArray("a").get(2).asJsonObject.get("b").asString)
    }
}
