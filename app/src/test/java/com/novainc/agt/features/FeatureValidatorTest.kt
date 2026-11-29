package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The three validation tiers: Tier 0 rejects the document, Tier 1
 * rejects one feature, Tier 2 skips one node. Plus the acceptance
 * modes: NETWORK enforces the watermark, RECOVERY does not.
 */
class FeatureValidatorTest {

    private val v = FeatureTestSupport.validator()
    private val network = FeatureValidator.Mode.NETWORK
    private val recovery = FeatureValidator.Mode.RECOVERY

    private fun accepted(
        text: String,
        mode: FeatureValidator.Mode = network,
        watermark: Long = 0,
        validator: FeatureValidator = v
    ): ValidatedSpec {
        return when (val o = validator.validate(FeatureTestSupport.parse(text), mode, watermark)) {
            is FeatureValidator.Outcome.Accepted -> o.spec
            is FeatureValidator.Outcome.Rejected -> throw AssertionError("rejected: ${o.reason}")
        }
    }

    private fun rejected(
        text: String,
        mode: FeatureValidator.Mode = network,
        watermark: Long = 0,
        validator: FeatureValidator = v
    ): String {
        return when (val o = validator.validate(FeatureTestSupport.parse(text), mode, watermark)) {
            is FeatureValidator.Outcome.Accepted -> throw AssertionError("accepted, expected rejection")
            is FeatureValidator.Outcome.Rejected -> o.reason
        }
    }

    // ---------- happy path ----------

    @Test
    fun minimalDocumentAccepted() {
        val spec = accepted(
            FeatureTestSupport.envelope(1, "[${FeatureTestSupport.feature()}]")
        )
        assertEquals(1, spec.features.size)
        assertEquals(1, spec.visibleFeatures.size)
        assertEquals("watch-sessions", spec.features[0].id)
        assertTrue(spec.rejectedFeatures.isEmpty())
    }

    @Test
    fun emptyDocumentAccepted() {
        val spec = accepted(FeatureTestSupport.envelope(1, "[]"))
        assertEquals(0, spec.features.size)
    }

    // ---------- Tier 0 ----------

    @Test
    fun tier0EnvelopeViolations() {
        // specFormat 2 is the shell format, 3 is the grammar
        // generation 2 format and 4 is generation 3; all are
        // accepted. 5 is beyond every format this build
        // understands.
        rejected(FeatureTestSupport.envelope(1, "[]", specFormat = 5))
        rejected(FeatureTestSupport.envelope(1, "[]", deviceId = "agt-other"))
        rejected(FeatureTestSupport.envelope(0, "[]"))
        rejected(FeatureTestSupport.envelope(1, "[]", minCoreVersion = 999))
        rejected("""{"specVersion":1,"deviceId":"agt-test-device","minCoreVersion":1,"disabled":[],"features":[]}""")
        rejected("""{"specFormat":1,"specVersion":1,"deviceId":"agt-test-device","minCoreVersion":1,"features":[]}""")
        rejected("""{"specFormat":1,"specVersion":1,"deviceId":"agt-test-device","minCoreVersion":1,"disabled":[]}""")
    }

    @Test
    fun rollbackOfRules() {
        // Valid: names an earlier version.
        val ok = accepted(
            FeatureTestSupport.envelope(5, "[]", extra = ""","rollbackOf":3""")
        )
        assertEquals(3L, ok.rollbackOf)
        // Invalid: zero, negative, self, future.
        rejected(FeatureTestSupport.envelope(5, "[]", extra = ""","rollbackOf":0"""))
        rejected(FeatureTestSupport.envelope(5, "[]", extra = ""","rollbackOf":-1"""))
        rejected(FeatureTestSupport.envelope(5, "[]", extra = ""","rollbackOf":5"""))
        rejected(FeatureTestSupport.envelope(5, "[]", extra = ""","rollbackOf":9"""))
    }

    @Test
    fun networkModeEnforcesWatermarkRecoveryDoesNot() {
        val text = FeatureTestSupport.envelope(7, "[]")
        rejected(text, network, watermark = 7)
        rejected(text, network, watermark = 8)
        accepted(text, network, watermark = 6)
        accepted(text, recovery, watermark = 8)
    }

    // ---------- Tier 1 ----------

    @Test
    fun unknownActionTypeRejectsOnlyThatFeature() {
        val bad = FeatureTestSupport.feature(
            id = "bad-one",
            nodes = """[{"type":"button","label":"Go","action":{"type":"shell.run","command":"ls"}}]"""
        )
        val good = FeatureTestSupport.feature(id = "good-one")
        val spec = accepted(FeatureTestSupport.envelope(1, "[$bad,$good]"))
        assertEquals(listOf("good-one"), spec.features.map { it.id })
        assertEquals(1, spec.rejectedFeatures.size)
        assertEquals("bad-one", spec.rejectedFeatures[0].featureRef)
    }

