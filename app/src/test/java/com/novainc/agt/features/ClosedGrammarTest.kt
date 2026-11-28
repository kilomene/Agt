package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pass B architecture verification (P4.1, P4.2): the capability
 * grammar stays closed. Unknown actions, unknown capabilities and
 * malformed params fail safely at validation; anything constructed
 * directly fails safely at execution; the production registry is
 * exactly the approved read-only set, with no remote HTML, WebView,
 * code, shell or intent capability.
 */
class ClosedGrammarTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun validate(text: String): ValidatedSpec {
        val outcome = FeatureTestSupport.validator().validate(
            FeatureTestSupport.parse(text),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        return (outcome as FeatureValidator.Outcome.Accepted).spec
    }

    private fun feature(id: String = "watch-sessions") = ValidatedFeature(
        id = id, title = "Watch Sessions", icon = "Globe",
        iconWasSubstituted = false, version = 1, minCoreVersion = null,
        requires = FeatureRequires(), nodes = emptyList(),
        hiddenByCoreVersion = false, disabled = false
    )

    @Test
    fun unknownActionTypesAreRejectedAtValidation() {
        for (type in listOf(
            "shell.run", "intent.launch", "html.render", "code.eval",
            "webview.open", "settings.write", "secret.read"
        )) {
            val f = FeatureTestSupport.feature(
                id = "bad-$type",
                nodes = """[{"type":"button","label":"Go","action":{"type":"$type","command":"ls"}}]"""
            )
            val spec = validate(FeatureTestSupport.envelope(1, "[$f]"))
            assertEquals(
                "action $type must be rejected", 0, spec.features.size
            )
            assertEquals(1, spec.rejectedFeatures.size)
        }
    }

    @Test
    fun unknownCapabilitiesAreRejectedAtValidation() {
        val f = FeatureTestSupport.feature(
            nodes = """[
              {"type":"button","label":"Go","action":{"type":"capability.invoke",
                "capability":"shell.exec","params":{}}}
            ]"""
        )
        val spec = validate(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(0, spec.features.size)
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun malformedParamsAreRejectedAtValidation() {
        // watch.link requires the agent param as a slug: a param of
        // the wrong JSON shape (an object without a field key) is
        // malformed and rejects the feature.
        val f = FeatureTestSupport.feature(
            nodes = """[
              {"type":"button","label":"Go","action":{"type":"capability.invoke",
                "capability":"watch.link","params":{"agent":{"bogus":"x"}}}}
            ]"""
        )
        val spec = validate(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(0, spec.features.size)
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun unknownCapabilityFailsSafelyAtExecution() {
        val ex = ActionExecutor(
            CapabilityRegistry(emptyList()),
            object : DeploymentOps {
                override fun exists(id: String) = false
                override fun start(id: String) = ""
                override fun stop(id: String) = ""
                override fun restart(id: String) = ""
                override fun snapshot(id: String) = ""
            },
            ActionLog(File(tmp.root, "log.jsonl"))
        )
        for (id in listOf("shell.exec", "html.render", "intent.launch")) {
            val out = ex.execute(
                feature(),
                FeatureAction.CapabilityInvoke(id, emptyMap()),
                emptyMap()
            )
            assertTrue(
                "$id must fail at execution",
                out is ActionExecutor.Outcome.Failed
            )
        }
    }

    @Test
    fun productionRegistryIsExactlyTheApprovedSet() {
        val v2 = CapabilityRegistry.v2(tmp.root, tmp.root) { true }
        assertEquals("watch.link", v2.capability("watch.link")?.id)
        assertEquals("xfce.link", v2.capability("xfce.link")?.id)
        assertEquals("exit.info", v2.capability("exit.info")?.id)
        // Nothing else exists in the production registry.
        for (id in listOf(
            "shell.exec", "shell.run", "html.render", "webview.open",
            "intent.launch", "code.eval", "secret.read", "settings.write",
            "pairing.set", "signing.use", "agent.admit", "addon.install"
        )) {
            assertNull("registry must not know $id", v2.capability(id))
            assertNull("validator schemas must not know $id", v2.schemaFor(id))
        }
        // Every production capability is read-only in effect: the
        // two link capabilities and exit.info return local state;
        // none is marked sensitive-mutating and exit.info carries
        // no sensitive result.
        assertTrue(v2.capability("exit.info")?.sensitiveResult == false)
        assertNull(v2.capability("exit.info")?.requiredAddon)
    }

    @Test
    fun everyGrammarActionTypeHasExactlyOneExecutorMeaning() {
        // The grammar's action set is the approved eight, no more.
        assertEquals(
            setOf(
                "capability.invoke",
                "deployment.start", "deployment.stop",
                "deployment.restart", "deployment.snapshot",
                "nav.console", "nav.deployment", "url.open"
            ),
            FeatureGrammar.ACTION_TYPES
        )
        // Mutating actions are exactly the four deployment ops.
        assertEquals(
            setOf(
                "deployment.start", "deployment.stop",
                "deployment.restart", "deployment.snapshot"
            ),
            FeatureGrammar.MUTATING_ACTIONS
        )
    }
}
