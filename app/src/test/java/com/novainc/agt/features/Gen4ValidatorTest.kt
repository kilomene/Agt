package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Grammar generation 4 validation (specFormat 5, GRAMMAR-GEN4.md):
 * the format floor, native tabs and embeds removed at format 5,
 * the terminal node, the envRows and file field kinds, the
 * templates data source, screen params and required params, and
 * the create actions. Formats 1 to 4 behavior is pinned by the
 * earlier suites; the format 4 cases here pin that generation 4
 * additions stay shut below format 5.
 */
class Gen4ValidatorTest {

    private fun validator34() = FeatureValidator(
        expectedDeviceId = FeatureTestSupport.DEVICE,
        appVersionCode = 34,
        iconNames = FeatureTestSupport.ICONS,
        capabilities = FeatureTestSupport.capabilities,
        deploymentExists = { true },
        addonExists = { true }
    )

    private fun validator33() = FeatureValidator(
        expectedDeviceId = FeatureTestSupport.DEVICE,
        appVersionCode = 33,
        iconNames = FeatureTestSupport.ICONS,
        capabilities = FeatureTestSupport.capabilities,
        deploymentExists = { true },
        addonExists = { true }
    )

    private fun validate(
        text: String,
        v: FeatureValidator = validator34()
    ): ValidatedSpec {
        val outcome = v.validate(
            FeatureTestSupport.parse(text),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        return (outcome as FeatureValidator.Outcome.Accepted).spec
    }

    private fun envelope5(
        features: String = "[]",
        extra: String = ""
    ): String = FeatureTestSupport.envelope(
        1, features, minCoreVersion = 34, specFormat = 5, extra = extra
    )

    private fun envelope4(
        features: String = "[]",
        extra: String = ""
    ): String = FeatureTestSupport.envelope(
        1, features, minCoreVersion = 33, specFormat = 4, extra = extra
    )

    private fun shellExtra(shell: String): String = ""","shell":$shell"""

    private fun screen(
        id: String,
        nodes: String,
        extra: String = ""
    ): String =
        """{"id":"$id","title":"T $id","nodes":$nodes$extra}"""

    private fun shellWith(
        tabs: String,
        screens: String
    ): String = """{"tabs":[$tabs],"screens":[$screens]}"""

    private val hostScreenTab =
        """{"dest":"screen:host","label":"Host","icon":"Squares"}"""
    private val homeNativeTab =
        """{"dest":"home","label":"Host","icon":"Squares"}"""

    // ---- the format floor ----

    @Test
    fun formatFiveAcceptedAtMinCore34() {
        val spec = validate(envelope5("[${FeatureTestSupport.feature()}]"))
        assertEquals(5, spec.specFormat)
        assertEquals(1, spec.features.size)
    }

    @Test
    fun formatFiveRejectedBelowMinCore34() {
        val text = FeatureTestSupport.envelope(
            1, "[]", minCoreVersion = 33, specFormat = 5
        )
        val outcome = validator34().validate(
            FeatureTestSupport.parse(text),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        assertTrue(outcome is FeatureValidator.Outcome.Rejected)
    }

    // ---- removals at format 5 ----

    @Test
    fun nativeTabSkippedAtFormatFive() {
        val shell = shellWith(
            "$homeNativeTab,$hostScreenTab",
            screen("host", """[{"type":"text","text":"hi"}]""")
        )
        val spec = validate(envelope5(extra = shellExtra(shell)))
        val tabs = spec.shell?.tabs ?: error("shell missing")
        assertEquals(1, tabs.size)
        assertEquals(TabDest.Screen("host"), tabs[0].dest)
    }

    @Test
    fun nativeTabAcceptedAtFormatFour() {
        val shell = shellWith(
            "$homeNativeTab,$hostScreenTab",
            screen("host", """[{"type":"text","text":"hi"}]""")
        )
        val spec = validate(
            envelope4(extra = shellExtra(shell)), validator33()
        )
        val tabs = spec.shell?.tabs ?: error("shell missing")
        assertEquals(2, tabs.size)
        assertEquals(TabDest.Native("home"), tabs[0].dest)
    }

    @Test
    fun embedRejectedAtFormatFive() {
        val shell = shellWith(
            hostScreenTab,
            screen(
                "host",
                """[{"type":"embed","target":"console"}]"""
            )
        )
        val spec = validate(envelope5(extra = shellExtra(shell)))
        val screens = spec.shell?.screens ?: emptyMap()
        assertFalse(screens.containsKey("host"))
    }

    @Test
    fun embedAcceptedAtFormatFour() {
        val shell = shellWith(
            hostScreenTab,
            screen(
                "host",
                """[{"type":"embed","target":"console"}]"""
            )
        )
        val spec = validate(
            envelope4(extra = shellExtra(shell)), validator33()
        )
        val s = spec.shell?.screens?.get("host") ?: error("screen missing")
        assertTrue(s.nodes.single() is FeatureNode.Embed)
    }

    // ---- terminal node ----

    @Test
    fun terminalParsesAtFormatFive() {
        val shell = shellWith(
            hostScreenTab,
            screen("host", """[{"type":"terminal"}]""")
        )
        val spec = validate(envelope5(extra = shellExtra(shell)))
        val s = spec.shell?.screens?.get("host") ?: error("screen missing")
        assertTrue(s.nodes.single() is TerminalNode)
    }

    @Test
    fun terminalRejectedAtFormatFour() {
        val shell = shellWith(
            hostScreenTab,
            screen("host", """[{"type":"terminal"}]""")
        )
        val spec = validate(
            envelope4(extra = shellExtra(shell)), validator33()
        )
        val screens = spec.shell?.screens ?: emptyMap()
        assertFalse(screens.containsKey("host"))
    }

    // ---- field kinds ----

    @Test
    fun envRowsAndFileFieldsParseAtFormatFive() {
        val nodes = """[{
          "type":"form","id":"create",
          "children":[
            {"type":"field","id":"env","kind":"envRows","label":"Variables"},
            {"type":"field","id":"bundle","kind":"file","label":"Bundle"}
          ],
          "submitAction":{"type":"toast.show","text":"go"},
          "submitLabel":"Create"
        }]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        assertEquals(1, spec.features.size)
        val form = spec.features[0].nodes.single() as FormNode
        val kinds = form.children
            .filterIsInstance<FeatureNode.Field>().map { it.kind }
        assertEquals(listOf("envRows", "file"), kinds)
    }

    @Test
    fun envRowsFieldRejectedAtFormatFour() {
        val nodes = """[{
          "type":"form","id":"create",
          "children":[
            {"type":"field","id":"env","kind":"envRows","label":"Variables"}
          ],
          "submitAction":{"type":"toast.show","text":"go"}
        }]"""
        val spec = validate(
            envelope4("[${FeatureTestSupport.feature(nodes = nodes)}]"),
            validator33()
        )
        assertTrue(spec.features.isEmpty())
        assertEquals(1, spec.rejectedFeatures.size)
    }

    // ---- templates data source ----

    @Test
    fun templatesSourceParsesAtFormatFive() {
        val nodes = """[{
          "type":"list",
          "query":{"source":"templates"},
          "itemTemplate":[{"type":"text","text":"{item.name}"}]
        }]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        val list = spec.features[0].nodes.single() as ListNode
        assertEquals("templates", list.query.source)
    }

    // ---- screen params ----

    @Test
    fun requiredParamsParseAtFormatFive() {
        val shell = shellWith(
            hostScreenTab,
            screen(
                "host", """[{"type":"text","text":"hi"}]""",
                ""","requiredParams":["deployment"]"""
            )
        )
        val spec = validate(envelope5(extra = shellExtra(shell)))
        val s = spec.shell?.screens?.get("host") ?: error("screen missing")
        assertEquals(listOf("deployment"), s.requiredParams)
    }

    @Test
    fun navScreenParamsParseAtFormatFive() {
        val nodes = """[{
          "type":"button","label":"Open",
          "action":{
            "type":"nav.screen","screen":"deployment-detail",
            "params":{"deployment":{"lit":"dep-1"}}
          }
        }]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        val button = spec.features[0].nodes.single() as FeatureNode.Button
        val nav = button.action as NavScreen
        assertEquals("deployment-detail", nav.screenId)
        assertEquals(
            Gen2Value.Lit("dep-1"), nav.params["deployment"]
        )
    }

    @Test
    fun navScreenMissingRequiredParamDropsFeature() {
        val shell = shellWith(
            hostScreenTab,
            screen("host", """[{"type":"text","text":"hi"}]""") +
                "," +
                screen(
                    "deployment-detail",
                    """[{"type":"text","text":"hi"}]""",
                    ""","requiredParams":["deployment"]"""
                )
        )
        val nodes = """[{
          "type":"button","label":"Open",
          "action":{"type":"nav.screen","screen":"deployment-detail"}
        }]"""
        val spec = validate(
            envelope5(
                "[${FeatureTestSupport.feature(nodes = nodes)}]",
                extra = shellExtra(shell)
            )
        )
        assertTrue(spec.features.isEmpty())
        assertEquals(1, spec.rejectedFeatures.size)
    }

    @Test
    fun navScreenWithRequiredParamSurvives() {
        val shell = shellWith(
            hostScreenTab,
            screen("host", """[{"type":"text","text":"hi"}]""") +
                "," +
                screen(
                    "deployment-detail",
                    """[{"type":"text","text":"hi"}]""",
                    ""","requiredParams":["deployment"]"""
                )
        )
        val nodes = """[{
          "type":"button","label":"Open",
          "action":{
            "type":"nav.screen","screen":"deployment-detail",
            "params":{"deployment":{"lit":"dep-1"}}
          }
        }]"""
        val spec = validate(
            envelope5(
                "[${FeatureTestSupport.feature(nodes = nodes)}]",
                extra = shellExtra(shell)
            )
        )
        assertEquals(1, spec.features.size)
    }

    @Test
    fun screenDroppedWhenItsOwnNavMissesRequiredParam() {
        val detail = screen(
            "deployment-detail",
            """[{"type":"text","text":"hi"}]""",
            ""","requiredParams":["deployment"]"""
        )
        val host = screen(
            "host",
            """[{
              "type":"button","label":"Open",
              "action":{"type":"nav.screen","screen":"deployment-detail"}
            }]"""
        )
        val shell = shellWith(hostScreenTab, "$host,$detail")
        val spec = validate(envelope5(extra = shellExtra(shell)))
        assertFalse(
            spec.shell?.screens?.containsKey("host") ?: true
        )
        assertTrue(
            spec.shell?.screens?.containsKey("deployment-detail") ?: false
        )
    }

    @Test
    fun paramRefResolvesInQueryFilter() {
        val nodes = """[{
          "type":"list",
          "query":{
            "source":"deployments",
            "filter":[{
              "field":"id","op":"eq","value":{"param":"deployment"}
            }]
          },
          "itemTemplate":[{"type":"text","text":"{item.name}"}]
        }]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        val list = spec.features[0].nodes.single() as ListNode
        val clause = list.query.filter.single()
        assertEquals(
            Gen2Value.ParamRef("deployment"), clause.value
        )
        // And the ref resolves against a scope carrying the param.
        val scope = EvalScope(params = mapOf("deployment" to "dep-7"))
        assertEquals(
            "dep-7",
            ValueResolve.resolve(
                Gen2Value.ParamRef("deployment"), scope, EmptyDataEnv
            )
        )
    }

    // ---- create actions ----

    @Test
    fun createFromGitAndBundleParseAtFormatFive() {
        val nodes = """[
          {
            "type":"button","label":"Git",
            "action":{
              "type":"deployment.createFromGit",
              "params":{
                "name":"Site",
                "gitUrl":"https://github.com/a/b",
                "autoRestart":"true",
                "batteryGuard":"false"
              },
              "confirm":{"title":"Create","text":"Create it?"},
              "auth":"device"
            }
          },
          {
            "type":"button","label":"Bundle",
            "action":{
              "type":"deployment.createFromBundle",
              "params":{"name":"Site"}
            }
          }
        ]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        val buttons = spec.features[0].nodes
            .filterIsInstance<FeatureNode.Button>()
        val git = buttons[0].action as DeploymentCreateFull
        assertEquals("git", git.kind)
        assertEquals(
            ParamValue.Literal("Site"), git.params["name"]
        )
        assertEquals(
            ParamValue.Literal("false"), git.params["batteryGuard"]
        )
        val bundle = buttons[1].action as DeploymentCreateFull
        assertEquals("bundle", bundle.kind)
    }

    @Test
    fun createFromTemplateParamFormParsesAtFormatFive() {
        val nodes = """[{
          "type":"button","label":"Use",
          "action":{
            "type":"deployment.createFromTemplate",
            "template":{"param":"template"},
            "params":{
              "autoRestart":"true",
              "batteryGuard":"true"
            }
          }
        }]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        val button = spec.features[0].nodes.single() as FeatureNode.Button
        val create = button.action as DeploymentCreate
        assertEquals("template", create.templateParam)
        assertEquals(
            ParamValue.Literal("true"), create.params["batteryGuard"]
        )
    }

    @Test
    fun createFromGitRejectedAtFormatFour() {
        val nodes = """[{
          "type":"button","label":"Git",
          "action":{
            "type":"deployment.createFromGit",
            "params":{"name":"Site"}
          }
        }]"""
        val spec = validate(
            envelope4("[${FeatureTestSupport.feature(nodes = nodes)}]"),
            validator33()
        )
        assertTrue(spec.features.isEmpty())
    }

    @Test
    fun navDiagnosticsParsesAtFormatFive() {
        val nodes = """[{
          "type":"button","label":"Diagnostics",
          "action":{"type":"nav.diagnostics"}
        }]"""
        val spec = validate(
            envelope5("[${FeatureTestSupport.feature(nodes = nodes)}]")
        )
        val button = spec.features[0].nodes.single() as FeatureNode.Button
        assertTrue(button.action is NavDiagnostics)
    }
}