    @Test
    fun unknownCapabilityRejectsFeature() {
        val f = FeatureTestSupport.feature(
            nodes = """[
              {"type":"field","id":"agent","label":"Agent","kind":"slug"},
              {"type":"button","label":"Go","action":{"type":"capability.invoke",
                "capability":"nope.missing","params":{"agent":{"field":"agent"}}}}
            ]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(0, spec.features.size)
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun capabilityParamSchemaEnforced() {
        fun featureWithParams(params: String, fieldKind: String = "slug"): String =
            FeatureTestSupport.feature(
                nodes = """[
                  {"type":"field","id":"agent","label":"Agent","kind":"$fieldKind"},
                  {"type":"button","label":"Go","action":{"type":"capability.invoke",
                    "capability":"watch.link","params":$params}}
                ]"""
            )
        // Field binding of the right kind: accepted.
        accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{"agent":{"field":"agent"}}""")}]"))
        // Literal that satisfies the slug schema: accepted.
        accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{"agent":"phoenix"}""")}]"))
        // Literal that is not a slug: rejected.
        var spec = accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{"agent":"Not A Slug!"}""")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
        // A text field can never feed a slug param: rejected.
        spec = accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{"agent":{"field":"agent"}}""", fieldKind = "text")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
        // Missing required param: rejected.
        spec = accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{}""")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
        // Unknown param name: rejected.
        spec = accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{"agent":"phoenix","extra":"x"}""")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
        // Undeclared field: rejected.
        spec = accepted(FeatureTestSupport.envelope(1, "[${featureWithParams("""{"agent":{"field":"ghost"}}""")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun malformedRequiresRejectsFeature() {
        val f = FeatureTestSupport.feature(extra = ""","requires":{"addons":"playwright"}""")
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(1, spec.rejectedFeatures.size)
        val ok = FeatureTestSupport.feature(
            extra = ""","requires":{"addons":["playwright"],"deployments":["38897f42-1111-2222-3333-444444444444"]}"""
        )
        accepted(FeatureTestSupport.envelope(1, "[$ok]"))
    }

    @Test
    fun duplicateFeatureIdRejectsTheSecond() {
        val a = FeatureTestSupport.feature(id = "dup")
        val b = FeatureTestSupport.feature(id = "dup", title = "Second")
        val spec = accepted(FeatureTestSupport.envelope(1, "[$a,$b]"))
        assertEquals(1, spec.features.size)
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun allFeaturesRejectedStillAcceptsDocument() {
        val bad = FeatureTestSupport.feature(
            id = "bad",
            nodes = """[{"type":"button","label":"x","action":{"type":"nope"}}]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$bad]"))
        assertEquals(0, spec.features.size)
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun invalidUrlTemplateRejectsFeature() {
        fun f(url: String) = FeatureTestSupport.feature(
            nodes = """[{"type":"button","label":"Open","action":{"type":"url.open","url":"$url"}}]"""
        )
        var spec = accepted(FeatureTestSupport.envelope(1, "[${f("http://example.com/")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
        spec = accepted(FeatureTestSupport.envelope(1, "[${f("https://{agent}.example.com/")}]"))
        assertEquals(1, spec.rejectedFeatures.size)
        spec = accepted(FeatureTestSupport.envelope(1, "[${f("https://example.com/ok")}]"))
        assertEquals(0, spec.rejectedFeatures.size)
        assertEquals(1, spec.features.size)
    }

    // ---------- Tier 2 ----------

    @Test
    fun unknownNodeTypeSkippedFeatureSurvives() {
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"text","text":"a"},{"type":"marquee","text":"b"},{"type":"divider"}]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(1, spec.features.size)
        assertEquals(2, spec.features[0].nodes.size)
        assertEquals(1, spec.nodeNotes.size)
    }

    @Test
    fun unknownBindingSourceSkipped() {
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"status","binding":{"source":"shell","id":"x"}}]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(0, spec.features[0].nodes.size)
    }

    @Test
    fun bindingToMissingTargetRendersUnavailable() {
        val vv = FeatureTestSupport.validator(deploymentExists = { false })
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"status","binding":{"source":"deployment","id":"38897f42-1111-2222-3333-444444444444"}}]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"), validator = vv)
        val node = spec.features[0].nodes.single() as FeatureNode.Status
        assertFalse(node.targetAvailable)
    }

    @Test
    fun keyValueShapes() {
        val f = FeatureTestSupport.feature(
            nodes = """[
              {"type":"field","id":"agent","label":"Agent","kind":"slug"},
              {"type":"keyValue","label":"Static","value":"yes"},
              {"type":"keyValue","label":"Bound","value":{"binding":{"source":"addon","id":"playwright"}}},
              {"type":"keyValue","label":"FromField","value":{"field":"agent"}},
              {"type":"keyValue","label":"Broken","value":{"field":"ghost"}}
            ]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        val nodes = spec.features[0].nodes.filterIsInstance<FeatureNode.KeyValue>()
        assertEquals(3, nodes.size)
        assertTrue(nodes[0].value is ValueSource.Static)
        assertTrue(nodes[1].value is ValueSource.Bound)
        assertTrue(nodes[2].value is ValueSource.FieldRef)
    }

    // ---------- hiding, not rejection ----------

    @Test
    fun unknownIconDegradesToDefault() {
        val f = FeatureTestSupport.feature(icon = "NoSuchIcon")
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(1, spec.features.size)
        assertEquals("Squares", spec.features[0].icon)
        assertTrue(spec.features[0].iconWasSubstituted)
    }

    @Test
    fun perFeatureMinCoreHidesOnly() {
        val f = FeatureTestSupport.feature(extra = ""","minCoreVersion":999""")
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(1, spec.features.size)
        assertEquals(0, spec.visibleFeatures.size)
        assertTrue(spec.rejectedFeatures.isEmpty())
    }

    @Test
    fun disabledListHidesFeature() {
        val f = FeatureTestSupport.feature()
        val spec = accepted(
            FeatureTestSupport.envelope(1, "[$f]", disabled = """["watch-sessions"]""")
        )
        assertEquals(1, spec.features.size)
        assertEquals(0, spec.visibleFeatures.size)
    }

    @Test
    fun deploymentActionsAcceptUuidIds() {
        val f = FeatureTestSupport.feature(
            nodes = """[{"type":"button","label":"Restart","action":{"type":"deployment.restart","deploymentId":"38897f42-1111-2222-3333-444444444444"}}]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$f]"))
        assertEquals(1, spec.features.size)
        val action = (spec.features[0].nodes.single() as FeatureNode.Button).action
        assertTrue(action is FeatureAction.Deployment)
    }
}
