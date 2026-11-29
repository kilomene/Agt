package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Grammar generation 4 execution: the create actions pass every
 * form param through to DeploymentOps, the template param form
 * of createFromTemplate resolves its template id from the screen
 * params, nav.screen carries its resolved params into the
 * navigation target, and nav.diagnostics reaches the compiled
 * diagnostics surface. As everywhere in this suite, actions ride
 * in buttons so execution-time revalidation sees them in the
 * spec that carries them.
 */
class Gen4ExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class RecordingOps : DeploymentOps {
        val calls = mutableListOf<String>()
        var templateParams: Map<String, String>? = null
        var gitParams: Map<String, String>? = null
        var bundleParams: Map<String, String>? = null

        override fun exists(id: String): Boolean = id == "dep-1"
        override fun start(id: String): String = "started"
        override fun stop(id: String): String = "stopped"
        override fun restart(id: String): String = "restarted"
        override fun snapshot(id: String): String = "snapshot saved"
        override fun delete(id: String, windowDays: Int): String = "deleted"
        override fun createFromTemplate(
            templateId: String,
            params: Map<String, String>
        ): String {
            calls.add("create:$templateId")
            templateParams = params
            return "created"
        }

        override fun createFromGit(params: Map<String, String>): String {
            calls.add("createFromGit")
            gitParams = params
            return "created from git"
        }

