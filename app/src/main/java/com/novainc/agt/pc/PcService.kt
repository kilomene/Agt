package com.novainc.agt.pc

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.novainc.agt.dashboard.ActionResult
import com.novainc.agt.dashboard.PcApprovalView
import com.novainc.agt.dashboard.PcFileView
import com.novainc.agt.dashboard.PcPageView
import com.novainc.agt.dashboard.PcProgramView
import com.novainc.agt.dashboard.PcRootStepView
import com.novainc.agt.dashboard.PcUsbView
import java.util.Base64

/**
 * The one door the dashboard and the signed job road share
 * for the paired computer, so every surface tells the same
 * truth. Job answers are bounded here, payload problems
 * are named here, and an approval the node holds for the
 * owner passes through plainly with its whole record.
 */
class PcService(private val client: PcNodeClient) {

    @Volatile private var lastTerminalCommand: String = ""
    @Volatile private var lastTerminalOutput: String = ""
    @Volatile private var lastScreenImage: String = ""
    @Volatile private var lastScreenNote: String = ""

    fun info() = client.info()

    // ---- signed job road ----

    fun job(kind: String, payload: JsonObject): JsonObject {
        return try {
            when (kind) {
                "pc_status" -> {
                    val info = client.info()
                    if (!info.paired) {
                        JsonObject().apply {
                            addProperty("paired", false)
                            addProperty("linkRoad", "none")
                            addProperty("pendingState", info.pendingState)
                        }
                    } else {
                        val status = client.rpc("status", JsonObject())
                        JsonObject().apply {
                            addProperty("paired", true)
                            addProperty("nodeName", info.nodeName.take(120))
                            addProperty("linkRoad", roadWord(status, info.linkRoad))
                            add("status", bound(status) as JsonObject)
                        }
                    }
                }
                "pc_pair_begin" -> {
                    val address = payload.text("address")
                    val code = payload.text("code")
                    if (address.isBlank()) return fail("address is required")
                    if (code.isBlank()) return fail("code is required")
                    bound(client.pairBegin(address, code)) as JsonObject
                }
                "pc_pair_status" ->
                    bound(client.pairStatus()) as JsonObject
                "pc_files_list" -> rpcBounded("files.list", params(payload, "path"))
                "pc_files_read" -> {
                    if (payload.text("path").isBlank()) {
                        return fail("path is required")
                    }
                    rpcBounded("files.read", params(payload, "path"))
                }
                "pc_files_write" -> {
                    if (payload.text("path").isBlank()) {
                        return fail("path is required")
                    }
                    if (!payload.has("content")) {
                        return fail("content is required")
                    }
                    rpcBounded(
                        "files.write",
                        JsonObject().apply {
                            addProperty("path", payload.text("path"))
                            val encoded = payload.text("dataBase64")
                            if (encoded.isNotEmpty()) {
                                addProperty("dataBase64", encoded)
                            } else {
                                addProperty(
                                    "dataBase64",
                                    Base64.getEncoder().encodeToString(
                                        payload.text("content")
                                            .toByteArray(Charsets.UTF_8)
                                    )
                                )
                            }
                            payload.get("approvalId")?.let {
                                add("approvalId", it)
                            }
                        }
                    )
                }
                "pc_files_search" -> {
                    if (payload.text("query").isBlank()) {
                        return fail("query is required")
                    }
                    rpcBounded(
                        "files.search",
                        JsonObject().apply {
                            addProperty("query", payload.text("query"))
                            addProperty(
                                "root",
                                payload.text("root")
                                    .ifEmpty { payload.text("path") }
                            )
                        }
                    )
                }
                "pc_files_delete" -> {
                    if (payload.text("path").isBlank()) {
                        return fail("path is required")
                    }
                    rpcBounded(
                        "files.delete", params(payload, "path", "approvalId")
                    )
                }
                "pc_terminal" -> {
                    if (payload.text("command").isBlank()) {
                        return fail("command is required")
                    }
                    rpcBounded(
                        "terminal.run",
                        JsonObject().apply {
                            addProperty("command", payload.text("command"))
                            val timeout = payload.get("timeoutSeconds")
                                ?: payload.get("timeoutSec")
                            if (timeout != null && !timeout.isJsonNull) {
                                add("timeoutSeconds", timeout)
                            }
                            payload.get("approvalId")?.let {
                                add("approvalId", it)
                            }
                        }
                    )
                }
                "pc_programs" -> rpcBounded("programs.list", JsonObject())
                "pc_program_stop" -> {
                    if (payload.text("pid").isBlank() &&
                        payload.text("name").isBlank() &&
                        !payload.has("pid")
                    ) {
                        return fail("pid or name is required")
                    }
                    rpcBounded(
                        "programs.stop",
                        JsonObject().apply {
                            val pid = payload.text("pid").toIntOrNull()
                                ?: try {
                                    payload.get("pid")?.asInt
                                } catch (e: Exception) {
                                    null
                                }
                            if (pid != null) addProperty("pid", pid)
                            addProperty("name", payload.text("name"))
                            payload.get("approvalId")?.let {
                                add("approvalId", it)
                            }
                        }
                    )
                }
                "pc_usb" -> rpcBounded("usb.list", JsonObject())
                "pc_tools" -> rpcBounded("tools.check", JsonObject())
                "pc_root_status" -> rpcBounded("root.status", JsonObject())
                "pc_root_begin" -> rpcBounded(
                    "root.begin",
                    params(payload, "imagePath", "dryRun", "approvalId")
                )
                "pc_root_step" -> {
                    if (payload.text("step").isBlank() &&
                        !payload.has("step")
                    ) {
                        return fail("step is required")
                    }
                    rpcBounded(
                        "root.step",
                        JsonObject().apply {
                            val step = payload.text("step").toIntOrNull()
                                ?: try {
                                    payload.get("step")?.asInt
                                } catch (e: Exception) {
                                    null
                                }
                            if (step != null) addProperty("step", step)
                            payload.get("approvalId")?.let {
                                add("approvalId", it)
                            }
                        }
                    )
                }
                "pc_approvals" -> rpcBounded("approvals.list", JsonObject())
                "pc_approval_decide" -> {
                    if (payload.text("approvalId").isBlank()) {
                        return fail("approvalId is required")
                    }
                    if (!payload.has("approve")) {
                        return fail("approve is required")
                    }
                    rpcBounded(
                        "approvals.decide",
                        params(
                            payload, "approvalId", "approve",
                            "wipeConfirmed"
                        )
                    )
                }
                "pc_unpair" -> bound(client.unpair()) as JsonObject
                else -> fail("unknown pc job kind")
            }
        } catch (e: PcApprovalRequired) {
            JsonObject().apply {
                addProperty("error", "approval_required")
                add("approval", bound(e.approval))
            }
        } catch (e: PcNodeException) {
            JsonObject().apply {
                addProperty("error", e.code)
                addProperty("message", (e.message ?: "").take(400))
            }
        } catch (e: Exception) {
            fail("The paired computer job failed.")
        }
    }

