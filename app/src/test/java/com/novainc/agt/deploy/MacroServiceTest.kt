package com.novainc.agt.deploy

import com.novainc.agt.core.AgentKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Macro operations (deploy platform, item 31): the logic the
 * macro jobs on the signed job plane run. Define and delete
 * are gated in JobEngine at the main agent level; run and
 * list carry the ownership gate here, so a missing macro and
 * another agent's macro answer identically. Runs go through
 * a fake executor: success and failure both report their real
 * shape, a second run refuses while one is in flight, and a
 * command that cannot start is reported plainly, in the
 * outcome and in the run log.
 */
class MacroServiceTest {

    private val mainId = "phoenix"
    private val mainRole = AgentKey.ROLE_MAIN
    private val agentId = "agent-7"
    private val agentRole = AgentKey.ROLE_AGENT

    /** In-memory storage, run logs and execution, the watcher
     * pattern: the service runs against these exactly as the
     * runtime runs it against the store and the native layer. */
    private class Rig {
        var macros: List<Macro> = emptyList()
        val runLogs = mutableMapOf<String, StringBuilder>()
        val deletedLogs = mutableListOf<String>()
        var executor: (String) -> MacroRunResult =
            { MacroRunResult(0, "ok\n", "") }
        val service = MacroService(
            loadMacros = { macros },
            saveMacros = { macros = it },
            executor = { command -> executor(command) },
            appendRunLog = { id, text ->
                runLogs.getOrPut(id) { StringBuilder() }.append(text)
            },
            deleteRunLog = { id ->
                deletedLogs += id
                runLogs.remove(id)
            }
        )

        fun logOf(macro: Macro): String = runLogs[macro.id]?.toString() ?: ""

        fun defineLights(): Macro {
            val outcome = service.define(
                "Lights", "Bolt", "echo on", "phoenix", now = 100L
            )
            return (outcome as MacroOutcome.Done).macro
        }
    }

    private fun refused(outcome: MacroOutcome): String = when (outcome) {
        is MacroOutcome.Refused -> outcome.reason
        else -> throw AssertionError("expected Refused, got $outcome")
    }

    private fun runRefused(outcome: MacroRunOutcome): String = when (outcome) {
        is MacroRunOutcome.Refused -> outcome.reason
        else -> throw AssertionError("expected Refused, got $outcome")
    }

    // ---- define ------------------------------------------------

    @Test fun defineLandsWithTheSignerAsCreator() {
        val rig = Rig()
        val macro = rig.defineLights()
        assertEquals("Lights", macro.name)
        assertEquals("Bolt", Macros.storedIcon(macro))
        assertEquals("echo on", Macros.storedCommand(macro))
        assertEquals("phoenix", Macros.storedCreatedBy(macro))
        assertEquals(100L, macro.createdAt)
        assertEquals(1, rig.macros.size)
    }

    @Test fun defineRefusesBadDefinitionsWhole() {
        val rig = Rig()
        assertEquals(
            "bad macro name",
            refused(rig.service.define("has space", "Bolt", "echo", mainId))
        )
        assertEquals(
            "unknown icon",
            refused(rig.service.define("Lights", "Rocket", "echo", mainId))
        )
        assertEquals(
            "command missing",
            refused(rig.service.define("Lights", "Bolt", "", mainId))
        )
        assertEquals(
            "command too long",
            refused(
                rig.service.define(
                    "Lights", "Bolt",
                    "x".repeat(Macros.MAX_COMMAND_LENGTH + 1), mainId
                )
            )
        )
        assertTrue(rig.macros.isEmpty())
    }

    @Test fun redefineKeepsIdentityAndMovesTheStamp() {
        val rig = Rig()
        val first = rig.defineLights()
        val outcome = rig.service.define(
            "Lights", "Flame", "echo off", mainId, now = 300L
        )
        val second = (outcome as MacroOutcome.Done).macro
        assertEquals(first.id, second.id)
        assertEquals(100L, second.createdAt)
        assertEquals(300L, Macros.storedUpdatedAt(second))
        assertEquals("echo off", Macros.storedCommand(second))
        assertEquals(1, rig.macros.size)
    }

    // ---- list, the ownership gate ------------------------------

    @Test fun listShowsTheMainAgentEveryMacro() {
        val rig = Rig()
        rig.defineLights()
        rig.service.define("AgentOwn", "Play", "echo a", agentId, now = 100L)
        val listed = (rig.service.list(mainId, mainRole)
            as MacroOutcome.Listed).macros
        assertEquals(2, listed.size)
    }

    @Test fun listShowsAnAgentOnlyItsOwn() {
        val rig = Rig()
        rig.defineLights()
        rig.service.define("AgentOwn", "Play", "echo a", agentId, now = 100L)
        // A phone owner macro (no creator) is not an agent's.
        rig.macros = rig.macros + Macro(
            id = "phone1", name = "PhoneOwn", icon = "Home",
            command = "echo p", createdBy = "", createdAt = 1L
        )
        val listed = (rig.service.list(agentId, agentRole)
            as MacroOutcome.Listed).macros
        assertEquals(listOf("AgentOwn"), listed.map { it.name })
    }

