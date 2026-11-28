package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Cross-agent link binding (remediation P0.3/P0.4, in-repo part):
 * the Tom and Jerry scenario for watch.link and xfce.link. A link
 * token is bound to one agent; an agent-facing request through
 * invokeForRequester can only ever resolve the requester's own
 * link, and a state record naming a different agent than the one
 * it was read for is refused on every path.
 */
class CapabilityRegistryCrossAgentTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val live = mutableSetOf<Long>()
    private val pidAlive = PidAlive { pid -> pid in live }

    private fun registry() = CapabilityRegistry.v1(tmp.root, pidAlive) { true }

    private fun writeWatch(
        agent: String,
        recordAgent: String = agent,
        token: String,
        bridgePid: Long,
        shellPid: Long
    ) {
        val dir = File(tmp.root, "playwright/state")
        dir.mkdirs()
        File(dir, "watch-$agent.json").writeText(
            """{"agent":"$recordAgent","token":"$token",""" +
                """"shellPid":$shellPid,"bridgePid":$bridgePid,"cdpOnly":false}"""
        )
    }

    private fun writeXfce(
        agent: String,
        token: String,
        pid: Long,
        sessionAgent: String = agent,
        byAgentField: String? = null
    ) {
        val state = File(tmp.root, "xfce/state")
        File(state, "by-agent").mkdirs()
        File(state, "sessions").mkdirs()
        val byAgentJson = if (byAgentField == null) {
            """{"token":"$token"}"""
        } else {
            """{"agent":"$byAgentField","token":"$token"}"""
        }
        File(state, "by-agent/$agent.json").writeText(byAgentJson)
        File(state, "sessions/$token.json").writeText(
            """{"agent":"$sessionAgent","pid":$pid,"startedAt":1700000000}"""
        )
    }

    // ---- watch.link ----

    @Test
    fun watchLinkRequesterNamingAnotherAgentIsRefused() {
        writeWatch("tom", token = "TomToken1", bridgePid = 111, shellPid = 222)
        live.addAll(listOf(111L, 222L))
        val r = registry().invokeForRequester(
            "watch.link", mapOf("agent" to "tom"), requesterAgentId = "jerry"
        )
        assertTrue(r is CapabilityResult.Failure)
    }

    @Test
    fun watchLinkRequesterWithNoRecordGetsUnavailableNotOtherAgentsLink() {
        writeWatch("tom", token = "TomToken1", bridgePid = 111, shellPid = 222)
        live.addAll(listOf(111L, 222L))
        // Jerry names himself; he has no watch record. The answer
        // is Unavailable, never Tom's live link.
        val r = registry().invokeForRequester(
            "watch.link", mapOf("agent" to "jerry"), requesterAgentId = "jerry"
        )
        assertTrue(r is CapabilityResult.Unavailable)
    }

    @Test
    fun watchLinkMatchingRequesterStillReturnsOwnLink() {
        writeWatch("tom", token = "TomToken1", bridgePid = 111, shellPid = 222)
        writeWatch("jerry", token = "JerryToken9", bridgePid = 113, shellPid = 224)
        live.addAll(listOf(111L, 222L, 113L, 224L))
        val r = registry().invokeForRequester(
            "watch.link", mapOf("agent" to "jerry"), requesterAgentId = "jerry"
        )
        val v = r as CapabilityResult.Value
        assertEquals("https://watch-agt.novamail.store/JerryToken9", v.text)
        assertTrue(v.sensitive)
    }

    @Test
    fun watchLinkRecordNamingDifferentAgentIsRefused() {
        // The file sits under Jerry's name but its agent field
        // names Tom: the record does not belong to the agent it
        // was read for, so it is refused on both invoke paths.
        writeWatch(
            "jerry", recordAgent = "tom",
            token = "TomToken1", bridgePid = 111, shellPid = 222
        )
        live.addAll(listOf(111L, 222L))
        assertTrue(
            registry().invoke("watch.link", mapOf("agent" to "jerry"))
                is CapabilityResult.Failure
        )
        assertTrue(
            registry().invokeForRequester(
                "watch.link", mapOf("agent" to "jerry"), requesterAgentId = "jerry"
            ) is CapabilityResult.Failure
        )
    }

    @Test
    fun watchLinkBlankOrInvalidRequesterIsRefused() {
        writeWatch("tom", token = "TomToken1", bridgePid = 111, shellPid = 222)
        live.addAll(listOf(111L, 222L))
        assertTrue(
            registry().invokeForRequester(
                "watch.link", mapOf("agent" to "tom"), requesterAgentId = ""
            ) is CapabilityResult.Failure
        )
        assertTrue(
            registry().invokeForRequester(
                "watch.link", mapOf("agent" to "tom"), requesterAgentId = "Bad Agent!"
            ) is CapabilityResult.Failure
        )
    }

    // ---- xfce.link ----

    @Test
    fun xfceLinkRequesterNamingAnotherAgentIsRefused() {
        writeXfce("tom", token = "tom-desk-1", pid = 333)
        live.add(333L)
        val r = registry().invokeForRequester(
            "xfce.link", mapOf("agent" to "tom"), requesterAgentId = "jerry"
        )
        assertTrue(r is CapabilityResult.Failure)
    }

    @Test
    fun xfceLinkSessionRecordNamingDifferentAgentIsRefused() {
        // Jerry's by-agent record points at a token whose session
        // record names Tom: the token belongs to a different
        // agent and is refused, even for Jerry naming himself.
        writeXfce("jerry", token = "shared-desk-1", pid = 333, sessionAgent = "tom")
        live.add(333L)
        assertTrue(
            registry().invokeForRequester(
                "xfce.link", mapOf("agent" to "jerry"), requesterAgentId = "jerry"
            ) is CapabilityResult.Failure
        )
        assertTrue(
            registry().invoke("xfce.link", mapOf("agent" to "jerry"))
                is CapabilityResult.Failure
        )
    }

    @Test
    fun xfceLinkByAgentRecordNamingDifferentAgentIsRefused() {
        writeXfce(
            "jerry", token = "jerry-desk-1", pid = 333,
            sessionAgent = "jerry", byAgentField = "tom"
        )
        live.add(333L)
        assertTrue(
            registry().invoke("xfce.link", mapOf("agent" to "jerry"))
                is CapabilityResult.Failure
        )
    }

    @Test
    fun xfceLinkRequesterWithNoRecordGetsUnavailableNotOtherAgentsLink() {
        writeXfce("tom", token = "tom-desk-1", pid = 333)
        live.add(333L)
        val r = registry().invokeForRequester(
            "xfce.link", mapOf("agent" to "jerry"), requesterAgentId = "jerry"
        )
        assertTrue(r is CapabilityResult.Unavailable)
    }

    @Test
    fun xfceLinkMatchingRequesterStillReturnsOwnLink() {
        writeXfce("tom", token = "tom-desk-1", pid = 333)
        writeXfce("jerry", token = "jerry-desk-1", pid = 444)
        live.addAll(listOf(333L, 444L))
        val r = registry().invokeForRequester(
            "xfce.link", mapOf("agent" to "jerry"), requesterAgentId = "jerry"
        )
        val v = r as CapabilityResult.Value
        assertEquals("https://x-agt.novamail.store/jerry-desk-1", v.text)
        assertTrue(v.sensitive)
    }
}