    private fun rpcBounded(method: String, params: JsonObject): JsonObject =
        bound(client.rpc(method, params)) as JsonObject

    private fun params(payload: JsonObject, vararg keys: String): JsonObject {
        val out = JsonObject()
        for (key in keys) {
            val value = payload.get(key)
            if (value != null && !value.isJsonNull) out.add(key, value)
        }
        return out
    }

    private fun fail(message: String): JsonObject =
        JsonObject().apply { addProperty("error", message.take(300)) }

    /** Bound one node answer for the job road: long text is
     * cut with a marker, long lists are cut, and deep
     * nesting stops. Screen pictures stay whole enough to
     * use and nothing unbounded rides back. */
    internal fun bound(element: JsonElement, depth: Int = 0): JsonElement {
        return when {
            element.isJsonObject -> {
                val out = JsonObject()
                if (depth > 6) return out
                for ((key, value) in element.asJsonObject.entrySet()) {
                    out.add(key, bound(value, depth + 1))
                }
                out
            }
            element.isJsonArray -> {
                val out = JsonArray()
                for (item in element.asJsonArray.take(200)) {
                    out.add(bound(item, depth + 1))
                }
                out
            }
            element.isJsonPrimitive && element.asJsonPrimitive.isString -> {
                val text = element.asString
                val cap = if (text.length > 4000 &&
                    looksLikePicture(text)
                ) {
                    2_000_000
                } else {
                    60_000
                }
                if (text.length <= cap) {
                    element
                } else {
                    com.google.gson.JsonPrimitive(
                        text.take(cap) + "\n[cut here, the full answer was longer]"
                    )
                }
            }
            else -> element
        }
    }