        override fun createFromBundle(params: Map<String, String>): String {
            calls.add("createFromBundle")
            bundleParams = params
            return "created from bundle"
        }
    }

    private fun executor(ops: RecordingOps) = ActionExecutor(
        CapabilityRegistry(emptyList()), ops,
        ActionLog(File(tmp.root, "log-${System.nanoTime()}.jsonl")),
        dataEnv = EmptyDataEnv,
        offlineQueue = null,
        online = { true }
    )

    private fun feature(actions: List<FeatureAction>) = ValidatedFeature(
        id = "gen4-feature", title = "Gen4", icon = "Globe",
        iconWasSubstituted = false, version = 1, minCoreVersion = null,
        requires = FeatureRequires(),
        nodes = actions.map { FeatureNode.Button("Run", null, it) },
        hiddenByCoreVersion = false, disabled = false
    )

    private fun specOf(f: ValidatedFeature) = ValidatedSpec(
        specFormat = 5, specVersion = 7, deviceId = "agt-test-device",
        issuedAt = 1700000000, minCoreVersion = 34, rollbackOf = null,
        disabledIds = emptySet(), features = listOf(f),
        rejectedFeatures = emptyList(), nodeNotes = emptyList(),
        shell = null, gen2 = ValidatedGen2()
    )

    private fun run(
        ex: ActionExecutor,
        f: ValidatedFeature,
        action: FeatureAction,
        fields: Map<String, String> = emptyMap(),
        screenParams: Map<String, String> = emptyMap()
    ): ActionExecutor.Outcome {
        val prepared = ex.prepare(
            f, 7, action, fields, ActionModifiers.NONE, emptyMap(),
            screenParams = screenParams
        ) ?: error("prepare failed")
        return ex.executePrepared(prepared) { specOf(f) }
    }

    @Test
    fun createFromGitPassesEveryParamThrough() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val action = DeploymentCreateFull(
            "git",
            mapOf(
                "name" to ParamValue.FromField("name"),
                "gitUrl" to ParamValue.FromField("gitUrl"),
                "runtime" to ParamValue.FromField("runtime"),
                "command" to ParamValue.FromField("command"),
                "port" to ParamValue.FromField("port"),
                "env" to ParamValue.FromField("env"),
                "autoRestart" to ParamValue.FromField("autoRestart"),
                "batteryGuard" to ParamValue.FromField("batteryGuard")
            )
        )
        val f = feature(listOf(action))
        val out = run(
            ex, f, action,
            fields = mapOf(
                "name" to "Site",
                "gitUrl" to "https://github.com/a/b",
                "runtime" to "node18",
                "command" to "npm start",
                "port" to "3000",
                "env" to """{"A":"1"}""",
                "autoRestart" to "true",
                "batteryGuard" to "false"
            )
        )
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(listOf("createFromGit"), ops.calls)
        assertEquals("Site", ops.gitParams?.get("name"))
        assertEquals("https://github.com/a/b", ops.gitParams?.get("gitUrl"))
        assertEquals("node18", ops.gitParams?.get("runtime"))
        assertEquals("3000", ops.gitParams?.get("port"))
        assertEquals("""{"A":"1"}""", ops.gitParams?.get("env"))
        assertEquals("true", ops.gitParams?.get("autoRestart"))
        assertEquals("false", ops.gitParams?.get("batteryGuard"))
    }

    @Test
    fun createFromBundlePassesParamsThrough() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val action = DeploymentCreateFull(
            "bundle",
            mapOf(
                "name" to ParamValue.Literal("Bundle Site"),
                "bundle" to ParamValue.FromField("bundle")
            )
        )
        val f = feature(listOf(action))
        run(ex, f, action, fields = mapOf("bundle" to "/data/staging/b.zip"))
        assertEquals(listOf("createFromBundle"), ops.calls)
        assertEquals("Bundle Site", ops.bundleParams?.get("name"))
        assertEquals("/data/staging/b.zip", ops.bundleParams?.get("bundle"))
    }

    @Test
    fun createFromTemplateCarriesToggleParams() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val action = DeploymentCreate(
            "tpl-node",
            mapOf(
                "name" to ParamValue.FromField("name"),
                "autoRestart" to ParamValue.FromField("autoRestart"),
                "batteryGuard" to ParamValue.FromField("batteryGuard")
            )
        )
        val f = feature(listOf(action))
        run(
            ex, f, action,
            fields = mapOf(
                "name" to "From Template",
                "autoRestart" to "false",
                "batteryGuard" to "false"
            )
        )
        assertEquals(listOf("create:tpl-node"), ops.calls)
        // The executor passes the toggles through verbatim; the
        // runtime ops layer turns an absent toggle into true and
        // an explicit "false" into false (the generation 4 fix
        // for the silent battery-guard-off defect).
        assertEquals("false", ops.templateParams?.get("autoRestart"))
        assertEquals("false", ops.templateParams?.get("batteryGuard"))
    }

    @Test
    fun createFromTemplateResolvesTemplateParam() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val action = DeploymentCreate(
            "",
            mapOf("name" to ParamValue.FromField("name")),
            templateParam = "template"
        )
        val f = feature(listOf(action))
        val out = run(
            ex, f, action,
            fields = mapOf("name" to "Templated"),
            screenParams = mapOf("template" to "tpl-python")
        )
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(listOf("create:tpl-python"), ops.calls)
    }

    @Test
    fun navScreenCarriesResolvedParams() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val action = NavScreen(
            "deployment-detail",
            mapOf("deployment" to Gen2Value.Lit("dep-9"))
        )
        val f = feature(listOf(action))
        val out = run(ex, f, action)
        val target = (out as ActionExecutor.Outcome.Navigate).target
            as NavTarget.Screen
        assertEquals("deployment-detail", target.screenId)
        assertEquals(mapOf("deployment" to "dep-9"), target.params)
    }

    @Test
    fun navScreenParamFromCurrentScreenParams() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val action = NavScreen(
            "template-detail",
            mapOf("template" to Gen2Value.ParamRef("template"))
        )
        val f = feature(listOf(action))
        val out = run(
            ex, f, action,
            screenParams = mapOf("template" to "tpl-node")
        )
        val target = (out as ActionExecutor.Outcome.Navigate).target
            as NavTarget.Screen
        assertEquals(mapOf("template" to "tpl-node"), target.params)
    }

    @Test
    fun navDiagnosticsNavigates() {
        val ops = RecordingOps()
        val ex = executor(ops)
        val f = feature(listOf(NavDiagnostics))
        val out = run(ex, f, NavDiagnostics)
        val target = (out as ActionExecutor.Outcome.Navigate).target
        assertTrue(target is NavTarget.Diagnostics)
    }

    @Test
    fun createActionsRequireConfirmation() {
        val ex = executor(RecordingOps())
        assertTrue(
            ex.requiresConfirmation(
                DeploymentCreateFull("git", emptyMap()),
                ActionModifiers.NONE
            )
        )
        assertTrue(
            ex.requiresConfirmation(
                DeploymentCreateFull("bundle", emptyMap()),
                ActionModifiers.NONE
            )
        )
    }
}
