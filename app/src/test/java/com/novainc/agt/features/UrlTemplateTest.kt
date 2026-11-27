package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * url.open template rules: https only, literal scheme and host,
 * placeholders confined to path and query, no userinfo or fragments,
 * and substitution that percent-encodes values so they cannot change
 * the URL's structure.
 */
class UrlTemplateTest {

    private fun valid(t: String) = assertNull("$t should be valid", UrlTemplate.validate(t))
    private fun invalid(t: String) =
        assertNotNull("$t should be invalid", UrlTemplate.validate(t))

    @Test
    fun validTemplates() {
        valid("https://example.com/")
        valid("https://example.com:8443/path?q=1")
        valid("https://sub.example.co.uk/a/{agent}/b?x={agent}")
        valid("https://192.168.1.10/status")
    }

    @Test
    fun schemeAndHostAreLiteral() {
        invalid("http://example.com/")
        invalid("ftp://example.com/")
        invalid("https://{agent}.example.com/")
        invalid("https://example.com:{port}/")
        invalid("{scheme}://example.com/")
        invalid("example.com/no-scheme")
        invalid("https:///path-only")
    }

    @Test
    fun userinfoFragmentsAndPortsRejected() {
        invalid("https://user@example.com/")
        invalid("https://user:pass@example.com/")
        invalid("https://example.com/path#frag")
        invalid("https://example.com:0/")
        invalid("https://example.com:65536/")
        invalid("https://example.com:99999/")
    }

    @Test
    fun malformedPlaceholdersRejected() {
        invalid("https://example.com/{bad name}")
        invalid("https://example.com/{unclosed")
        invalid("https://example.com/{}")
        invalid("https://example.com/has space")
    }

    @Test
    fun placeholdersListedInOrder() {
        assertEquals(
            listOf("agent", "tab"),
            UrlTemplate.placeholders("https://example.com/{agent}?t={tab}")
        )
        assertTrue(UrlTemplate.usesFields("https://example.com/{agent}"))
    }

    @Test
    fun substitutionEncodesStructureCharacters() {
        val r = UrlTemplate.resolve(
            "https://example.com/u/{agent}",
            mapOf("agent" to "a/b?c#d@e f:g")
        )
        assertNotNull(r)
        assertEquals("https://example.com/u/a%2Fb%3Fc%23d%40e%20f%3Ag", r!!.url)
        assertEquals("example.com", r.host)
    }

    @Test
    fun plainValuesPassThroughUnchanged() {
        val r = UrlTemplate.resolve(
            "https://example.com/u/{agent}",
            mapOf("agent" to "phoenix")
        )
        assertEquals("https://example.com/u/phoenix", r!!.url)
    }

    @Test
    fun missingValueFailsResolution() {
        assertNull(
            UrlTemplate.resolve("https://example.com/u/{agent}", emptyMap())
        )
    }

    @Test
    fun percentEncodingIsUtf8() {
        assertEquals("%C3%A9", UrlTemplate.percentEncode("é"))
        assertEquals("a%20b", UrlTemplate.percentEncode("a b"))
        assertEquals("~-._", UrlTemplate.percentEncode("~-._"))
    }
}
