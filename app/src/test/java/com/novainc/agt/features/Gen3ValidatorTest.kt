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
 * Grammar generation 3 validation (specFormat 4, GRAMMAR-GEN3.md):
 * the shell drawer, tab badges in all three forms, screen and
 * shell fabs, and spec icons with their path data rules and
 * bounds. Generation 3 adds no node, action, field or source
 * types; the generation 1 to 3 suites pin those sets separately.
 */
class Gen3ValidatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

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
        v: FeatureValidator = validator33()
    ): ValidatedSpec {
        val outcome = v.validate(
            FeatureTestSupport.parse(text),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        return (outcome as FeatureValidator.Outcome.Accepted).spec
    }

    private fun envelope4(
        features: String = "[]",
        extra: String = ""
    ): String = FeatureTestSupport.envelope(
        1, features, minCoreVersion = 33, specFormat = 4, extra = extra
    )

    private fun shellExtra(shell: String): String = ""","shell":$shell"""

    private val homeTab = """{"dest":"home","label":"Host","icon":"Home"}"""

    private val starIcon =
        """"my-star":{"viewBox":24,"paths":["M12 2 L15 9 L22 9 L16 14 L18 21 L12 16 L5 21 L7 14 L2 9 L9 9 Z"]}"""

    // ---- drawer ----

    @Test
    fun drawerParsesWithHeaderItemsAndFooter() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{
            "header":{"icon":"Globe","title":"AGT","subtitle":"Your host"},
            "items":[
              {"icon":"Globe","label":"Host","action":{"type":"nav.tab","dest":"home"}},
              {"label":"Console","action":{"type":"nav.console"}}
            ],
            "footer":[
              {"label":"Refresh","action":{"type":"screen.refresh"}}
            ]
          }
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        val drawer = spec.shell?.drawer ?: error("drawer missing")
        assertEquals("AGT", (drawer.header?.title as? Gen2Value.Template)?.raw)
        assertEquals(2, drawer.items.size)
        assertTrue(drawer.items[0].action is NavTabAction)
        assertEquals(1, drawer.footer.size)
        assertTrue(drawer.footer[0].action is ScreenRefresh)
    }

    @Test
    fun drawerWithBadActionIsDroppedAndShellSurvives() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"label":"Run","action":{"type":"shell.run","command":"ls"}}
          ]}
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNotNull(spec.shell)
        assertEquals(1, spec.shell?.tabs?.size)
        assertNull(spec.shell?.drawer)
    }

    @Test
    fun drawerEntryUnknownIconDropsDrawer() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"icon":"Nope","label":"Host","action":{"type":"nav.tab","dest":"home"}}
          ]}
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNull(spec.shell?.drawer)
    }

    @Test
    fun drawerHiddenWhenParsesAndBadHiddenWhenDropsDrawer() {
        val good = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"label":"Host","action":{"type":"nav.tab","dest":"home"},
             "hiddenWhen":{"op":"eq","args":[{"field":"mode"},{"lit":"full"}]}}
          ]}
        }"""
        val spec = validate(envelope4(extra = shellExtra(good)))
        assertNotNull(spec.shell?.drawer?.items?.single()?.hiddenWhen)

        val bad = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"label":"Host","action":{"type":"nav.tab","dest":"home"},
             "hiddenWhen":{"op":"wat","args":[]}}
          ]}
        }"""
        assertNull(validate(envelope4(extra = shellExtra(bad))).shell?.drawer)
    }

    @Test
    fun drawerEntryBadgeParses() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"label":"Jobs","action":{"type":"nav.tab","dest":"home"},
             "badge":{"bind":{"source":"jobs"}}}
          ]}
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        val badge = spec.shell?.drawer?.items?.single()?.badge
        assertTrue(badge is TabBadge.Bound)
        assertEquals("jobs", (badge as TabBadge.Bound).query.source)
    }

    // ---- tab badges ----

    private fun tabWithBadge(badge: String): String {
        val tab = """{"dest":"home","label":"Host","icon":"Home","badge":$badge}"""
        return envelope4(extra = shellExtra("""{"tabs":[$tab],"screens":[]}"""))
    }

    @Test
    fun tabBadgeDotParsesWithGoldDefault() {
        val spec = validate(tabWithBadge("""{"dot":true}"""))
        val badge = spec.shell?.tabs?.single()?.badge
        assertTrue(badge is TabBadge.Dot)
        assertEquals("gold", badge?.tone)
    }

    @Test
    fun tabBadgeCountParsesWithDefaultsAndOverrides() {
        val spec = validate(tabWithBadge("""{"count":3}"""))
        val badge = spec.shell?.tabs?.single()?.badge as? TabBadge.Count
            ?: error("count badge missing")
        assertEquals(3, badge.count)
        assertTrue(badge.hideWhenZero)
        assertEquals("danger", badge.tone)

        val spec2 = validate(
            tabWithBadge("""{"count":0,"hideWhenZero":false,"tone":"amber"}""")
        )
        val badge2 = spec2.shell?.tabs?.single()?.badge as? TabBadge.Count
            ?: error("count badge missing")
        assertEquals(0, badge2.count)
        assertFalse(badge2.hideWhenZero)
        assertEquals("amber", badge2.tone)
    }

    @Test
    fun tabBadgeNegativeCountIsDroppedTabSurvives() {
        val spec = validate(tabWithBadge("""{"count":-1}"""))
        val tab = spec.shell?.tabs?.single() ?: error("tab missing")
        assertNull(tab.badge)
    }

    @Test
    fun tabBadgeBindParsesWithCountAggregate() {
        val spec = validate(
            tabWithBadge(
                """{"bind":{"source":"deployments",""" +
                    """"filter":[{"field":"status","op":"eq","value":"running"}]}}"""
            )
        )
        val badge = spec.shell?.tabs?.single()?.badge as? TabBadge.Bound
            ?: error("bound badge missing")
        assertEquals("deployments", badge.query.source)
        assertEquals("count", badge.query.aggregate?.fn)
        assertEquals(1, badge.query.filter.size)
        assertEquals("danger", badge.tone)
    }

    @Test
    fun tabBadgeBindUnknownSourceIsDropped() {
        val spec = validate(tabWithBadge("""{"bind":{"source":"agentThread"}}"""))
        assertNull(spec.shell?.tabs?.single()?.badge)
    }

    @Test
    fun tabBadgeBindNonCountAggregateIsDropped() {
        val spec = validate(
            tabWithBadge(
                """{"bind":{"source":"jobs","aggregate":{"fn":"sum","field":"x"}}}"""
            )
        )
        assertNull(spec.shell?.tabs?.single()?.badge)
    }

    @Test
    fun tabBadgeWithTwoFormsIsDropped() {
        val spec = validate(tabWithBadge("""{"dot":true,"count":2}"""))
        assertNull(spec.shell?.tabs?.single()?.badge)
    }

    @Test
    fun tabBadgeBadToneIsDropped() {
        val spec = validate(tabWithBadge("""{"count":1,"tone":"pink"}"""))
        assertNull(spec.shell?.tabs?.single()?.badge)
    }

    @Test
    fun badgeBindingEvaluatesAgainstTheQueryEngine() {
        val spec = validate(
            tabWithBadge(
                """{"bind":{"source":"deployments",""" +
                    """"filter":[{"field":"status","op":"eq","value":"running"}]}}"""
            )
        )
        val badge = spec.shell?.tabs?.single()?.badge as? TabBadge.Bound
            ?: error("bound badge missing")
        val rows = listOf(
            mapOf<String, Any?>("id" to "a", "status" to "running"),
            mapOf<String, Any?>("id" to "b", "status" to "stopped"),
            mapOf<String, Any?>("id" to "c", "status" to "running")
        )
        val value = QueryEngine.scalar(
            rows, badge.query, EvalScope(), EmptyDataEnv
        )
        assertEquals(2.0, value as Double, 0.0)
    }

    // ---- fab ----

    @Test
    fun screenFabParses() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[{"id":"panel","title":"Panel","nodes":[{"type":"text","text":"hi"}],
            "fab":{"icon":"Play","label":"Run","action":{"type":"nav.console"}}}]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        val fab = spec.shell?.screens?.get("panel")?.fab
            ?: error("screen fab missing")
        assertEquals("Play", fab.icon)
        assertEquals("Run", fab.label)
        assertTrue(fab.action is FeatureAction.NavConsole)
        assertEquals("gold", fab.tone)
    }

    @Test
    fun shellFabParsesAlongsideScreenFab() {
        val shell = """{
          "tabs":[$homeTab],
          "fab":{"icon":"Globe","action":{"type":"screen.refresh"}},
          "screens":[{"id":"panel","title":"Panel","nodes":[{"type":"text","text":"hi"}],
            "fab":{"icon":"Play","action":{"type":"nav.console"}}}]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNotNull(spec.shell?.fab)
        assertEquals(
            "Globe", spec.shell?.fab?.icon
        )
        // Both are stored; the screen's own fab replacing the
        // shell's is render behaviour over these two values.
        assertEquals("Play", spec.shell?.screens?.get("panel")?.fab?.icon)
    }

    @Test
    fun screenFabBadActionDropsTheScreen() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[{"id":"panel","title":"Panel","nodes":[{"type":"text","text":"hi"}],
            "fab":{"icon":"Play","action":{"type":"shell.run","command":"ls"}}}]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNull(spec.shell?.screens?.get("panel"))
    }

    @Test
    fun screenFabUnknownIconDropsTheScreen() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[{"id":"panel","title":"Panel","nodes":[{"type":"text","text":"hi"}],
            "fab":{"icon":"Nope","action":{"type":"nav.console"}}}]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNull(spec.shell?.screens?.get("panel"))
    }

    @Test
    fun shellFabUnknownIconIsDroppedShellSurvives() {
        val shell = """{
          "tabs":[$homeTab],
          "fab":{"icon":"Nope","action":{"type":"screen.refresh"}},
          "screens":[]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNotNull(spec.shell)
        assertNull(spec.shell?.fab)
    }

    @Test
    fun fabHiddenAndDisabledWhenParse() {
        val shell = """{
          "tabs":[$homeTab],
          "fab":{"icon":"Globe","action":{"type":"screen.refresh"},
            "hiddenWhen":{"op":"eq","args":[{"field":"a"},{"lit":"b"}]},
            "disabledWhen":{"lit":true}},
          "screens":[]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        val fab = spec.shell?.fab ?: error("shell fab missing")
        assertNotNull(fab.hiddenWhen)
        assertNotNull(fab.disabledWhen)
    }

    // ---- spec icons ----

    @Test
    fun specIconParsesAndResolvesOnATab() {
        val shell = """{"tabs":[{"dest":"home","label":"Host","icon":"my-star"}],"screens":[]}"""
        val spec = validate(
            envelope4(extra = ""","icons":{$starIcon}""" + shellExtra(shell))
        )
        val icon = spec.icons["my-star"] ?: error("spec icon missing")
        assertEquals(24, icon.viewBox)
        assertEquals(1, icon.paths.size)
        val tab = spec.shell?.tabs?.single() ?: error("tab missing")
        assertEquals("my-star", tab.icon)
        assertFalse(tab.iconWasSubstituted)
    }

    @Test
    fun specIconResolvesOnButtonAndIconLabel() {
        val f = FeatureTestSupport.feature(
            nodes = """[
              {"type":"button","label":"Go","icon":"my-star",
               "action":{"type":"nav.console"}},
              {"type":"iconLabel","icon":"my-star","text":"Starred"}
            ]"""
        )
        val spec = validate(
            envelope4(features = "[$f]", extra = ""","icons":{$starIcon}""")
        )
        assertEquals(1, spec.features.size)
        val button = spec.features[0].nodes
            .filterIsInstance<FeatureNode.Button>().single()
        assertEquals("my-star", button.icon)
        val label = spec.features[0].nodes
            .filterIsInstance<IconLabel>().single()
        assertEquals("my-star", label.icon)
    }

    @Test
    fun specIconBadPathCharactersAreRejected() {
        fun doc(paths: String) = envelope4(
            extra = ""","icons":{"my-star":{"paths":[$paths]}}"""
        )
        // A character outside the path data set.
        assertTrue(validate(doc(""""M12 2 L15 9 #"""")).icons.isEmpty())
        // A command letter outside the admitted set.
        assertTrue(validate(doc(""""M12 2 P15 9"""")).icons.isEmpty())
        // Exponent notation is not in the admitted set either.
        assertTrue(validate(doc(""""M1e5 2 L3 4"""")).icons.isEmpty())
        // Markup can never ride in as path data.
        assertTrue(validate(doc(""""M1 2 <script>"""")).icons.isEmpty())
    }

    @Test
    fun specIconNameCollisionWithBuiltinIsRejected() {
        // Built-in names in the test icon set are Squares, Globe,
        // Server, Play, Grid, Shield; collision ignores case.
        val doc = envelope4(
            extra = ""","icons":{"globe":{"paths":["M1 2 L3 4"]},"squares":{"paths":["M1 2 L3 4"]}}"""
        )
        val spec = validate(doc)
        assertTrue(spec.icons.isEmpty())
    }

    @Test
    fun specIconBadNamesAreRejected() {
        val doc = envelope4(
            extra = ""","icons":{"My-icon":{"paths":["M1 2 L3 4"]},"1icon":{"paths":["M1 2 L3 4"]},"ok-icon":{"paths":["M1 2 L3 4"]}}"""
        )
        val spec = validate(doc)
        assertEquals(setOf("ok-icon"), spec.icons.keys)
    }

    @Test
    fun specIconViewBoxOtherThan24IsRejected() {
        val doc = envelope4(
            extra = ""","icons":{"my-star":{"viewBox":48,"paths":["M1 2 L3 4"]}}"""
        )
        assertTrue(validate(doc).icons.isEmpty())
    }

    @Test
    fun specIconBoundsAreEnforced() {
        // More than 16 paths.
        val manyPaths = (1..17).joinToString(",") { """"M1 2 L3 4"""" }
        val doc1 = envelope4(
            extra = ""","icons":{"my-star":{"paths":[$manyPaths]}}"""
        )
        assertTrue(validate(doc1).icons.isEmpty())
        // One path over 2048 characters.
        val longPath = "M" + "1 2 L3 4 ".repeat(300)
        val doc2 = envelope4(
            extra = ""","icons":{"my-star":{"paths":["$longPath"]}}"""
        )
        assertTrue(validate(doc2).icons.isEmpty())
        // Total over 8192 characters across legal paths.
        val bigPath = "M" + "1 2 L3 4 ".repeat(220) // 1981 chars each
        val five = (1..5).joinToString(",") { """"$bigPath"""" }
        val doc3 = envelope4(
            extra = ""","icons":{"my-star":{"paths":[$five]}}"""
        )
        assertTrue(validate(doc3).icons.isEmpty())
        // More than 64 icons: the first 64 survive, the rest drop.
        val many = (1..65).joinToString(",") {
            """"icon-$it":{"paths":["M1 2 L3 4"]}"""
        }
        val doc4 = envelope4(extra = ""","icons":{$many}""")
        assertEquals(64, validate(doc4).icons.size)
    }

    @Test
    fun specIconResolvesInDrawerAndFab() {
        val shell = """{
          "tabs":[$homeTab],
          "drawer":{"items":[
            {"icon":"my-star","label":"Star","action":{"type":"nav.console"}}
          ]},
          "screens":[{"id":"panel","title":"Panel","nodes":[{"type":"text","text":"hi"}],
            "fab":{"icon":"my-star","action":{"type":"nav.console"}}}]
        }"""
        val spec = validate(
            envelope4(extra = ""","icons":{$starIcon}""" + shellExtra(shell))
        )
        assertEquals(
            "my-star", spec.shell?.drawer?.items?.single()?.icon
        )
        assertEquals(
            "my-star", spec.shell?.screens?.get("panel")?.fab?.icon
        )
    }

    @Test
    fun undefinedSpecIconInDrawerDropsDrawer() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"icon":"my-star","label":"Star","action":{"type":"nav.console"}}
          ]}
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
        assertNull(spec.shell?.drawer)
    }

    // ---- format handling ----

    @Test
    fun format4EnvelopeNeedsCore33() {
        // The envelope floor is the Tier 0 gate: a format 4
        // document declaring minCoreVersion 33 cannot validate
        // under a core 32 build.
        val doc = envelope4()
        val outcome = FeatureValidator(
            expectedDeviceId = FeatureTestSupport.DEVICE,
            appVersionCode = 32,
            iconNames = FeatureTestSupport.ICONS,
            capabilities = FeatureTestSupport.capabilities
        ).validate(
            FeatureTestSupport.parse(doc),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        assertTrue(outcome is FeatureValidator.Outcome.Rejected)
    }

    @Test
    fun format3IgnoresGeneration3Keys() {
        val shell = """{
          "tabs":[$homeTab],
          "screens":[],
          "drawer":{"items":[
            {"label":"Host","action":{"type":"nav.tab","dest":"home"}}
          ]}
        }"""
        val doc = FeatureTestSupport.envelope(
            1, "[]", minCoreVersion = 32, specFormat = 3,
            extra = ""","icons":{$starIcon}""" + shellExtra(shell)
        )
        val v32 = FeatureValidator(
            expectedDeviceId = FeatureTestSupport.DEVICE,
            appVersionCode = 32,
            iconNames = FeatureTestSupport.ICONS,
            capabilities = FeatureTestSupport.capabilities
        )
        val outcome = v32.validate(
            FeatureTestSupport.parse(doc),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        val spec = (outcome as FeatureValidator.Outcome.Accepted).spec
        assertTrue(spec.icons.isEmpty())
        assertNull(spec.shell?.drawer)
    }

    // ---- execution-time authorization ----

    @Test
    fun drawerAndFabActionsAuthorizeAtExecutionTime() {
        val shell = """{
          "tabs":[$homeTab],
          "drawer":{"items":[
            {"label":"Console","action":{"type":"nav.console"}}
          ]},
          "screens":[{"id":"panel","title":"Panel","nodes":[{"type":"text","text":"hi"}],
            "fab":{"icon":"Play","action":{"type":"screen.refresh"}}}]
        }"""
        val spec = validate(envelope4(extra = shellExtra(shell)))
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
        // A drawer action prepared under the shell frame owner
        // executes against the spec that carries the drawer.
        val drawerAction = spec.shell?.drawer?.items?.single()?.action
            ?: error("drawer action missing")
        val prepared = ex.prepare(
            shellOwnerFeature(spec), spec.specVersion, drawerAction, emptyMap()
        ) ?: error("drawer action did not prepare")
        val out = ex.executePrepared(prepared) { spec }
        assertTrue(out is ActionExecutor.Outcome.Navigate)
        // Against a newer spec whose shell has no drawer, the
        // same prepared action is revoked and never runs.
        val bare = validate(
            envelope4(extra = shellExtra("""{"tabs":[$homeTab],"screens":[]}"""))
        )
        val out2 = ex.executePrepared(prepared) { bare }
        assertTrue(out2 is ActionExecutor.Outcome.Failed)
        // A screen fab prepared under its screen's owner also
        // authorizes, through the shell candidate set.
        val screen = spec.shell?.screens?.get("panel")
            ?: error("screen missing")
        val fabAction = screen.fab?.action ?: error("fab missing")
        val prepared2 = ex.prepare(
            screenOwnerFeature(spec, screen), spec.specVersion,
            fabAction, emptyMap()
        ) ?: error("fab action did not prepare")
        val out3 = ex.executePrepared(prepared2) { spec }
        assertTrue(out3 is ActionExecutor.Outcome.Refresh)
    }

    @Test
    fun generation3ConstantsArePinned() {
        assertEquals(4, FeatureGrammar.SPEC_FORMAT_GEN3)
        assertEquals(
            setOf("neutral", "gold", "amber", "danger"),
            FeatureGrammar.BADGE_TONES
        )
        assertEquals(
            setOf("neutral", "gold", "emerald", "amber", "danger"),
            FeatureGrammar.FAB_TONES
        )
        assertEquals(64, FeatureGrammar.MAX_SPEC_ICONS)
        assertEquals(16, FeatureGrammar.MAX_ICON_PATHS)
        assertEquals(2048, FeatureGrammar.MAX_ICON_PATH_CHARS)
        assertEquals(8192, FeatureGrammar.MAX_ICON_TOTAL_CHARS)
        assertEquals(24, FeatureGrammar.SPEC_ICON_VIEWBOX)
        assertEquals(
            setOf(
                'M', 'L', 'H', 'V', 'C', 'S', 'Q', 'T', 'A', 'Z',
                'm', 'l', 'h', 'v', 'c', 's', 'q', 't', 'a', 'z'
            ),
            FeatureGrammar.SPEC_ICON_PATH_COMMANDS
        )
    }
}