    // ---- run semantics ------------------------------------------

    @Test fun runReportsExitCodeAndOutputTail() {
        val rig = Rig()
        val macro = rig.defineLights()
        rig.executor = { MacroRunResult(0, "lights on\n", "") }
        val outcome = rig.service.run("Lights", mainId, mainRole, now = 500L)
        val ran = outcome as MacroRunOutcome.Ran
        assertEquals(0, ran.exitCode)
        assertEquals("lights on\n", ran.tail)
        val log = rig.logOf(macro)
        assertTrue(log.contains("macro run at 500 by phoenix: echo on"))
        assertTrue(log.contains("lights on"))
        assertTrue(log.contains("exit code 0"))
        assertFalse(rig.service.isRunning(macro.id))
    }

    @Test fun runReportsAFailingCommandsRealExitCode() {
        val rig = Rig()
        rig.defineLights()
        rig.executor = { MacroRunResult(3, "", "boom\n") }
        val outcome = rig.service.run("Lights", mainId, mainRole)
        val ran = outcome as MacroRunOutcome.Ran
        assertEquals(3, ran.exitCode)
        assertTrue(ran.tail.contains("boom"))
    }

    @Test fun runTailIsCapped() {
        val rig = Rig()
        rig.defineLights()
        rig.executor = { MacroRunResult(0, "x".repeat(5000), "") }
        val outcome = rig.service.run("Lights", mainId, mainRole)
        val ran = outcome as MacroRunOutcome.Ran
        assertEquals(MacroService.TAIL_CHARS, ran.tail.length)
    }

    @Test fun runOfMissingAndForeignMacrosAnswerIdentically() {
        val rig = Rig()
        rig.defineLights()
        assertEquals(
            "no such macro",
            runRefused(rig.service.run("Nope", mainId, mainRole))
        )
        // Lights belongs to the main agent; an admitted agent
        // gets the same answer as for a macro that does not
        // exist.
        assertEquals(
            "no such macro",
            runRefused(rig.service.run("Lights", agentId, agentRole))
        )
    }

    @Test fun secondRunRefusesWhileTheFirstIsRunning() {
        val rig = Rig()
        val macro = rig.defineLights()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        rig.executor = {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            MacroRunResult(0, "done\n", "")
        }
        var first: MacroRunOutcome? = null
        val thread = Thread {
            first = rig.service.run("Lights", mainId, mainRole)
        }
        thread.start()
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertTrue(rig.service.isRunning(macro.id))
        assertEquals(
            "macro already running",
            runRefused(rig.service.run("Lights", mainId, mainRole))
        )
        release.countDown()
        thread.join(10_000)
        assertTrue(first is MacroRunOutcome.Ran)
        assertFalse(rig.service.isRunning(macro.id))
        // And the button is free again afterwards.
        rig.executor = { MacroRunResult(0, "again\n", "") }
        assertTrue(
            rig.service.run("Lights", mainId, mainRole)
                is MacroRunOutcome.Ran
        )
    }

    @Test fun aCommandThatCannotStartIsReportedPlainly() {
        val rig = Rig()
        val macro = rig.defineLights()
        rig.executor = { throw RuntimeException("bash missing") }
        val outcome = rig.service.run("Lights", mainId, mainRole, now = 700L)
        val failed = outcome as MacroRunOutcome.StartFailed
        assertTrue(failed.reason.contains("could not start"))
        assertTrue(failed.reason.contains("bash missing"))
        assertTrue(rig.logOf(macro).contains("could not start"))
        assertFalse(rig.service.isRunning(macro.id))
    }

    // ---- delete --------------------------------------------------

    @Test fun deleteRemovesTheRecordAndItsRunLog() {
        val rig = Rig()
        val macro = rig.defineLights()
        rig.service.run("Lights", mainId, mainRole)
        assertTrue(rig.logOf(macro).isNotEmpty())
        val outcome = rig.service.delete("Lights")
        assertTrue(outcome is MacroOutcome.Done)
        assertTrue(rig.macros.isEmpty())
        assertEquals(listOf(macro.id), rig.deletedLogs)
        assertEquals("", rig.logOf(macro))
    }

    @Test fun deleteOfAMissingMacroRefuses() {
        val rig = Rig()
        assertEquals("no such macro", refused(rig.service.delete("Nope")))
    }

    @Test fun deleteRefusesWhileARunIsInFlight() {
        val rig = Rig()
        rig.defineLights()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        rig.executor = {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            MacroRunResult(0, "", "")
        }
        val thread = Thread { rig.service.run("Lights", mainId, mainRole) }
        thread.start()
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertEquals("macro is running", refused(rig.service.delete("Lights")))
        assertEquals(1, rig.macros.size)
        release.countDown()
        thread.join(10_000)
        // Once the run settles, the delete lands.
        assertTrue(rig.service.delete("Lights") is MacroOutcome.Done)
    }
}
