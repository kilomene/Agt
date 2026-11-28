package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Grammar generation 2 execution: the new action outcomes, the
 * form gate at prepare time, chain ordering, the soft-delete
 * path through DeploymentOps, and the offline queue (queued
 * while offline, drained and revalidated on reconnect, dropped
 * when the spec no longer carries the action).
 */
class Gen2ExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeOps : DeploymentOps {
        val calls = mutableListOf<String>()
        override fun exists(id: String): Boolean = id == "dep-1"
        override fun start(id: String): String { calls.add("start:$id"); return "started" }
        override fun stop(id: String): String { calls.add("stop:$id"); return "stopped" }
        override fun restart(id: String): String { calls.add("restart:$id"); return "restarted" }
        override fun snapshot(id: String): String { calls.add("snapshot:$id"); return "snapshot saved" }
        override fun delete(id: String, windowDays: Int): String {
            calls.add("delete:$id:$windowDays")
            return "deleted"
        }
        override fun createFromTemplate(templateId: String, params: Map<String, String>): String {
            calls.add("create:$templateId")
            return "created"
        }
    }

    private class MemoryQueue : PreparedActionQueue {
        val items = mutableListOf<QueueEntry>()
        override fun enqueue(entry: QueueEntry) { items.add(entry) }
        override fun entries(): List<QueueEntry> = items.toList()
        override fun remove(id: String) { items.removeAll { it.id == id } }
    }

    private fun feature(nodes: List<FeatureNode>) = ValidatedFeature(
        id = "gen2-feature", title = "Gen2", icon = "Globe",
        iconWasSubstituted = false, version = 1, minCoreVersion = null,
        requires = FeatureRequires(), nodes = nodes,
        hiddenByCoreVersion = false, disabled = false
    )

    private fun executor(
        ops: FakeOps = FakeOps(),
        queue: PreparedActionQueue? = null,
        online: () -> Boolean = { true }
    ) = ActionExecutor(
        CapabilityRegistry(emptyList()), ops,
        ActionLog(File(tmp.root, "log-${System.nanoTime()}.jsonl")),
        dataEnv = EmptyDataEnv,
        offlineQueue = queue,
        online = online
    )

    private fun specOf(f: ValidatedFeature) = ValidatedSpec(
        specFormat = 3, specVersion = 5, deviceId = "agt-test-device",
        issuedAt = 1700000000, minCoreVersion = 32, rollbackOf = null,
        disabledIds = emptySet(), features = listOf(f),
        rejectedFeatures = emptyList(), nodeNotes = emptyList(),
        shell = null, gen2 = ValidatedGen2()
    )

    @Test
    fun clipboardShareToastDialogMenuOutcomes() {
        val ex = executor()
        // Each action rides in a button, exactly as a real spec
        // carries it: execution-time revalidation only authorizes
        // actions the current spec actually contains.
        val actions = listOf(
            ClipboardCopy(Gen2Value.Template("hello {item.x}")),
            ShareText(Gen2Value.Lit("share me")),
            ToastShow(Gen2Value.Lit("hi there")),
            DialogOpen("confirm-box"),
            MenuOpen("m1"),
            ScreenRefresh,
            NavScreen("other-screen")
        )
        val f = feature(actions.map { FeatureNode.Button("Run", null, it) })
        fun run(action: FeatureAction): ActionExecutor.Outcome {
            val prepared = ex.prepare(f, 5, action, emptyMap()) ?: error("prepare failed")
            return ex.executePrepared(prepared) { specOf(f) }
        }
        val copy = run(actions[0])
        assertTrue(copy is ActionExecutor.Outcome.CopyText)
        val share = run(actions[1])
        assertEquals("share me", (share as ActionExecutor.Outcome.ShareText).text)
        val toast = run(actions[2])
        assertEquals("hi there", (toast as ActionExecutor.Outcome.Message).text)
        val dialog = run(actions[3])
        assertEquals("confirm-box", (dialog as ActionExecutor.Outcome.OpenDialog).dialogId)
        val menu = run(actions[4])
        assertEquals("m1", (menu as ActionExecutor.Outcome.OpenMenu).menuId)
        val refresh = run(actions[5])
        assertTrue(refresh is ActionExecutor.Outcome.Refresh)
        val nav = run(actions[6])
        assertEquals(
            "other-screen",
            ((nav as ActionExecutor.Outcome.Navigate).target as NavTarget.Screen).screenId
        )
    }

    @Test
    fun listMoveProducesAMoveOutcome() {
        val ex = executor()
        val action = ListMove("gen2-feature:0", IdRef.FromItem("id"), -1)
        val list = ListNode(
            listKey = "gen2-feature:0",
            query = Query("deployments"),
            itemTemplate = emptyList(),
            tapAction = null,
            menu = listOf(MenuItemDef("Move up", null, action))
        )
        val f = feature(listOf(list))
        val prepared = ex.prepare(f, 5, action, emptyMap(), ActionModifiers.NONE, mapOf("id" to "dep-9"))
            ?: error("prepare failed")
        val out = ex.executePrepared(prepared) { specOf(f) }
        val move = out as ActionExecutor.Outcome.MoveInList
        assertEquals("gen2-feature:0", move.listKey)
        assertEquals("dep-9", move.itemId)
        assertEquals(-1, move.direction)
    }

    @Test
    fun deploymentDeleteConfirmsAndSoftDeletes() {
        val ops = FakeOps()
        val ex = executor(ops)
        val action = DeploymentRefAction("deployment.delete", IdRef.Fixed("dep-1"), windowDays = 3)
        val f = feature(listOf(FeatureNode.Button("Delete", null, action)))
        assertTrue(ex.requiresConfirmation(action))
        val prepared = ex.prepare(f, 5, action, emptyMap()) ?: error("prepare failed")
        val out = ex.executePrepared(prepared) { specOf(f) }
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(listOf("delete:dep-1:3"), ops.calls)
    }

    @Test
    fun formSubmitGatesOnValidation() {
        val ex = executor()
        val nameField = FeatureNode.Field(
            "name", "Name", "text", null, FieldExtras(required = true)
        )
        val form = FormNode(
            id = "deploy-form",
            children = listOf(nameField),
            submitLabel = "Go",
            submitAction = ToastShow(Gen2Value.Template("hello {name}"))
        )
        val f = feature(listOf(form))
        val submit = FormSubmit("deploy-form", form.submitAction!!, ActionModifiers.NONE)
        // Empty required field: prepare refuses, nothing executes.
        assertNull(ex.prepare(f, 5, submit, mapOf("name" to "")))
        // Filled: the wrapped action runs with the field snapshot.
        val prepared = ex.prepare(f, 5, submit, mapOf("name" to "nova"))
            ?: error("prepare failed")
        val out = ex.executePrepared(prepared) { specOf(f) }
        assertEquals("hello nova", (out as ActionExecutor.Outcome.Message).text)
    }

    @Test
    fun chainRunsStepsInOrder() {
        val ops = FakeOps()
        val ex = executor(ops)
        val chain = ActionChain(
            listOf(
                ActionChain.Step(
                    DeploymentRefAction("deployment.start", IdRef.Fixed("dep-1")),
                    ActionModifiers.NONE
                ),
                ActionChain.Step(
                    DeploymentRefAction("deployment.stop", IdRef.Fixed("dep-1")),
                    ActionModifiers.NONE
                )
            )
        )
        val f = feature(listOf(FeatureNode.Button("Run chain", null, chain)))
        val prepared = ex.prepare(f, 5, chain, emptyMap()) ?: error("prepare failed")
        ex.executePrepared(prepared) { specOf(f) }
        assertEquals(listOf("start:dep-1", "stop:dep-1"), ops.calls)
    }

    @Test
    fun offlineActionsQueueAndDrainOnReconnect() {
        val ops = FakeOps()
        val queue = MemoryQueue()
        var onlineNow = false
        val ex = executor(ops, queue) { onlineNow }
        val button = FeatureNode.Button(
            "Start", null,
            DeploymentRefAction("deployment.start", IdRef.Fixed("dep-1"))
        )
        val f = feature(listOf(button))
        val mods = ActionModifiers(queueWhenOnline = true)
        val prepared = ex.prepare(
            f, 5, button.action, emptyMap(), mods
        ) ?: error("prepare failed")
        val out = ex.executePrepared(prepared) { specOf(f) }
        assertTrue(out is ActionExecutor.Outcome.Message)
        assertEquals(emptyList<String>(), ops.calls)
        assertEquals(1, queue.items.size)
        // Back online: the drain revalidates against the current
        // spec and runs the action exactly once.
        onlineNow = true
        val drained = ex.drainQueue { specOf(f) }
        assertEquals(1, drained)
        assertEquals(listOf("start:dep-1"), ops.calls)
        assertTrue(queue.items.isEmpty())
    }

    @Test
    fun queuedActionsAreDroppedWhenTheSpecMovesOn() {
        val ops = FakeOps()
        val queue = MemoryQueue()
        var onlineNow = false
        val ex = executor(ops, queue) { onlineNow }
        val button = FeatureNode.Button(
            "Start", null,
            DeploymentRefAction("deployment.start", IdRef.Fixed("dep-1"))
        )
        val f = feature(listOf(button))
        val prepared = ex.prepare(
            f, 5, button.action, emptyMap(), ActionModifiers(queueWhenOnline = true)
        ) ?: error("prepare failed")
        ex.executePrepared(prepared) { specOf(f) }
        assertEquals(1, queue.items.size)
        // The new spec no longer carries the feature at all: the
        // queued entry is dropped, never executed.
        onlineNow = true
        val drained = ex.drainQueue { specOf(feature(emptyList())).copy(features = emptyList()) }
        assertEquals(0, drained)
        assertEquals(emptyList<String>(), ops.calls)
        assertTrue(queue.items.isEmpty())
    }
}
