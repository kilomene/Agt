package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirebaseHostNodeTest {
    @Test
    fun combinedHostNodeCarriesAllThreeSignals() {
        val signals = FirebaseLeg.parseHostNode(
            """{"online":true,"wake":12345,""" +
                """"alert":{"at":99,"title":"Hi","message":"There","kind":"alert"},""" +
                """"feature":{"version":7,"sha256":"abc"}}"""
        )
        assertEquals(12345L, signals?.wakeAt)
        assertEquals(99L, signals?.alert?.at)
        assertEquals("Hi", signals?.alert?.title)
        assertEquals(7L, signals?.featureVersion)
    }

    @Test
    fun darkSignalRangeLeavesTelemetryOnServer() {
        val url = FirebaseLeg.darkSignalRangeUrl(
            "https://example.invalid", "device1", "token1"
        )
        assertTrue(url.contains("/agt/hosts/device1.json"))
        assertTrue(url.contains("orderBy=%22%24key%22"))
        assertTrue(url.contains("startAt=%22alert%22"))
        assertTrue(url.contains("endAt=%22feature%22"))
        // The range answer shape parses through the same
        // signal parser, alert and feature only.
        val signals = FirebaseLeg.parseHostNode(
            "{\"alert\":{\"at\":5,\"title\":\"T\"," +
                "\"message\":\"M\"},\"feature\":{\"version\":9}}"
        )
        assertEquals(5L, signals?.alert?.at)
        assertEquals(9L, signals?.featureVersion)
        assertNull(signals?.wakeAt)
    }

    @Test
    fun wakeObjectShapeAndMalformedNodesAreSafe() {
        assertEquals(
            555L,
            FirebaseLeg.parseHostNode("""{"wake":{"at":555}}""")?.wakeAt
        )
        assertNull(FirebaseLeg.parseHostNode("null"))
        assertNull(FirebaseLeg.parseHostNode(""))
        assertNull(FirebaseLeg.parseHostNode("not json"))
        val empty = FirebaseLeg.parseHostNode("""{"online":true}""")
        assertNull(empty?.wakeAt)
        assertNull(empty?.alert)
        assertNull(empty?.featureVersion)
    }
}
