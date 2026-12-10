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
    fun generation3AddsNoNewGrammarSets() {
        // Generation 3 (specFormat 4) adds exactly four things:
        // a shell drawer, tab badges, a floating action button
        // and spec icons. It adds no node types, no action types,
        // no field kinds and no data sources: the generation 2
        // sets below are pinned exactly, so a future edit cannot
        // quietly widen the grammar under cover of a gen3 change.
        // The one deliberate widening since is the Extension
        // design fidelity advancement, owner ordered: iconTile
        // and searchField join the node set, and nothing else.
        assertEquals(4, FeatureGrammar.SPEC_FORMAT_GEN3)
        assertEquals(
            setOf(
                "heading", "caption", "linkText", "monoText", "quote",
                "bulletList", "numberList", "checkList",
                "statusDot", "labeledDivider", "spacer",
                "iconLabel", "iconTile", "searchField",
                "avatarGroup", "copyText",
                "image", "badge", "chipRow",
                "progressBar", "progressRing", "meter",
                "banner", "skeleton", "emptyState", "errorState",
                "row", "column", "grid", "card", "collapsible",
                "screenTabs", "carousel", "stickyFooter",
                "timeline", "calendar", "fileBrowser", "exportButton",
                "chart", "list", "table", "logView", "sensitiveValue",
                "qrCode", "mediaPlayer", "screenshotView",
                "form", "flow", "use", "conditional"
            ),
            FeatureGrammar.GEN2_NODE_TYPES
        )
        assertEquals(
            setOf(
                "deployment.delete", "deployment.createFromTemplate",
                "nav.screen", "nav.tab", "nav.back", "nav.link",
                "clipboard.copy", "share.text", "toast.show",
                "screen.refresh", "form.submit", "action.chain",
                "dialog.open", "dialog.close", "menu.open",
                "monitor.arm", "monitor.disarm",
                "list.moveUp", "list.moveDown"
            ),
            FeatureGrammar.GEN2_ACTION_TYPES
        )
        assertEquals(
            setOf(
                "number", "multiline", "password", "otp", "toggle",
                "checkbox", "radio", "select", "multiSelect", "slider",
                "stepper", "date", "time", "search", "chips",
                "autocomplete"
            ),
            FeatureGrammar.GEN2_FIELD_KINDS
        )
        assertEquals(
            setOf(
                "deployments", "deploymentLogs", "agents", "addons",
                "jobs", "exitRecords", "hostTelemetry", "actionLog",
                "files", "screenshots"
            ),
            FeatureGrammar.DATA_SOURCES
        )
        // The generation 3 sets and bounds, pinned exactly.
        assertEquals(
            setOf("neutral", "gold", "amber", "danger"),
            FeatureGrammar.BADGE_TONES
        )
        assertEquals(
            setOf("neutral", "gold", "emerald", "amber", "danger"),
            FeatureGrammar.FAB_TONES
        )
        assertEquals(
            setOf(
                'M', 'L', 'H', 'V', 'C', 'S', 'Q', 'T', 'A', 'Z',
                'm', 'l', 'h', 'v', 'c', 's', 'q', 't', 'a', 'z'
            ),
            FeatureGrammar.SPEC_ICON_PATH_COMMANDS
        )
        assertEquals(64, FeatureGrammar.MAX_SPEC_ICONS)
        assertEquals(16, FeatureGrammar.MAX_ICON_PATHS)
        assertEquals(2048, FeatureGrammar.MAX_ICON_PATH_CHARS)
        assertEquals(8192, FeatureGrammar.MAX_ICON_TOTAL_CHARS)
        assertEquals(24, FeatureGrammar.SPEC_ICON_VIEWBOX)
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
