package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Grammar generation 2 validation (specFormat 3): the new node,
 * action and source sets are accepted exactly as the contract
 * lists them, the deferred names (agentThread, approvals,
 * qrScan) stay rejected until backing data exists, components
 * expand, the Deploy menu parses, and the grammar's closed sets
 * are pinned so a future edit cannot quietly widen them.
 */
class Gen2ValidatorTest {

    private fun validator32() = FeatureValidator(
        expectedDeviceId = FeatureTestSupport.DEVICE,
        appVersionCode = 32,
        iconNames = FeatureTestSupport.ICONS,
        capabilities = FeatureTestSupport.capabilities,
        deploymentExists = { true },
        addonExists = { true }
    )

    private fun validate(text: String, v: FeatureValidator = validator32()): ValidatedSpec {
        val outcome = v.validate(
            FeatureTestSupport.parse(text),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        return (outcome as FeatureValidator.Outcome.Accepted).spec
    }

    private fun envelope3(features: String, extra: String = ""): String =
        FeatureTestSupport.envelope(
            1, features, minCoreVersion = 32, specFormat = 3, extra = extra
        )

    @Test
    fun listFeatureWithMenuAndMovesIsAccepted() {
        val f = FeatureTestSupport.feature(
            nodes = """[
              {"type":"list",
               "query":{"source":"deployments"},
               "searchable":true,
               "dragReorder":true,
               "itemTemplate":[{"type":"heading","text":{"item":"name"},"level":3}],
               "tapAction":{"type":"nav.deployment","deploymentId":{"item":"id"}},
               "menu":[
                 {"label":"Move up","action":{"type":"list.moveUp"}},
                 {"label":"Delete","destructive":true,
                  "action":{"type":"deployment.delete","deploymentId":{"item":"id"},"windowDays":7}}
               ]}
            ]"""
        )
        val spec = validate(envelope3("[$f]"))
        assertEquals(1, spec.features.size)
        val list = spec.features[0].nodes.filterIsInstance<ListNode>().single()
        assertEquals("deployments", list.query.source)
        assertTrue(list.dragReorder)
        assertTrue(list.searchable)
        assertEquals(2, list.menu?.size)
        assertTrue(list.tapAction is NavDeploymentRef)
    }

    @Test
    fun deployMenuParsesFromTheShell() {
        val extra = ""","shell":{"tabs":[],"screens":{},"deployMenu":{"items":["open","delete","moveUp","moveDown"],"dragReorder":true}}"""
        val spec = validate(envelope3("[]", extra = extra))
        val menu = spec.gen2?.deployMenu ?: error("deployMenu missing")
        assertEquals(listOf("open", "delete", "moveUp", "moveDown"), menu.items)
        assertTrue(menu.dragReorder)
    }

    @Test
    fun deferredSourcesAndFieldKindsStayRejected() {
        val badSource = FeatureTestSupport.feature(
            id = "bad-source",
            nodes = """[{"type":"list","query":{"source":"agentThread"},"itemTemplate":[{"type":"text","text":"x"}]}]"""
        )
        val spec1 = validate(envelope3("[$badSource]"))
        assertEquals(0, spec1.features.size)
        assertEquals(1, spec1.rejectedFeatures.size)

        val badField = FeatureTestSupport.feature(
            id = "bad-field",
            nodes = """[{"type":"field","id":"scan","label":"Scan","kind":"qrScan"}]"""
        )
        val spec2 = validate(envelope3("[$badField]"))
        assertEquals(0, spec2.features.size)
        assertEquals(1, spec2.rejectedFeatures.size)
    }

    @Test
    fun unknownGen2NodesAndActionsStayRejected() {
        val badNode = FeatureTestSupport.feature(
            id = "bad-node",
            nodes = """[{"type":"hologram","text":"x"}]"""
        )
        assertEquals(0, validate(envelope3("[$badNode]")).features.size)

        val badAction = FeatureTestSupport.feature(
            id = "bad-action",
            nodes = """[{"type":"button","label":"Go","action":{"type":"shell.run","command":"ls"}}]"""
        )
        assertEquals(0, validate(envelope3("[$badAction]")).features.size)
    }

    @Test
    fun componentsExpandIntoUseSites() {
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"use","ref":"hello-card"}]"""
        )
        val extra = ""","components":[{"id":"hello-card","params":[],"nodes":[{"type":"heading","text":"From a component","level":2}]}]"""
        val spec = validate(envelope3("[$f]", extra = extra))
        assertEquals(1, spec.features.size)
        val heading = spec.features[0].nodes.filterIsInstance<Heading>().single()
        assertEquals(2, heading.level)
    }

    @Test
    fun dialogsAndMenusParse() {
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"button","label":"Open","action":{"type":"dialog.open","dialog":"confirm-box"}}]"""
        )
        val extra = ""","dialogs":[{"id":"confirm-box","title":"Sure?","style":"dialog","nodes":[{"type":"text","text":"inside"}]}],"menus":[{"id":"m1","items":[{"label":"Refresh","action":{"type":"screen.refresh"}}]}]"""
        val spec = validate(envelope3("[$f]", extra = extra))
        assertEquals(1, spec.features.size)
        assertEquals("Sure?", spec.gen2?.dialogs?.get("confirm-box")?.title)
        assertEquals(1, spec.gen2?.menus?.get("m1")?.items?.size)
    }

    @Test
    fun format3NeedsCore32() {
        // A feature that declares minCoreVersion 32, validated
        // under a core-29 validator: the document is accepted
        // (its envelope floor is low) but the feature itself is
        // hidden by its core requirement, never rendered
        // half-supported. The envelope-level floor is a separate,
        // older gate: envelope3 documents carry minCoreVersion 32
        // at the envelope, which a core-29 validator rejects whole
        // at Tier 0, as tier0EnvelopeViolations pins for 999.
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"heading","text":"Hi","level":1}]""",
            extra = ""","minCoreVersion":32"""
        )
        val doc = FeatureTestSupport.envelope(
            1, "[$f]", minCoreVersion = 1, specFormat = 3
        )
        val spec = validate(doc, FeatureTestSupport.validator())
        assertEquals(1, spec.features.size)
        assertTrue(spec.features[0].hiddenByCoreVersion)
        assertTrue(spec.visibleFeatures.isEmpty())
    }

    @Test
    fun grammarSetsArePinnedToTheContract() {
        // The big unlock and the structure nodes exist.
        for (t in listOf(
            "list", "table", "chart", "logView", "form", "flow",
            "heading", "progressBar", "progressRing", "meter",
            "banner", "carousel", "screenTabs",
            "fileBrowser", "sensitiveValue", "qrCode", "mediaPlayer"
        )) {
            assertTrue("node $t must exist", t in FeatureGrammar.GEN2_NODE_TYPES)
        }
        for (a in listOf(
            "deployment.delete", "deployment.createFromTemplate",
            "nav.screen", "nav.tab", "nav.back", "nav.link",
            "clipboard.copy", "share.text", "toast.show",
            "screen.refresh", "form.submit", "action.chain",
            "dialog.open", "dialog.close", "menu.open",
            "monitor.arm", "monitor.disarm", "list.moveUp", "list.moveDown"
        )) {
            assertTrue("action $a must exist", a in FeatureGrammar.GEN2_ACTION_TYPES)
        }
        for (s in listOf(
            "deployments", "deploymentLogs", "agents", "addons", "jobs",
            "exitRecords", "hostTelemetry", "actionLog", "files", "screenshots"
        )) {
            assertTrue("source $s must exist", s in FeatureGrammar.DATA_SOURCES)
        }
        // Deferred until backing data exists.
        assertFalse("agentThread" in FeatureGrammar.DATA_SOURCES)
        assertFalse("approvals" in FeatureGrammar.DATA_SOURCES)
        assertFalse("qrScan" in FeatureGrammar.GEN2_FIELD_KINDS)
        // The permanent exclusions never appear in any set.
        val everything = FeatureGrammar.GEN2_NODE_TYPES +
            FeatureGrammar.GEN2_ACTION_TYPES + FeatureGrammar.DATA_SOURCES
        for (banned in listOf("webview", "html", "code", "shell", "intent")) {
            assertFalse(banned in everything)
        }
        assertEquals(
            setOf("open", "delete", "moveUp", "moveDown", "start", "stop", "restart", "snapshot"),
            FeatureGrammar.DEPLOY_MENU_ITEMS
        )
    }
}