    private fun looksLikePicture(text: String): Boolean =
        text.startsWith("data:image/") ||
            text.startsWith("iVBORw0KGgo") ||
            text.startsWith("/9j/")

    // ---- dashboard page shaping ----

    fun page(section: String, query: Map<String, String>): PcPageView {
        val info = client.info()
        if (!info.paired) {
            return PcPageView.unpaired(
                section = section,
                pendingState = info.pendingState,
                pendingNodeName = info.pendingNodeName,
                address = info.address
            )
        }
        var error = ""
        var status = JsonObject()
        try {
            status = client.rpc("status", JsonObject())
        } catch (e: PcApprovalRequired) {
            error = "The computer is holding an action for your word. " +
                "Open approvals to decide."
        } catch (e: PcNodeException) {
            error = e.message ?: "The computer did not answer."
        } catch (e: Exception) {
            error = "The computer did not answer."
        }
        var approvals = emptyList<PcApprovalView>()
        if (section == "approvals" || section == "home") {
            approvals = try {
                approvalViews(client.rpc("approvals.list", JsonObject()))
            } catch (e: Exception) {
                approvals
            }
        }
        val base = PcPageView(
            section = section,
            paired = true,
            nodeName = firstText(status, "nodeName", "computerName")
                .ifEmpty { info.nodeName },
            address = info.address,
            linkRoad = roadWord(status, info.linkRoad),
            nodeState = firstText(status, "state", "nodeState", "nodeWords", "status")
                .ifEmpty { if (error.isEmpty()) "Ready" else "Not answering" },
            approvalCount = approvals.size,
            cpuPercent = firstDouble(status, "cpuPercent", "processorPercent"),
            memoryFreeBytes = firstLong(
                status, "memoryFreeBytes", "ramFreeBytes"
            ),
            memoryTotalBytes = firstLong(
                status, "memoryTotalBytes", "ramTotalBytes"
            ),
            driveFreeBytes = firstLong(
                status, "driveFreeBytes", "diskFreeBytes", "storageFreeBytes"
            ),
            driveTotalBytes = firstLong(
                status, "driveTotalBytes", "diskTotalBytes", "storageTotalBytes"
            ),
            pendingState = info.pendingState,
            pendingNodeName = info.pendingNodeName,
            error = error,
            filesPath = query["path"] ?: "",
            files = emptyList(),
            fileReadPath = "",
            fileContent = "",
            searchQuery = query["q"] ?: "",
            searchHits = emptyList(),
            terminalCommand = lastTerminalCommand,
            terminalOutput = lastTerminalOutput,
            programs = emptyList(),
            screenImage = lastScreenImage,
            screenNote = lastScreenNote,
            usbDevices = emptyList(),
            toolsText = "",
            approvals = approvals,
            rootSteps = emptyList(),
            rootNote = ""
        )
        if (error.isNotEmpty() && section != "home") {
            return base.copy(rootSteps = rootStepViews(JsonObject()))
        }
        return try {
            when (section) {
                "files" -> {
                    val path = query["path"] ?: ""
                    val listing = client.rpc(
                        "files.list",
                        JsonObject().apply { addProperty("path", path) }
                    )
                    var readPath = ""
                    var content = ""
                    val read = query["read"] ?: ""
                    if (read.isNotEmpty()) {
                        val answer = client.rpc(
                            "files.read",
                            JsonObject().apply { addProperty("path", read) }
                        )
                        readPath = read
                        content = firstText(answer, "content", "text")
                            .ifEmpty {
                                try {
                                    String(
                                        Base64.getDecoder().decode(
                                            answer.text("dataBase64")
                                        ),
                                        Charsets.UTF_8
                                    )
                                } catch (e: Exception) {
                                    ""
                                }
                            }
                            .take(60_000)
                    }
                    var hits = emptyList<PcFileView>()
                    val q = query["q"] ?: ""
                    if (q.isNotEmpty()) {
                        val found = client.rpc(
                            "files.search",
                            JsonObject().apply {
                                addProperty("query", q)
                                addProperty("root", path)
                            }
                        )
                        hits = fileViews(found)
                    }
                    base.copy(
                        files = fileViews(listing),
                        fileReadPath = readPath,
                        fileContent = content,
                        searchHits = hits
                    )
                }
                "programs" -> base.copy(
                    programs = programViews(
                        client.rpc("programs.list", JsonObject())
                    )
                )
                "usb" -> {
                    val devices = usbViews(
                        client.rpc("usb.list", JsonObject())
                    )
                    val tools = try {
                        toolsWords(client.rpc("tools.check", JsonObject()))
                    } catch (e: Exception) {
                        "The tools check did not answer."
                    }
                    base.copy(usbDevices = devices, toolsText = tools)
                }
                "root" -> {
                    val root = client.rpc("root.status", JsonObject())
                    base.copy(
                        rootSteps = rootStepViews(root),
                        rootNote = firstText(root, "words", "note", "message", "detail")
                    )
                }
                else -> base.copy(rootSteps = rootStepViews(JsonObject()))
            }
        } catch (e: PcApprovalRequired) {
            base.copy(
                error = "The computer is holding an action for your word. " +
                    "Open approvals to decide.",
                rootSteps = rootStepViews(JsonObject())
            )
        } catch (e: PcNodeException) {
            base.copy(
                error = e.message ?: "The computer did not answer.",
                rootSteps = rootStepViews(JsonObject())
            )
        } catch (e: Exception) {
            base.copy(
                error = "The computer did not answer.",
                rootSteps = rootStepViews(JsonObject())
            )
        }
    }

