package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Canonicalization vectors. The canonical form is the existing
 * JobEngine.canonicalJson: keys sorted recursively, no whitespace,
 * Gson string serialization including the unicode escapes for
 * & < > = and '. These expected strings are derived from that rule,
 * not from whatever the implementation happens to print, and they pin
 * the byte form both sides sign.
 */
class CanonicalJsonTest {

    private fun canon(text: String): String =
        FeatureVerifier.canonicalBytes(StrictJson.parseObject(text))
            .toString(Charsets.UTF_8)

    @Test
    fun keysAreSortedRecursively() {
        assertEquals("""{"a":"x","b":1}""", canon("""{"b":1,"a":"x"}"""))
        assertEquals(
            """{"a":[{"b":1,"y":2}],"z":{"c":3,"d":4}}""",
            canon("""{"z":{"d":4,"c":3},"a":[{"y":2,"b":1}]}""")
        )
    }

    @Test
    fun gsonHtmlEscapesAreApplied() {
        assertEquals(
            "{\"s\":\"\\u003c\\u0026\\u003e\\u003d\\u0027\"}",
            canon("""{"s":"<&>='"}""")
        )
    }

    @Test
    fun standardEscapesPassThrough() {
        assertEquals(
            """{"s":"a\"b\\c\nd"}""",
            canon("{\"s\":\"a\\\"b\\\\c\\nd\"}")
        )
    }

    @Test
    fun integerExtremesRenderExactly() {
        assertEquals(
            """{"n":9007199254740992}""",
            canon("""{"n":9007199254740992}""")
        )
        assertEquals(
            """{"n":-9007199254740992}""",
            canon("""{"n":-9007199254740992}""")
        )
        assertEquals("""{"n":0}""", canon("""{"n":-0}"""))
    }

    @Test
    fun scalarsAndEmptiesPassThrough() {
        assertEquals(
            """{"a":null,"b":true,"c":[],"d":{}}""",
            canon("""{"d":{},"c":[],"b":true,"a":null}""")
        )
    }

    @Test
    fun nonAsciiIsNotEscaped() {
        assertEquals("""{"s":"café"}""", canon("""{"s":"café"}"""))
    }
}
