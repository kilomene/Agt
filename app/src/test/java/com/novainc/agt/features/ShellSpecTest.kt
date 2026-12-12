package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shell (specFormat 2): the app's structure as spec data.
 *
 * The discipline under test is the fallback law: shell problems
 * degrade the shell, never the document. The worst outcome of any
 * bad shell is the built-in default shell, which is the app
 * exactly as compiled.
 */
class ShellSpecTest {

    private val v = FeatureTestSupport.validator()
    private val network = FeatureValidator.Mode.NETWORK

    private fun accepted(text: String): ValidatedSpec {
        return when (
            val o = v.validate(FeatureTestSupport.parse(text), network, 0)
        ) {
            is FeatureValidator.Outcome.Accepted -> o.spec
            is FeatureValidator.Outcome.Rejected ->
                throw AssertionError("rejected: ${o.reason}")
        }
    }

    private fun shellDoc(shell: String, features: String = "[]"): String =
        FeatureTestSupport.envelope(
            9, features, specFormat = 2, extra = ",\"shell\":$shell"
        )

    // ---------- the default shell ----------

    @Test
    fun defaultShellIsTheCompiledApp() {
        val d = ShellSpec.DEFAULT
        assertEquals(5, d.tabs.size)
        assertEquals(
            listOf("home", "deployments", "console", "agent", "extension"),
            d.tabs.map { (it.dest as TabDest.Native).name }
        )
        assertEquals(
            listOf("Host", "Deploy", "Console", "Agent", "Extension"),
            d.tabs.map { it.label }
        )
        assertEquals(
            listOf("Home", "Layers", "Console", "Flame", "Squares"),
            d.tabs.map { it.icon }
        )
        assertTrue(d.screens.isEmpty())
    }

    @Test
    fun format1DocumentHasNoShellAndFallsBack() {
        val spec = accepted(FeatureTestSupport.envelope(1, "[]"))
        assertNull(spec.shell)
        assertEquals(ShellSpec.DEFAULT, spec.activeShell)
    }

    @Test
    fun format2WithoutShellFallsBack() {
        val spec = accepted(
            FeatureTestSupport.envelope(9, "[]", specFormat = 2)
        )
        assertNull(spec.shell)
        assertEquals(ShellSpec.DEFAULT, spec.activeShell)
    }

    // ---------- dest grammar ----------

    @Test
    fun parseDestCoversTheThreeKinds() {
        assertEquals(TabDest.Native("home"), ShellSpec.parseDest("home"))
        assertEquals(TabDest.Native("settings"), ShellSpec.parseDest("settings"))
        assertEquals(
            TabDest.Feature("watch-sessions"),
            ShellSpec.parseDest("feature:watch-sessions")
        )
        assertEquals(TabDest.Screen("panel"), ShellSpec.parseDest("screen:panel"))
        assertNull(ShellSpec.parseDest("feature:Bad Slug"))
        assertNull(ShellSpec.parseDest("screen:"))
        assertNull(ShellSpec.parseDest("nowhere"))
        assertNull(ShellSpec.parseDest("feature:"))
    }

    // ---------- a full shell ----------

