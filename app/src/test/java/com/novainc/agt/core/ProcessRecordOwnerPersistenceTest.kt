package com.novainc.agt.core

import com.google.gson.Gson
import com.novainc.agt.agent.AgentOwnership
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Persistence for the ProcessRecord owner (remediation P0.7): the
 * owner survives a Gson round trip, and a row written before the
 * field existed loads with a null owner that every read treats as
 * the phone owner, never as any agent.
 */
class ProcessRecordOwnerPersistenceTest {

    private val gson = Gson()

    @Test
    fun ownerSurvivesTheRoundTrip() {
        val record = ProcessRecord(
            id = "dep-1", deploymentId = "dep-1", name = "site",
            command = "python3 -m http.server 8080", pid = 4242,
            startedAt = 1_700_000_000_000L, owner = "tom"
        )
        val back = gson.fromJson(gson.toJson(record), ProcessRecord::class.java)
        assertEquals("tom", AgentOwnership.ownerOf(back))
        assertEquals(4242L, back.pid)
        assertEquals(1_700_000_000_000L, back.startedAt)
    }

    @Test
    fun oldFormatRowWithoutOwnerReadsAsPhoneOwner() {
        val oldJson = """{"id":"dep-1","deploymentId":"dep-1","name":"site",""" +
            """"command":"true","pid":7,"startedAt":99,"restarts":0,""" +
            """"status":"running","logPath":"/x/log.txt"}"""
        val back = gson.fromJson(oldJson, ProcessRecord::class.java)
        assertEquals("", AgentOwnership.ownerOf(back))
    }
}
