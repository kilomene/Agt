package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The v1 capability registry and the two link capabilities: the
 * Phase 0 liveness rules applied exactly, sensitive results, and
 * safe degradation on missing or malformed add-on state.
 */
class CapabilityRegistryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val live = mutableSetOf<Long>()
    private val pidAlive = PidAlive { pid -> pid in live }

    private fun registry(addonInstalled: (String) -> Boolean = { true }) =
        CapabilityRegistry.v1(tmp.root, pidAlive, addonInstalled)

    private fun writeWatch(
        agent: String,
        token: String = "Tok3nABC12",
        bridgePid: Long = 111,
        shellPid: Long = 222,
        cdpOnly: Boolean = false
    ) {
        val dir = File(tmp.root, "playwright/state")
        dir.mkdirs()
        File(dir, "watch-$agent.json").writeText(
            """{"agent":"$agent","token":"$token","watchPort":18788,""" +
                """"cdpPort":9222,"shellPid":$shellPid,"bridgePid":$bridgePid,""" +
                """"startedAt":1700000000,"url":"https://example.invalid/$token",""" +
                """"cdpOnly":$cdpOnly}"""
        )
    }

    private fun writeXfce(
        agent: String,
        token: String = "desk-token-1",
        pid: Long = 333,
        writeSession: Boolean = true
    ) {
        val state = File(tmp.root, "xfce/state")
        File(state, "by-agent").mkdirs()
        File(state, "sessions").mkdirs()
        File(state, "by-agent/$agent.json").writeText("""{"token":"$token"}""")
        if (writeSession) {
            File(state, "sessions/$token.json").writeText(
                """{"agent":"$agent","display":90,"vncPort":5990,""" +
                    """"wsPort":6090,"pid":$pid,"startedAt":1700000000}"""
            )
        }
    }

    // ---- watch.link ----

    @Test
    fun watchLinkLiveSession() {
        writeWatch("instinct")
        live.addAll(listOf(111L, 222L))
        val r = registry().invoke("watch.link", mapOf("agent" to "instinct"))
        val v = r as CapabilityResult.Value
        assertEquals("https://watch-agt.novamail.store/Tok3nABC12", v.text)
        assertTrue(v.sensitive)
    }

    @Test
    fun watchLinkBridgeDeadIsUnavailable() {
        writeWatch("instinct")
        live.add(222L)
        val r = registry().invoke("watch.link", mapOf("agent" to "instinct"))
        assertTrue(r is CapabilityResult.Unavailable)
    }

    @Test
    fun watchLinkShellDeadIsUnavailableUnlessCdpOnly() {
        writeWatch("instinct", cdpOnly = false)
        live.add(111L)
        assertTrue(
            registry().invoke("watch.link", mapOf("agent" to "instinct"))
                is CapabilityResult.Unavailable
        )
        writeWatch("instinct", cdpOnly = true)
        val r = registry().invoke("watch.link", mapOf("agent" to "instinct"))
        assertTrue(r is CapabilityResult.Value)
    }

    @Test
    fun watchLinkMissingOrMalformedStateIsUnavailable() {
        assertTrue(
            registry().invoke("watch.link", mapOf("agent" to "ghost"))
                is CapabilityResult.Unavailable
        )
        val dir = File(tmp.root, "playwright/state")
        dir.mkdirs()
        File(dir, "watch-broken.json").writeText("{not json")
        assertTrue(
            registry().invoke("watch.link", mapOf("agent" to "broken"))
                is CapabilityResult.Unavailable
        )
        // A token with characters that could break the URL or the
        // path is refused, never composed.
        writeWatch("evil", token = "../escape")
        live.addAll(listOf(111L, 222L))
        assertTrue(
            registry().invoke("watch.link", mapOf("agent" to "evil"))
                is CapabilityResult.Unavailable
        )
    }

    @Test
    fun watchLinkBadAgentIsFailure() {
        val r = registry().invoke("watch.link", mapOf("agent" to "Bad Agent!"))
        assertTrue(r is CapabilityResult.Failure)
        val missing = registry().invoke("watch.link", emptyMap())
        assertTrue(missing is CapabilityResult.Failure)
    }

    // ---- xfce.link ----

    @Test
    fun xfceLinkLiveSession() {
        writeXfce("phoenix")
        live.add(333L)
        val r = registry().invoke("xfce.link", mapOf("agent" to "phoenix"))
        val v = r as CapabilityResult.Value
        assertEquals("https://x-agt.novamail.store/desk-token-1", v.text)
        assertTrue(v.sensitive)
    }

    @Test
    fun xfceLinkDeadOrMissingIsUnavailable() {
        writeXfce("phoenix")
        assertTrue(
            registry().invoke("xfce.link", mapOf("agent" to "phoenix"))
                is CapabilityResult.Unavailable
        )
        live.add(333L)
        // A distinct token: reusing phoenix's token would find
        // phoenix's session record, which is exactly what the
        // by-agent indirection is supposed to prevent.
        writeXfce("nova", token = "desk-token-2", writeSession = false)
        assertTrue(
            registry().invoke("xfce.link", mapOf("agent" to "nova"))
                is CapabilityResult.Unavailable
        )
        assertTrue(
            registry().invoke("xfce.link", mapOf("agent" to "ghost"))
                is CapabilityResult.Unavailable
        )
    }

    // ---- registry behaviour ----

    @Test
    fun registrySchemasMatchV1() {
        val reg = registry()
        assertEquals(
            setOf("agent"),
            reg.schemaFor("watch.link")!!.params.keys
        )
        assertEquals(
            setOf("agent"),
            reg.schemaFor("xfce.link")!!.params.keys
        )
        assertNull(reg.schemaFor("shell.run"))
        assertNull(reg.schemaFor("watch.stop"))
    }

    @Test
    fun registryRefusesUnknownCapability() {
        val r = registry().invoke("shell.run", mapOf("command" to "id"))
        assertTrue(r is CapabilityResult.Failure)
    }

    @Test
    fun registryRefusesWhenAddonMissing() {
        writeWatch("instinct")
        live.addAll(listOf(111L, 222L))
        val reg = registry(addonInstalled = { it != "playwright" })
        val r = reg.invoke("watch.link", mapOf("agent" to "instinct"))
        assertTrue(r is CapabilityResult.Unavailable)
    }

    @Test
    fun registryDescriptionsAreLocal() {
        val reg = registry()
        assertTrue(reg.description("watch.link")!!.contains("never stored"))
        assertTrue(reg.description("xfce.link")!!.contains("never stored"))
        assertNull(reg.description("nope"))
    }
}
