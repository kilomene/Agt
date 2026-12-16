package com.novainc.agt.agent

import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.Deployment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLogAccessTest {
    private fun deployment(id: String, owner: String) = Deployment(
        id = id, name = id, kind = "command", source = "",
        command = "run", workdir = "/tmp", owner = owner
    )

    private val all = listOf(
        deployment("instinct-app", "instinct"),
        deployment("phoenix-app", "phoenix"),
        deployment("phone-app", "")
    )

    @Test
    fun ownListOnlyPeerAndPhoneHidden() {
        val mine = AgentLogAccess.visible(
            "instinct", AgentKey.ROLE_AGENT, all
        )
        assertEquals(listOf("instinct-app"), mine.map { it.id })
    }

    @Test
    fun mainSeesAllUnknownSeesNone() {
        assertEquals(
            3,
            AgentLogAccess.visible(
                "phoenix", AgentKey.ROLE_MAIN, all
            ).size
        )
        assertTrue(
            AgentLogAccess.visible("", AgentKey.ROLE_AGENT, all)
                .isEmpty()
        )
        assertTrue(
            AgentLogAccess.visible("instinct", "bogus", all)
                .isEmpty()
        )
    }

    @Test
    fun ownSecretCompleteInLogPagePeerRefused() {
        val fake = "fake-own-secret-value"
        val log = "start\nMY_KEY=$fake\nend\n"
        val page = AgentLogAccess.page(log, 0, 0)
        assertEquals(log, page.text)
        assertTrue(page.text.contains(fake))
        assertFalse(
            AgentOwnership.canAccess(
                "jerry", AgentKey.ROLE_AGENT, all[0]
            )
        )
        assertTrue(
            AgentOwnership.canAccess(
                "instinct", AgentKey.ROLE_AGENT, all[0]
            )
        )
        assertTrue(
            AgentOwnership.canAccess(
                "phoenix", AgentKey.ROLE_MAIN, all[0]
            )
        )
    }

    @Test
    fun liveTailOwnSecretLineCompletePeerRefused() {
        val fake = "fake-live-secret"
        val log = "old\nboot\nTOKEN=$fake\nready\n"
        val tail = AgentLogAccess.tail(log, 2)
        assertEquals("TOKEN=$fake\nready\n", tail.text)
        assertEquals(log.length, tail.followOffsetForTest())
        assertFalse(
            AgentOwnership.canAccess(
                "jerry", AgentKey.ROLE_AGENT, all[0]
            )
        )
    }

    @Test
    fun pagingReconstructsCompleteLog() {
        val log = "0123456789"
        val first = AgentLogAccess.page(log, 0, 4)
        val second = AgentLogAccess.page(log, first.nextOffset, 4)
        val third = AgentLogAccess.page(log, second.nextOffset, 4)
        assertEquals(log, first.text + second.text + third.text)
        assertEquals(-1, third.nextOffset)
        assertEquals(10, third.totalChars)
    }
}

private fun AgentLogAccess.Page.followOffsetForTest(): Int = totalChars
