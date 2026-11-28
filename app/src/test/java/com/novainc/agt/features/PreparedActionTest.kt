package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * P1.2 and P1.3: the immutable prepared action and execution-time
 * revalidation. A prepared action executes only its resolved
 * snapshot, and only while the currently active spec still
 * contains the owner, does not disable it, and still authorizes
 * an action with the same fingerprint.
 */
class PreparedActionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A capability that records exactly what it was invoked with. */
    private class CapturingCapability(
        override val sensitiveResult: Boolean = false
    ) : Capability {
        override val id = "capture.cap"
        override val schema = CapabilitySchema(
            id, mapOf("agent" to ParamSchema("slug", required = true))
        )
        override val description = "captures its params"
        override val requiredAddon: String? = null
        val invocations = mutableListOf<Map<String, String>>()
        override fun invoke(params: Map<String, String>): CapabilityResult {
            invocations.add(params)
            return CapabilityResult.Value("captured", sensitive = sensitiveResult)
        }
    }

    private class FakeDeployments : DeploymentOps {
        val calls = mutableListOf<String>()
        override fun exists(id: String): Boolean = id == "dep-1"
        override fun start(id: String): String {
            calls.add("start:$id"); return "started $id"
        }
        override fun stop(id: String): String {
            calls.add("stop:$id"); return "stopped $id"
        }
        override fun restart(id: String): String {
            calls.add("restart:$id"); return "restarted $id"
        }
        override fun snapshot(id: String): String {
            calls.add("snapshot:$id"); return "snapshot saved"
        }
    }

    private fun executor(
        cap: CapturingCapability,
        ops: DeploymentOps = FakeDeployments()
    ) = ActionExecutor(
        CapabilityRegistry(listOf(cap)),
        ops,
        ActionLog(File(tmp.root, "log-${System.nanoTime()}.jsonl"))
    )

    private val capAction = FeatureAction.CapabilityInvoke(
        "capture.cap",
        mapOf("agent" to ParamValue.FromField("who"))
    )

    private fun feature(
        action: FeatureAction,
        disabled: Boolean = false
    ) = ValidatedFeature(
        id = "watch-sessions",
        title = "Watch Sessions",
        icon = "Globe",
        iconWasSubstituted = false,
        version = 1,
        minCoreVersion = null,
        requires = FeatureRequires(),
        nodes = listOf(
            FeatureNode.Field("who", "Who", "slug", null),
            FeatureNode.Button("Go", null, action)
        ),
        hiddenByCoreVersion = false,
        disabled = disabled
    )

    private fun spec(
        version: Long,
        features: List<ValidatedFeature> = emptyList(),
        shell: ValidatedShell? = null
    ) = ValidatedSpec(
        specFormat = 2,
        specVersion = version,
        deviceId = FeatureTestSupport.DEVICE,
        issuedAt = null,
        minCoreVersion = 1,
        rollbackOf = null,
        disabledIds = emptySet(),
        features = features,
        rejectedFeatures = emptyList(),
        nodeNotes = emptyList(),
        shell = shell
    )

    // ---- P1.2: the snapshot is what runs ----

    @Test
    fun preparedCapabilityExecutesSnapshotNotLiveFields() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val liveFields = mutableMapOf("who" to "instinct")
        val prepared = ex.prepare(feature(capAction), 5, capAction, liveFields)
        assertNotNull(prepared)
        // The field changes after preparation, as it can under an
        // open confirmation card in the old code.
        liveFields["who"] = "someone-else"
        val current = spec(5, listOf(feature(capAction)))
        val out = ex.executePrepared(prepared!!) { current }
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(listOf(mapOf("agent" to "instinct")), cap.invocations)
        assertEquals(mapOf("agent" to "instinct"), prepared.resolvedParams)
        assertEquals(5L, prepared.specVersion)
        assertEquals("watch-sessions", prepared.featureId)
    }

    @Test
    fun preparedUrlConfirmationTextAndExecutedUrlAreTheSame() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val action = FeatureAction.UrlOpen("https://example.com/sessions/{agent}")
        val f = feature(action)
        val prepared = ex.prepare(
            f, 5, action, mapOf("agent" to "instinct")
        )
        assertNotNull(prepared)
        assertEquals(
            "Open https://example.com/sessions/instinct in your browser? " +
                "Host: example.com",
            prepared!!.confirmationText
        )
        assertEquals(prepared.confirmationText, ex.confirmationText(action, mapOf("agent" to "instinct")))
        val out = ex.executePrepared(prepared) { spec(5, listOf(f)) }
        val open = out as ActionExecutor.Outcome.OpenUrl
        assertEquals("https://example.com/sessions/instinct", open.url)
        assertEquals(prepared.resolvedUrl, open.url)
    }

    @Test
    fun prepareReturnsNullWhenAFieldValueIsMissing() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        assertNull(ex.prepare(feature(capAction), 5, capAction, emptyMap()))
        assertNull(
            ex.prepare(
                feature(FeatureAction.UrlOpen("https://example.com/{agent}")),
                5,
                FeatureAction.UrlOpen("https://example.com/{agent}"),
                emptyMap()
            )
        )
        assertTrue(cap.invocations.isEmpty())
    }

    @Test
    fun preparedDeploymentActionRunsThroughOps() {
        val cap = CapturingCapability()
        val ops = FakeDeployments()
        val ex = executor(cap, ops)
        val action = FeatureAction.Deployment("deployment.stop", "dep-1")
        val f = feature(action)
        val prepared = ex.prepare(f, 5, action, emptyMap())
        assertNotNull(prepared)
        assertEquals(
            "Stop deployment dep-1?", prepared!!.confirmationText
        )
        val out = ex.executePrepared(prepared) { spec(5, listOf(f)) }
        assertEquals(
            "stopped dep-1", (out as ActionExecutor.Outcome.Message).text
        )
        assertEquals(listOf("stop:dep-1"), ops.calls)
    }

    @Test
    fun sensitiveCapabilityRequiresConfirmation() {
        val sensitiveCap = CapturingCapability(sensitiveResult = true)
        val plainCap = CapturingCapability(sensitiveResult = false)
        assertTrue(
            executor(sensitiveCap).requiresConfirmation(capAction)
        )
        assertFalse(executor(plainCap).requiresConfirmation(capAction))
    }

    // ---- P1.3: revalidation at execution time ----

    @Test
    fun featureRemovedBeforeExecutionRevokes() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val prepared = ex.prepare(
            feature(capAction), 5, capAction, mapOf("who" to "instinct")
        )!!
        val out = ex.executePrepared(prepared) { spec(6, emptyList()) }
        val failed = out as ActionExecutor.Outcome.Failed
        assertEquals(ActionExecutor.REVOKED_MESSAGE, failed.reason)
        assertTrue(cap.invocations.isEmpty())
    }

    @Test
    fun featureDisabledBeforeExecutionRevokes() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val prepared = ex.prepare(
            feature(capAction), 5, capAction, mapOf("who" to "instinct")
        )!!
        val out = ex.executePrepared(prepared) {
            spec(6, listOf(feature(capAction, disabled = true)))
        }
        assertTrue(out is ActionExecutor.Outcome.Failed)
        assertTrue(cap.invocations.isEmpty())
    }

    @Test
    fun actionParamsChangedBeforeExecutionRevokes() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val prepared = ex.prepare(
            feature(capAction), 5, capAction, mapOf("who" to "instinct")
        )!!
        val changed = FeatureAction.CapabilityInvoke(
            "capture.cap",
            mapOf("agent" to ParamValue.Literal("other-agent"))
        )
        val out = ex.executePrepared(prepared) {
            spec(6, listOf(feature(changed)))
        }
        assertTrue(out is ActionExecutor.Outcome.Failed)
        assertTrue(cap.invocations.isEmpty())
    }

    @Test
    fun identicalActionUnderNewerSpecStillExecutes() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val prepared = ex.prepare(
            feature(capAction), 5, capAction, mapOf("who" to "instinct")
        )!!
        // Version rolled forward; the action is byte-identical, so
        // the fingerprint revalidation path authorizes it.
        val out = ex.executePrepared(prepared) {
            spec(9, listOf(feature(capAction)))
        }
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(1, cap.invocations.size)
    }

    @Test
    fun noActiveSpecRevokes() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val prepared = ex.prepare(
            feature(capAction), 5, capAction, mapOf("who" to "instinct")
        )!!
        val out = ex.executePrepared(prepared) { null }
        assertTrue(out is ActionExecutor.Outcome.Failed)
        assertTrue(cap.invocations.isEmpty())
    }

    // ---- P1.3: shell screens carry a real spec version ----

    @Test
    fun screenOwnerCarriesSpecVersionAndRevalidates() {
        val cap = CapturingCapability()
        val ex = executor(cap)
        val screen = ShellScreen(
            "panel", "Panel",
            listOf(FeatureNode.Button("Go", null, capAction))
        )
        val shell = ValidatedShell(
            tabs = listOf(
                ShellTab(TabDest.Native("home"), "Host", "Home", false)
            ),
            screens = mapOf("panel" to screen)
        )
        val active = spec(7, shell = shell)
        val owner = screenOwnerFeature(active, screen)
        assertEquals("screen:panel", owner.id)
        assertEquals(7L, owner.version)
        val prepared = ex.prepare(owner, owner.version, capAction, mapOf("who" to "instinct"))
        assertNotNull(prepared)
        assertEquals(7L, prepared!!.specVersion)
        val out = ex.executePrepared(prepared) { active }
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(1, cap.invocations.size)
        // The screen vanishes in the next spec: revoked.
        val prepared2 = ex.prepare(owner, owner.version, capAction, mapOf("who" to "instinct"))!!
        val out2 = ex.executePrepared(prepared2) { spec(8, shell = null) }
        assertTrue(out2 is ActionExecutor.Outcome.Failed)
        assertEquals(1, cap.invocations.size)
    }
}
