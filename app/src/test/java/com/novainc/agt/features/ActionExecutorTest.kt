package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The action executor: closed action set, tap-only execution (the
 * counting capability proves nothing runs before execute),
 * confirmation rules, single-flight, and the sensitive-result
 * handling that keeps links out of the action log entirely.
 */
class ActionExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeDeployments(
        val existing: Set<String> = setOf("dep-1")
    ) : DeploymentOps {
        val calls = mutableListOf<String>()
        var startGate: CountDownLatch? = null
        var startEntered: CountDownLatch? = null
        override fun exists(id: String): Boolean = id in existing
        override fun start(id: String): String {
            calls.add("start:$id")
            startEntered?.countDown()
            startGate?.await(5, TimeUnit.SECONDS)
            return "started $id"
        }
        override fun stop(id: String): String {
            calls.add("stop:$id")
            return "stopped $id"
        }
        override fun restart(id: String): String {
            calls.add("restart:$id")
            return "restarted $id"
        }
        override fun snapshot(id: String): String {
            calls.add("snapshot:$id")
            return "snapshot saved"
        }
    }

    private fun feature(id: String = "watch-sessions") = ValidatedFeature(
        id = id,
        title = "Watch Sessions",
        icon = "Globe",
        iconWasSubstituted = false,
        version = 1,
        minCoreVersion = null,
        requires = FeatureRequires(),
        nodes = emptyList(),
        hiddenByCoreVersion = false,
        disabled = false
    )

    private fun newLog(name: String = "log.jsonl") = ActionLog(File(tmp.root, name))

    private fun executor(
        registry: CapabilityRegistry,
        ops: DeploymentOps = FakeDeployments(),
        log: ActionLog = newLog()
    ) = ActionExecutor(registry, ops, log)

    private fun emptyRegistry() = CapabilityRegistry(emptyList())

    // ---- capability.invoke ----

    @Test
    fun capabilityInvokeResolvesLiteralAndFieldParams() {
        val live = mutableSetOf(111L, 222L)
        val dir = File(tmp.root, "playwright/state")
        dir.mkdirs()
        File(dir, "watch-instinct.json").writeText(
            """{"token":"Tok3nABC12","shellPid":222,"bridgePid":111,"cdpOnly":false}"""
        )
        val reg = CapabilityRegistry.v1(tmp.root, PidAlive { it in live })
        val ex = executor(reg)
        val action = FeatureAction.CapabilityInvoke(
            "watch.link",
            mapOf("agent" to ParamValue.FromField("who"))
        )
        val out = ex.execute(feature(), action, mapOf("who" to "instinct"))
        val s = out as ActionExecutor.Outcome.Sensitive
        assertEquals("https://watch-agt.novamail.store/Tok3nABC12", s.value)
    }

    @Test
    fun sensitiveResultNeverReachesTheLog() {
        val live = mutableSetOf(111L, 222L)
        val dir = File(tmp.root, "playwright/state")
        dir.mkdirs()
        File(dir, "watch-instinct.json").writeText(
            """{"token":"Tok3nABC12","shellPid":222,"bridgePid":111,"cdpOnly":false}"""
        )
        val reg = CapabilityRegistry.v1(tmp.root, PidAlive { it in live })
        val log = newLog()
        val ex = executor(reg, log = log)
        val action = FeatureAction.CapabilityInvoke(
            "watch.link",
            mapOf("agent" to ParamValue.Literal("instinct"))
        )
        ex.execute(feature(), action, emptyMap())
        val text = File(tmp.root, "log.jsonl").readText()
        assertFalse(text.contains("Tok3nABC12"))
        assertFalse(text.contains("watch-agt.novamail.store"))
        assertFalse(text.contains(ActionLog.sha256Hex("Tok3nABC12")))
        assertFalse(text.contains("instinct"))
        assertTrue(text.contains(ActionLog.sha256Hex("instinct")))
    }

    @Test
    fun capabilityUnavailableIsAMessageNotAFailure() {
        val reg = CapabilityRegistry.v1(tmp.root, PidAlive { false })
        val ex = executor(reg)
        val action = FeatureAction.CapabilityInvoke(
            "watch.link",
            mapOf("agent" to ParamValue.Literal("ghost"))
        )
        val out = ex.execute(feature(), action, emptyMap())
        assertTrue(out is ActionExecutor.Outcome.Message)
    }

    @Test
    fun unknownCapabilityFails() {
        val ex = executor(emptyRegistry())
        val action = FeatureAction.CapabilityInvoke("shell.run", emptyMap())
        val out = ex.execute(feature(), action, emptyMap())
        assertTrue(out is ActionExecutor.Outcome.Failed)
    }

    @Test
    fun missingFieldValueFails() {
        val reg = CapabilityRegistry.v1(tmp.root, PidAlive { true })
        val ex = executor(reg)
        val action = FeatureAction.CapabilityInvoke(
            "watch.link",
            mapOf("agent" to ParamValue.FromField("who"))
        )
        val out = ex.execute(feature(), action, emptyMap())
        assertTrue(out is ActionExecutor.Outcome.Failed)
    }

    // ---- no execution before an explicit execute() ----

    @Test
    fun nothingExecutesUntilExecuteIsCalled() {
        val invocations = AtomicInteger(0)
        val counting = object : Capability {
            override val id = "counting.cap"
            override val schema = CapabilitySchema(id, emptyMap())
            override val description = "counts invocations"
            override val sensitiveResult = false
            override val requiredAddon: String? = null
            override fun invoke(params: Map<String, String>): CapabilityResult {
                invocations.incrementAndGet()
                return CapabilityResult.Value("ok", sensitive = false)
            }
        }
        val reg = CapabilityRegistry(listOf(counting))
        val ops = FakeDeployments()
        val ex = executor(reg, ops)
        val capAction = FeatureAction.CapabilityInvoke("counting.cap", emptyMap())
        // Everything the render path may do: ask about confirmation,
        // read descriptions, check schemas, check flight state.
        ex.requiresConfirmation(capAction)
        ex.requiresConfirmation(FeatureAction.Deployment("deployment.start", "dep-1"))
        ex.confirmationText(FeatureAction.Deployment("deployment.start", "dep-1"), emptyMap())
        ex.capabilityDescription("counting.cap")
        ex.isRunning("watch-sessions")
        reg.schemaFor("counting.cap")
        assertEquals(0, invocations.get())
        assertTrue(ops.calls.isEmpty())
        ex.execute(feature(), capAction, emptyMap())
        assertEquals(1, invocations.get())
    }

    // ---- deployment actions ----

    @Test
    fun deploymentActionsGoThroughOps() {
        val ops = FakeDeployments()
        val ex = executor(emptyRegistry(), ops)
        val out = ex.execute(
            feature(), FeatureAction.Deployment("deployment.stop", "dep-1"), emptyMap()
        )
        assertEquals("stopped dep-1", (out as ActionExecutor.Outcome.Message).text)
        assertEquals(listOf("stop:dep-1"), ops.calls)
    }

    @Test
    fun deploymentActionOnMissingDeploymentFails() {
        val ops = FakeDeployments()
        val ex = executor(emptyRegistry(), ops)
        val out = ex.execute(
            feature(), FeatureAction.Deployment("deployment.start", "nope"), emptyMap()
        )
        assertTrue(out is ActionExecutor.Outcome.Failed)
        assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun singleFlightBlocksDuplicateExecution() {
        val ops = FakeDeployments()
        ops.startGate = CountDownLatch(1)
        ops.startEntered = CountDownLatch(1)
        val ex = executor(emptyRegistry(), ops)
        val action = FeatureAction.Deployment("deployment.start", "dep-1")
        var first: ActionExecutor.Outcome? = null
        val t = Thread { first = ex.execute(feature(), action, emptyMap()) }
        t.start()
        assertTrue(ops.startEntered!!.await(5, TimeUnit.SECONDS))
        val second = ex.execute(feature(), action, emptyMap())
        assertTrue(second is ActionExecutor.Outcome.Busy)
        ops.startGate!!.countDown()
        t.join(5000)
        assertTrue(first is ActionExecutor.Outcome.Message)
        assertEquals(listOf("start:dep-1"), ops.calls)
    }

    // ---- confirmation rules ----

    @Test
    fun confirmationRules() {
        val ex = executor(emptyRegistry())
        assertTrue(ex.requiresConfirmation(FeatureAction.Deployment("deployment.start", "dep-1")))
        assertTrue(ex.requiresConfirmation(FeatureAction.Deployment("deployment.snapshot", "dep-1")))
        assertFalse(
            ex.requiresConfirmation(
                FeatureAction.CapabilityInvoke("watch.link", emptyMap())
            )
        )
        assertFalse(ex.requiresConfirmation(FeatureAction.NavConsole))
        assertFalse(
            ex.requiresConfirmation(FeatureAction.UrlOpen("https://example.com/status"))
        )
        assertTrue(
            ex.requiresConfirmation(
                FeatureAction.UrlOpen("https://example.com/sessions/{agent}")
            )
        )
    }

    @Test
    fun urlOpenConfirmationShowsResolvedUrlAndHost() {
        val ex = executor(emptyRegistry())
        val action = FeatureAction.UrlOpen("https://example.com/sessions/{agent}")
        val text = ex.confirmationText(action, mapOf("agent" to "a/b c"))
        // The hostile value is percent-encoded: it cannot change the
        // host or the path structure, and the confirmation shows the
        // exact URL that would open.
        assertEquals(
            "Open https://example.com/sessions/a%2Fb%20c in your browser? " +
                "Host: example.com",
            text
        )
    }

    // ---- nav and url.open outcomes ----

    @Test
    fun navActionsReturnNavigateOutcomes() {
        val ex = executor(emptyRegistry())
        val console = ex.execute(feature(), FeatureAction.NavConsole, emptyMap())
        assertEquals(
            NavTarget.Console,
            (console as ActionExecutor.Outcome.Navigate).target
        )
        val dep = ex.execute(
            feature(), FeatureAction.NavDeployment("dep-1"), emptyMap()
        )
        assertEquals(
            NavTarget.DeploymentDetail("dep-1"),
            (dep as ActionExecutor.Outcome.Navigate).target
        )
    }

    @Test
    fun urlOpenResolvesAtExecution() {
        val ex = executor(emptyRegistry())
        val out = ex.execute(
            feature(),
            FeatureAction.UrlOpen("https://example.com/sessions/{agent}"),
            mapOf("agent" to "instinct")
        )
        val open = out as ActionExecutor.Outcome.OpenUrl
        assertEquals("https://example.com/sessions/instinct", open.url)
        assertEquals("example.com", open.host)
    }

    @Test
    fun urlOpenWithMissingFieldFails() {
        val ex = executor(emptyRegistry())
        val out = ex.execute(
            feature(),
            FeatureAction.UrlOpen("https://example.com/sessions/{agent}"),
            emptyMap()
        )
        assertTrue(out is ActionExecutor.Outcome.Failed)
    }
}
