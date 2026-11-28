package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1.1: the permanent native recovery route. A usable shell must
 * retain a native home tab; when the surviving tabs lack one, the
 * validator appends the native recovery tabs (home first,
 * settings last) counting them against MAX_TABS. A shell with no
 * surviving tabs at all still falls back to the default shell.
 */
class ShellRecoveryRouteTest {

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

    @Test
    fun blankScreenOnlyShellGainsRecoveryTabs() {
        // One tab pointing at one screen whose nodes array is
        // empty: a usable shell, but with no native route at all
        // before this fix.
        val shell = """{
            "tabs":[{"dest":"screen:panel","label":"Panel","icon":"Server"}],
            "screens":[{"id":"panel","title":"Panel","nodes":[]}]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(
            listOf(
                TabDest.Native("home"),
                TabDest.Screen("panel"),
                TabDest.Native("settings")
            ),
            sh.tabs.map { it.dest }
        )
    }

    @Test
    fun noHomeShellGetsHomeFirstAndSettingsLast() {
        val shell = """{
            "tabs":[
                {"dest":"console","label":"Console","icon":"Server"},
                {"dest":"agent","label":"Agent","icon":"Server"}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(
            listOf(
                TabDest.Native("home"),
                TabDest.Native("console"),
                TabDest.Native("agent"),
                TabDest.Native("settings")
            ),
            sh.tabs.map { it.dest }
        )
    }

    @Test
    fun sevenForeignTabsAreTrimmedToFitRecoveryTabs() {
        val features = "[${FeatureTestSupport.feature()}]"
        val shell = """{
            "tabs":[
                {"dest":"deployments","label":"Deploy","icon":"Squares"},
                {"dest":"console","label":"Console","icon":"Squares"},
                {"dest":"agent","label":"Agent","icon":"Squares"},
                {"dest":"templates","label":"Templates","icon":"Squares"},
                {"dest":"settings","label":"Prefs","icon":"Squares"},
                {"dest":"feature:watch-sessions","label":"Watch","icon":"Globe"},
                {"dest":"screen:panel","label":"Panel","icon":"Server"}
            ],
            "screens":[{"id":"panel","title":"Panel","nodes":[]}]
        }"""
        val spec = accepted(shellDoc(shell, features))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(FeatureGrammar.MAX_TABS, sh.tabs.size)
        assertEquals(TabDest.Native("home"), sh.tabs.first().dest)
        assertEquals(TabDest.Native("settings"), sh.tabs.last().dest)
        // The trailing non-home tab is the one dropped to fit.
        assertFalse(sh.tabs.any { it.dest == TabDest.Screen("panel") })
        assertTrue(sh.tabs.any { it.dest == TabDest.Feature("watch-sessions") })
    }

    @Test
    fun shellWithHomeTabIsLeftExactlyAsPublished() {
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"console","label":"Console","icon":"Server"}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(
            listOf(TabDest.Native("home"), TabDest.Native("console")),
            sh.tabs.map { it.dest }
        )
        assertEquals(listOf("Host", "Console"), sh.tabs.map { it.label })
    }

    @Test
    fun existingSettingsTabIsReusedNotDuplicated() {
        val shell = """{
            "tabs":[
                {"dest":"settings","label":"Prefs","icon":"Squares"},
                {"dest":"console","label":"Console","icon":"Server"}
            ]
        }"""
        val spec = accepted(shellDoc(shell))
        val sh = spec.shell ?: throw AssertionError("shell missing")
        assertEquals(
            listOf(
                TabDest.Native("home"),
                TabDest.Native("console"),
                TabDest.Native("settings")
            ),
            sh.tabs.map { it.dest }
        )
        // The published settings tab keeps its own label, moved last.
        assertEquals("Prefs", sh.tabs.last().label)
    }
}