    // ---- dashboard actions ----

    fun action(op: String, fields: Map<String, String>): ActionResult {
        return try {
            when (op) {
                "pair_begin" -> {
                    val address = fields["address"]?.trim() ?: ""
                    val code = fields["code"]?.trim() ?: ""
                    if (address.isEmpty()) {
                        return ActionResult(false, "Type the computer address first.")
                    }
                    if (code.isEmpty()) {
                        return ActionResult(false, "Type the code from the computer screen.")
                    }
                    val answer = client.pairBegin(address, code)
                    val node = answer.text("nodeName")
                    ActionResult(
                        true,
                        "Claim sent to " + node + ". Confirm on the computer, " +
                            "then check the pair here."
                    )
                }
                "pair_status" -> {
                    val answer = client.pairStatus()
                    when (answer.text("state")) {
                        "confirmed" -> ActionResult(
                            true,
                            "Paired. The encrypted channel is open and this phone drives the node."
                        )
                        "refused" -> ActionResult(
                            false,
                            "The computer refused the pairing. Nothing was paired."
                        )
                        "expired" -> ActionResult(
                            false,
                            "That pairing code expired. Ask the computer for a fresh code."
                        )
                        "unpaired" -> ActionResult(
                            false, "No pairing is waiting right now."
                        )
                        else -> ActionResult(
                            true,
                            "Still waiting for the confirm on the computer."
                        )
                    }
                }
                "update_address" -> {
                    val address = fields["address"]?.trim() ?: ""
                    if (address.isEmpty()) {
                        return ActionResult(false, "Type the new computer address first.")
                    }
                    val answer = client.updateAddress(address)
                    ActionResult(
                        true,
                        "The pair moved to the " + answer.text("linkRoad") +
                            " road. Same keys, no pairing again."
                    )
                }
                "unpair" -> {
                    if (fields["confirm"] != "yes") {
                        return ActionResult(
                            false,
                            "Tick the confirm box to unpair. The keys are wiped at once."
                        )
                    }
                    val answer = client.unpair()
                    val note = answer.text("note")
                    ActionResult(
                        true,
                        if (note.isEmpty()) {
                            "Unpaired. The keys are wiped on both sides."
                        } else {
                            note
                        }
                    )
                }
                "files_write" -> {
                    val path = fields["path"]?.trim() ?: ""
                    if (path.isEmpty()) {
                        return ActionResult(false, "Type the file path on the computer.")
                    }
                    client.rpc("files.write", JsonObject().apply {
                        addProperty("path", path)
                        addProperty(
                            "dataBase64",
                            Base64.getEncoder().encodeToString(
                                (fields["content"] ?: "")
                                    .toByteArray(Charsets.UTF_8)
                            )
                        )
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(true, "Written on the computer: " + path)
                }
                "files_delete" -> {
                    val path = fields["path"]?.trim() ?: ""
                    if (path.isEmpty()) {
                        return ActionResult(false, "No file was named for delete.")
                    }
                    client.rpc("files.delete", JsonObject().apply {
                        addProperty("path", path)
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(true, "Deleted on the computer: " + path)
                }
                "terminal_run" -> {
                    val command = fields["command"]?.trim() ?: ""
                    if (command.isEmpty()) {
                        return ActionResult(false, "Type a command first.")
                    }
                    val answer = client.rpc("terminal.run", JsonObject().apply {
                        addProperty("command", command)
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    lastTerminalCommand = command
                    lastTerminalOutput = terminalWords(answer)
                    ActionResult(true, "The computer ran it. Output is below.")
                }
                "program_stop" -> {
                    val pid = fields["pid"]?.trim() ?: ""
                    val name = fields["name"]?.trim() ?: ""
                    if (pid.isEmpty() && name.isEmpty()) {
                        return ActionResult(false, "No program was named to stop.")
                    }
                    client.rpc("programs.stop", JsonObject().apply {
                        pid.toIntOrNull()?.let { addProperty("pid", it) }
                        if (name.isNotEmpty()) addProperty("name", name)
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(
                        true,
                        "Stop sent for " + name.ifEmpty { pid } + "."
                    )
                }
                "screen_capture" -> {
                    val answer = client.rpc("screen.capture", JsonObject())
                    val image = firstText(
                        answer, "dataBase64", "imageBase64", "pngBase64",
                        "jpegBase64", "dataUrl", "image"
                    )
                    if (image.isEmpty()) {
                        lastScreenNote =
                            "The computer answered without a picture."
                        ActionResult(false, lastScreenNote)
                    } else {
                        lastScreenImage = if (image.startsWith("data:image/")) {
                            image
                        } else if (image.startsWith("/9j/")) {
                            "data:image/jpeg;base64," + image
                        } else {
                            "data:image/png;base64," + image
                        }
                        val width = firstLong(answer, "width")
                        val height = firstLong(answer, "height")
                        lastScreenNote = if (width != null && height != null) {
                            "Screen " + width + " by " + height + ", just captured."
                        } else {
                            "Screen just captured."
                        }
                        ActionResult(true, lastScreenNote)
                    }
                }
                "input_mouse" -> {
                    val x = fields["x"]?.toIntOrNull()
                    val y = fields["y"]?.toIntOrNull()
                    if (x == null || y == null) {
                        return ActionResult(
                            false, "Mouse needs whole number x and y."
                        )
                    }
                    client.rpc("input.mouse", JsonObject().apply {
                        addProperty("x", x)
                        addProperty("y", y)
                        addProperty(
                            "action", fields["mouseAction"] ?: "click"
                        )
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(true, "Mouse sent to the computer.")
                }
                "input_keys" -> {
                    val keys = fields["keys"] ?: ""
                    if (keys.isEmpty()) {
                        return ActionResult(false, "Type the keys to send.")
                    }
                    client.rpc("input.keys", JsonObject().apply {
                        addProperty("text", keys)
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(true, "Keys sent to the computer.")
                }
                "approval_decide" -> {
                    val id = fields["approvalId"]?.trim() ?: ""
                    if (id.isEmpty()) {
                        return ActionResult(false, "No approval was named.")
                    }
                    val approve = fields["approve"] == "yes"
                    client.rpc("approvals.decide", JsonObject().apply {
                        addProperty("approvalId", id)
                        addProperty("approve", approve)
                        if (fields["wipeConfirmed"] == "yes") {
                            addProperty("wipeConfirmed", true)
                        }
                    })
                    ActionResult(
                        true,
                        if (approve) {
                            "Approved. That one action may now run, and the next powerful step asks again."
                        } else {
                            "Refused. Nothing ran."
                        }
                    )
                }
                "root_begin" -> {
                    if (fields["wipe"] != "yes") {
                        return ActionResult(
                            false,
                            "The ceremony stops here until the wipe is accepted. " +
                                "Unlocking wipes the phone like a new one."
                        )
                    }
                    val imagePath = fields["imagePath"]?.trim() ?: ""
                    if (imagePath.isEmpty()) {
                        return ActionResult(
                            false,
                            "Name the Magisk patched boot image file on the computer first."
                        )
                    }
                    client.rpc("root.begin", JsonObject().apply {
                        addProperty("imagePath", imagePath)
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(
                        true,
                        "The ceremony has begun. Every gate still waits for your word."
                    )
                }
                "root_step" -> {
                    val step = fields["step"]?.trim() ?: ""
                    if (step.isEmpty()) {
                        return ActionResult(false, "No step was named.")
                    }
                    client.rpc("root.step", JsonObject().apply {
                        step.toIntOrNull()?.let { addProperty("step", it) }
                        fields["approvalId"]?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(true, "Step sent to the computer: " + step)
                }
                "root_abort" -> {
                    client.rpc("root.abort", JsonObject())
                    ActionResult(
                        true,
                        "The ceremony is stopped. Nothing more will move."
                    )
                }
                else -> ActionResult(false, "Unknown PC action.")
            }
        } catch (e: PcApprovalRequired) {
            val approval = e.approval
            val action = approval.text("action")
                .ifEmpty { "A powerful action" }
            ActionResult(
                false,
                "Your word is needed first: " + action +
                    ". Open approvals to approve or refuse. Nothing ran yet."
            )
        } catch (e: PcNodeException) {
            ActionResult(false, e.message ?: "The computer refused that.")
        } catch (e: Exception) {
            ActionResult(false, "That PC action failed.")
        }
    }

    // ---- node answer shaping ----

    private fun roadWord(status: JsonObject, fallback: String): String {
        val named = firstText(status, "linkRoad", "road", "link")
            .lowercase()
        return when {
            named.contains("cord") || named.contains("usb") ||
                named.contains("tether") -> "cord"
            named.contains("wifi") || named.contains("wi fi") -> "wifi"
            named.contains("loopback") -> "loopback"
            else -> fallback
        }
    }

    private fun firstText(obj: JsonObject, vararg keys: String): String {
        for (key in keys) {
            val value = obj.text(key)
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    private fun firstLong(obj: JsonObject, vararg keys: String): Long? {
        for (key in keys) {
            try {
                val value = obj.get(key)
                if (value != null && value.isJsonPrimitive) {
                    return value.asLong
                }
            } catch (e: Exception) {
            }
        }
        return null
    }

    private fun firstDouble(obj: JsonObject, vararg keys: String): Double? {
        for (key in keys) {
            try {
                val value = obj.get(key)
                if (value != null && value.isJsonPrimitive) {
                    return value.asDouble
                }
            } catch (e: Exception) {
            }
        }
        return null
    }

    private fun arrayOf(obj: JsonObject, vararg keys: String): JsonArray {
        for (key in keys) {
            val value = obj.get(key)
            if (value != null && value.isJsonArray) return value.asJsonArray
        }
        val value = obj.get("value")
        if (value != null && value.isJsonArray) return value.asJsonArray
        return JsonArray()
    }

    private fun fileViews(obj: JsonObject): List<PcFileView> =
        arrayOf(obj, "entries", "files", "items", "results")
            .take(200)
            .mapNotNull { item ->
                if (!item.isJsonObject) return@mapNotNull null
                val entry = item.asJsonObject
                val path = firstText(entry, "path", "fullPath")
                val name = firstText(entry, "name")
                    .ifEmpty { path.substringAfterLast('/').substringAfterLast('\\') }
                if (name.isEmpty() && path.isEmpty()) {
                    return@mapNotNull null
                }
                val directory = try {
                    entry.get("directory")?.asBoolean
                        ?: entry.get("isDir")?.asBoolean
                        ?: entry.get("isDirectory")?.asBoolean
                        ?: firstText(entry, "kind", "type")
                            .contains("dir", true)
                } catch (e: Exception) {
                    false
                }
                PcFileView(
                    name = name,
                    path = path.ifEmpty { name },
                    directory = directory,
                    sizeBytes = firstLong(entry, "sizeBytes", "size") ?: 0L,
                    modifiedMs = firstLong(
                        entry, "modifiedMs", "modifiedAtMs"
                    ) ?: 0L
                )
            }

    private fun programViews(obj: JsonObject): List<PcProgramView> =
        arrayOf(obj, "programs", "processes", "items")
            .take(200)
            .mapNotNull { item ->
                if (!item.isJsonObject) return@mapNotNull null
                val entry = item.asJsonObject
                val name = firstText(entry, "name", "title", "command")
                if (name.isEmpty()) return@mapNotNull null
                val pid = firstText(entry, "pid", "id")
                    .ifEmpty {
                        firstLong(entry, "pid", "id")?.toString() ?: ""
                    }
                val memory = firstLong(entry, "memoryBytes")
                val detail = listOf(
                    firstText(entry, "state", "status"),
                    memory?.let { bytesWords(it) + " memory" }
                        ?: firstText(entry, "memory")
                ).filter { it.isNotEmpty() }.joinToString(", ")
                PcProgramView(pid = pid, name = name, detail = detail)
            }

    private fun usbViews(obj: JsonObject): List<PcUsbView> =
        arrayOf(obj, "devices", "usb", "items")
            .take(100)
            .mapNotNull { item ->
                if (item.isJsonPrimitive) {
                    return@mapNotNull PcUsbView(item.asString, "")
                }
                if (!item.isJsonObject) return@mapNotNull null
                val entry = item.asJsonObject
                val name = firstText(entry, "name", "description", "id")
                if (name.isEmpty()) return@mapNotNull null
                val detail = listOf(
                    firstText(entry, "kind", "className", "type"),
                    firstText(
                        entry, "driver", "driverState", "state", "status"
                    ),
                    firstText(entry, "vendorProduct", "vendorId", "id")
                ).filter { it.isNotEmpty() }.joinToString(", ")
                PcUsbView(name = name, detail = detail)
            }

    private fun approvalViews(obj: JsonObject): List<PcApprovalView> =
        arrayOf(obj, "approvals", "pending", "items")
            .take(50)
            .mapNotNull { item ->
                if (!item.isJsonObject) return@mapNotNull null
                val entry = item.asJsonObject
                val id = firstText(entry, "id", "approvalId")
                if (id.isEmpty()) return@mapNotNull null
                PcApprovalView(
                    id = id,
                    action = firstText(entry, "action", "title")
                        .ifEmpty { "A powerful action" },
                    target = firstText(entry, "target"),
                    consequence = firstText(entry, "consequence", "detail"),
                    expiresAt = firstText(entry, "expiresAt", "expires")
                )
            }

    private fun toolsWords(obj: JsonObject): String {
        val lines = mutableListOf<String>()
        for ((key, value) in obj.entrySet()) {
            when {
                value.isJsonPrimitive -> lines += key + ": " +
                    value.asString.take(200)
                value.isJsonObject -> {
                    val inner = value.asJsonObject
                    val state = firstText(
                        inner, "words", "state", "status", "version",
                        "detail"
                    )
                    if (state.isNotEmpty()) lines += key + ": " + state
                }
            }
            if (lines.size >= 20) break
        }
        return lines.joinToString("\n")
            .ifEmpty { "The computer reported no tool readings." }
    }

    private fun terminalWords(answer: JsonObject): String {
        val out = firstText(answer, "output", "stdout", "text")
        val err = firstText(answer, "stderr", "errorText")
        val exit = firstLong(answer, "exitCode", "exit")
        val parts = mutableListOf<String>()
        if (out.isNotEmpty()) parts += out
        if (err.isNotEmpty()) parts += err
        if (exit != null) parts += "Exit code " + exit
        return parts.joinToString("\n").take(60_000)
            .ifEmpty { "The command finished with no output." }
    }

    /** The six ceremony steps in the words the owner
     * approved. States come from the node when it reports
     * them, matched by order, and read waiting otherwise.
     * The names are the ceremony definition, never a claim
     * that a step has run. */
    private fun rootStepViews(root: JsonObject): List<PcRootStepView> {
        val ceremony = root.get("ceremony")
        val reported = if (ceremony != null && ceremony.isJsonObject) {
            arrayOf(ceremony.asJsonObject, "steps")
        } else {
            arrayOf(root, "steps")
        }
        val definitions = listOf(
            "Drivers checked on the computer" to
                "ADB and fastboot drivers are present and the phone answers on the cord.",
            "Phone seen in fastboot" to
                "The computer sees the phone in fastboot mode, named plainly, ready for the unlock tool.",
            "Mi Unlock, your sign in, your word" to
                "The unlock tool opens on the computer. You sign in to your Mi account yourself and approve the unlock. Phoenix never sees the password, and nothing moves until you say go.",
            "Flash the Magisk patched boot image" to
                "The patched image made for this exact phone build is written by fastboot, then read back and checked before the phone restarts.",
            "Verify root on the phone" to
                "The phone restarts, AGT asks for root once, you grant it on the phone screen, and AGT proves root with a real command.",
            "Wake the root tier RAM reliever" to
                "The deep reliever inside the phone system wakes. It will never kill AGT."
        )
        return definitions.mapIndexed { index, definition ->
            var state = "waiting"
            var detail = definition.second
            val item = if (index < reported.size()) reported.get(index) else null
            if (item != null && item.isJsonObject) {
                val entry = item.asJsonObject
                val named = firstText(entry, "state", "status").lowercase()
                state = when {
                    named.contains("done") || named.contains("complete") ||
                        named.contains("ok") -> "done"
                    named.contains("now") || named.contains("running") ||
                        named.contains("active") || named.contains("word") ||
                        named.contains("gate") || named.contains("approval") ->
                        "now"
                    named.contains("fail") || named.contains("error") ||
                        named.contains("stop") -> "failed"
                    else -> "waiting"
                }
                val reportedDetail = firstText(entry, "detail", "note", "words")
                if (reportedDetail.isNotEmpty()) detail = reportedDetail
            }
            PcRootStepView(
                title = definition.first,
                detail = detail,
                state = state
            )
        }
    }

    private fun bytesWords(value: Long): String {
        if (value <= 0) return "0 B"
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var amount = value.toDouble()
        var unit = 0
        while (amount >= 1024 && unit < units.lastIndex) {
            amount /= 1024
            unit += 1
        }
        val text = if (unit == 0) {
            value.toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", amount)
        }
        return text + " " + units[unit]
    }

    companion object {
        val JOB_KINDS = setOf(
            "pc_status", "pc_pair_begin", "pc_pair_status",
            "pc_files_list", "pc_files_read", "pc_files_write",
            "pc_files_search", "pc_files_delete", "pc_terminal",
            "pc_programs", "pc_program_stop", "pc_usb", "pc_tools",
            "pc_root_status", "pc_root_begin", "pc_root_step",
            "pc_approvals", "pc_approval_decide", "pc_unpair"
        )
    }
}
