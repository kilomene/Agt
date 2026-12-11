package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