    @Test
    fun shellWithTabsAndScreensValidates() {
        val features = "[${FeatureTestSupport.feature()}]"
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"feature:watch-sessions","label":"Watch","icon":"Globe"},
                {"dest":"screen:panel","label":"Panel","icon":"Server"}
            ],
            "screens":[
                {"id":"panel","title":"Panel","nodes":[
                    {"type":"text","text":"hello shell"},
                    {"type":"embed","target":"console"}
                ]}
            ]
        }"""
        val spec = accepted(shellDoc(shell, features))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(3, sh.tabs.size)
        assertEquals(TabDest.Native("home"), sh.tabs[0].dest)
        assertEquals(TabDest.Feature("watch-sessions"), sh.tabs[1].dest)
        assertEquals(TabDest.Screen("panel"), sh.tabs[2].dest)
        val panel = sh.screens["panel"] ?: throw AssertionError("screen missing")
        assertEquals("Panel", panel.title)
        assertEquals(2, panel.nodes.size)
        assertTrue(panel.nodes[0] is FeatureNode.Text)
        assertEquals(FeatureNode.Embed("console"), panel.nodes[1])
        assertEquals(sh, spec.activeShell)
    }

    @Test
    fun screenButtonsValidateAgainstCapabilities() {
        val shell = """{
            "tabs":[{"dest":"screen:panel","label":"Panel","icon":"Server"}],
            "screens":[
                {"id":"panel","title":"Panel","nodes":[
                    {"type":"button","label":"Get link","icon":"Globe",
                     "action":{"type":"capability.invoke","capability":"watch.link",
                               "params":{"agent":"phoenix"}}}
                ]}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val panel = spec.shell?.screens?.get("panel")
            ?: throw AssertionError("screen missing")
        assertEquals(1, panel.nodes.size)
        assertTrue(panel.nodes[0] is FeatureNode.Button)
    }

    // ---------- per-element degradation ----------

    @Test
    fun badTabsAreSkippedGoodTabsSurvive() {
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"feature:ghost","label":"Ghost","icon":"Globe"},
                {"dest":"nonsense","label":"Bad","icon":"Globe"},
                {"dest":"console","label":"Console","icon":"Server"}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(
            listOf(TabDest.Native("home"), TabDest.Native("console")),
            sh.tabs.map { it.dest }
        )
    }

    @Test
    fun duplicateTabDestIsSkipped() {
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"home","label":"Again","icon":"Globe"}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(1, sh.tabs.size)
        assertEquals("Host", sh.tabs[0].label)
    }

    @Test
    fun unknownTabIconIsSubstituted() {
        val shell = """{
            "tabs":[{"dest":"home","label":"Host","icon":"Nope"}]
        }"""
        val spec = accepted(shellDoc(shell))
        val tab = spec.shell?.tabs?.single()
            ?: throw AssertionError("tab missing")
        assertEquals("Squares", tab.icon)
        assertTrue(tab.iconWasSubstituted)
    }

    @Test
    fun tabToDroppedScreenIsSkipped() {
        // The screen's button names an unknown capability: Tier 1
        // drops the screen, and the tab pointing at it goes too.
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"screen:broken","label":"Broken","icon":"Server"}
            ],
            "screens":[
                {"id":"broken","title":"Broken","nodes":[
                    {"type":"button","label":"Boom",
                     "action":{"type":"capability.invoke","capability":"nope",
                               "params":{}}}
                ]}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(listOf(TabDest.Native("home")), sh.tabs.map { it.dest })
        assertFalse(sh.screens.containsKey("broken"))
    }

    @Test
    fun embedInAFeatureIsSkipped() {
        val feature = FeatureTestSupport.feature(
            nodes = """[
                {"type":"text","text":"hi"},
                {"type":"embed","target":"console"}
            ]"""
        )
        val spec = accepted(FeatureTestSupport.envelope(1, "[$feature]"))
        val f = spec.features.single()
        assertEquals(1, f.nodes.size)
        assertTrue(f.nodes[0] is FeatureNode.Text)
    }

    @Test
    fun embedWithUnknownTargetIsSkippedInScreen() {
        val shell = """{
            "tabs":[{"dest":"screen:panel","label":"Panel","icon":"Server"}],
            "screens":[
                {"id":"panel","title":"Panel","nodes":[
                    {"type":"embed","target":"holodeck"},
                    {"type":"text","text":"still here"}
                ]}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val panel = spec.shell?.screens?.get("panel")
            ?: throw AssertionError("screen missing")
        assertEquals(1, panel.nodes.size)
        assertTrue(panel.nodes[0] is FeatureNode.Text)
    }

    // ---------- whole-shell fallback ----------

    @Test
    fun shellWithNoValidTabsFallsBackToDefault() {
        val shell = """{"tabs":[{"dest":"nonsense","label":"Bad","icon":"Globe"}]}"""
        val spec = accepted(shellDoc(shell))
        assertNull(spec.shell)
        assertEquals(ShellSpec.DEFAULT, spec.activeShell)
    }

    @Test
    fun shellThatIsNotAnObjectFallsBack() {
        val spec = accepted(shellDoc("42"))
        assertNull(spec.shell)
        assertEquals(ShellSpec.DEFAULT, spec.activeShell)
    }

    @Test
    fun shellWithoutTabsArrayFallsBack() {
        val spec = accepted(shellDoc("""{"screens":[]}"""))
        assertNull(spec.shell)
        assertEquals(ShellSpec.DEFAULT, spec.activeShell)
    }

    @Test
    fun tabsAreCappedAtTheBarLimit() {
        val features = "[" +
            FeatureTestSupport.feature(id = "watch-sessions") + "," +
            FeatureTestSupport.feature(id = "second-feature", title = "Second") +
            "]"
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"deployments","label":"Deploy","icon":"Squares"},
                {"dest":"console","label":"Console","icon":"Squares"},
                {"dest":"agent","label":"Agent","icon":"Squares"},
                {"dest":"extension","label":"Extension","icon":"Squares"},
                {"dest":"settings","label":"Settings","icon":"Squares"},
                {"dest":"feature:watch-sessions","label":"Watch","icon":"Globe"},
                {"dest":"feature:second-feature","label":"Second","icon":"Globe"}
            ]
        }"""
        val spec = accepted(shellDoc(shell, features))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(FeatureGrammar.MAX_TABS, sh.tabs.size)
        assertEquals(TabDest.Feature("watch-sessions"), sh.tabs.last().dest)
    }
}
