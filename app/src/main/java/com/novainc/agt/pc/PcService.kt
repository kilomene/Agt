package com.novainc.agt.pc

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.novainc.agt.dashboard.ActionResult
import com.novainc.agt.dashboard.PcApprovalView
import com.novainc.agt.dashboard.PcAuditView
import com.novainc.agt.dashboard.PcComputerView
import com.novainc.agt.dashboard.PcPowerApprovalView
import com.novainc.agt.dashboard.PcFileView
import com.novainc.agt.dashboard.PcHostingRowView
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
    @Volatile private var lastScreenWidth: Int = 0
    @Volatile private var lastScreenHeight: Int = 0

    /** One power action held at the approval gate,
     * waiting for the owner word on the power screen.
     * One approval, one action, then it is gone. */
    @Volatile private var pendingPower: PcPowerApprovalView? = null

    fun info() = client.info()

    fun computers() = client.computers()

    /** The internet relay door, straight to the pair
     * check in the client. No dashboard session stands
     * here and none is needed, because the sealed pair
     * word is the gate. */
    fun relayHandle(body: JsonObject): JsonObject =
        client.relayHandle(body)

    /** One relay post as the dashboard server hands it
     * over: bounded text in, one JSON answer out. The
     * ok flag carries the status word for the server,
     * and every refusal reads the same. */
    fun relay(bodyText: String): ActionResult {
        val body = try {
            com.google.gson.JsonParser.parseString(bodyText)
                .asJsonObject
        } catch (e: Exception) {
            return ActionResult(
                false,
                "{\"ok\":false,\"error\":\"relay_auth\"}"
            )
        }
        return try {
            ActionResult(true, relayHandle(body).toString())
        } catch (e: PcNodeException) {
            ActionResult(
                false,
                JsonObject().apply {
                    addProperty("ok", false)
                    addProperty("error", e.code)
                    addProperty(
                        "words", (e.message ?: "").take(300)
                    )
                }.toString()
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                "{\"ok\":false,\"error\":\"relay_auth\"}"
            )
        }
    }

    /** Plain road words for one computer, for lists
     * and job answers alike. */
    internal fun roadsWords(computer: PcComputerInfo): String {
        val names = computer.roadsAvailable.map { road ->
            when (road) {
                "cord" -> "cord"
                "wifi" -> "WiFi"
                "loopback" -> "this device"
                "internet" -> "internet fallback"
                else -> road
            }
        }
        return if (names.isEmpty()) {
            "roads not known yet"
        } else {
            "roads " + names.joinToString(", ")
        }
    }
    // ---- signed job road ----

    fun job(kind: String, payload: JsonObject): JsonObject {
        return try {
            when (kind) {
                "pc_status" -> {
                    val info = client.info()
                    val named = payload.text("computer")
                    if (named.isNotBlank()) {
                        val status = client.rpcTo(
                            named, "status", JsonObject()
                        )
                        JsonObject().apply {
                            addProperty("paired", true)
                            addProperty("computer", named)
                            addProperty(
                                "linkRoad",
                                roadWord(status, info.linkRoad)
                            )
                            add("status", bound(status) as JsonObject)
                        }
                    } else if (!info.paired) {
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
                "pc_files_list" -> rpcBoundedTo(payload, "files.list", params(payload, "path"))
                "pc_files_read" -> {
                    if (payload.text("path").isBlank()) {
                        return fail("path is required")
                    }
                    rpcBoundedTo(payload, "files.read", params(payload, "path"))
                }
                "pc_files_write" -> {
                    if (payload.text("path").isBlank()) {
                        return fail("path is required")
                    }
                    if (!payload.has("content")) {
                        return fail("content is required")
                    }
                    rpcBoundedTo(payload,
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
                    rpcBoundedTo(payload,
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
                    rpcBoundedTo(payload,
                        "files.delete", params(payload, "path", "approvalId")
                    )
                }
                "pc_terminal" -> {
                    if (payload.text("command").isBlank()) {
                        return fail("command is required")
                    }
                    rpcBoundedTo(payload,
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
                "pc_programs" -> rpcBoundedTo(payload, "programs.list", JsonObject())
                "pc_program_stop" -> {
                    if (payload.text("pid").isBlank() &&
                        payload.text("name").isBlank() &&
                        !payload.has("pid")
                    ) {
                        return fail("pid or name is required")
                    }
                    rpcBoundedTo(payload,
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
                "pc_usb" -> rpcBoundedTo(payload, "usb.list", JsonObject())
                "pc_tools" -> rpcBoundedTo(payload, "tools.check", JsonObject())
                "pc_root_status" -> rpcBoundedTo(payload, "root.status", JsonObject())
                "pc_root_begin" -> rpcBoundedTo(payload,
                    "root.begin",
                    params(payload, "imagePath", "dryRun", "approvalId")
                )
                "pc_root_step" -> {
                    if (payload.text("step").isBlank() &&
                        !payload.has("step")
                    ) {
                        return fail("step is required")
                    }
                    rpcBoundedTo(payload,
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
                "pc_approvals" -> rpcBoundedTo(payload, "approvals.list", JsonObject())
                "pc_approval_decide" -> {
                    if (payload.text("approvalId").isBlank()) {
                        return fail("approvalId is required")
                    }
                    if (!payload.has("approve")) {
                        return fail("approve is required")
                    }
                    rpcBoundedTo(payload,
                        "approvals.decide",
                        params(
                            payload, "approvalId", "approve",
                            "wipeConfirmed"
                        )
                    )
                }
                "pc_computers" -> {
                    val array = JsonArray()
                    for (computer in client.computers()) {
                        array.add(JsonObject().apply {
                            addProperty("id", computer.id)
                            addProperty("name", computer.name)
                            addProperty("linkRoad", computer.linkRoad)
                            addProperty("version", computer.version)
                            addProperty("os", computer.os)
                            addProperty("state", computer.state)
                            addProperty("selected", computer.selected)
                            addProperty(
                                "lastWordMs", computer.lastWordMs
                            )
                            val macs = JsonArray()
                            for (mac in computer.macAddresses) {
                                macs.add(mac)
                            }
                            add("macAddresses", macs)
                            val book = JsonArray()
                            for (entry in computer.addresses) {
                                book.add(JsonObject().apply {
                                    addProperty(
                                        "address", entry.address
                                    )
                                    addProperty("road", entry.road)
                                })
                            }
                            add("addresses", book)
                            val roads = JsonArray()
                            for (road in computer.roadsAvailable) {
                                roads.add(road)
                            }
                            add("roadsAvailable", roads)
                            addProperty(
                                "relayAvailable",
                                computer.relayAvailable
                            )
                            addProperty(
                                "relayConfigured",
                                computer.relayConfigured
                            )
                            addProperty(
                                "lastRelayPollMs",
                                computer.lastRelayPollMs
                            )
                            addProperty(
                                "lastRelayResultMs",
                                computer.lastRelayResultMs
                            )
                            addProperty(
                                "relayQueueDepth",
                                computer.relayQueueDepth
                            )
                            addProperty(
                                "roadsWords", roadsWords(computer)
                            )
                        })
                    }
                    JsonObject().apply {
                        add("computers", array)
                        addProperty("count", array.size())
                        addProperty(
                            "selected",
                            client.computers()
                                .firstOrNull { it.selected }?.name ?: ""
                        )
                    }
                }
                "pc_select" -> {
                    val computer = payload.text("computer")
                    if (computer.isBlank()) {
                        return fail("computer is required")
                    }
                    val picked = client.selectComputer(computer)
                    JsonObject().apply {
                        addProperty("selected", picked.name)
                        addProperty("state", picked.state)
                        addProperty(
                            "words",
                            "Work now goes to " + picked.name +
                                " and nowhere else."
                        )
                    }
                }
                "pc_rename" -> {
                    val computer = payload.text("computer")
                    val name = payload.text("name")
                    if (computer.isBlank()) {
                        return fail("computer is required")
                    }
                    if (name.isBlank()) return fail("name is required")
                    bound(
                        client.renameComputer(computer, name)
                    ) as JsonObject
                }
                "pc_power" -> {
                    val action = payload.text("action").lowercase()
                    if (action !in setOf(
                            "sleep", "restart", "shutdown", "wake"
                        )
                    ) {
                        return fail(
                            "action must be sleep, restart, shutdown or wake"
                        )
                    }
                    val params = JsonObject()
                    payload.get("approvalId")?.let {
                        params.add("approvalId", it)
                    }
                    if (action == "wake") {
                        val mac = payload.text("macAddress")
                            .ifEmpty {
                                wakeMacFor(payload.text("wakeComputer"))
                            }
                        if (mac.isBlank()) {
                            return fail("macAddress is required")
                        }
                        params.addProperty("macAddress", mac)
                        payload.get("address")?.let {
                            params.add("address", it)
                        }
                        payload.get("port")?.let {
                            params.add("port", it)
                        }
                    }
                    rpcBoundedTo(payload, "power." + action, params)
                }
                "pc_audit" -> {
                    val params = JsonObject()
                    payload.get("afterSeq")?.let {
                        params.add("afterSeq", it)
                    }
                    payload.get("limit")?.let {
                        params.add("limit", it)
                    }
                    val answer = rpcToPayload(
                        payload, "audit.list", params
                    )
                    val records = answer.get("records")
                    val verdict = if (records != null &&
                        records.isJsonArray
                    ) {
                        PcAudit.verify(records.asJsonArray)
                    } else {
                        PcAudit.Verdict(
                            false,
                            "The chain could not be checked. " +
                                "No records came back."
                        )
                    }
                    val nodeSound = try {
                        answer.get("chainSound")?.asBoolean ?: false
                    } catch (e: Exception) {
                        false
                    }
                    val out = bound(answer) as JsonObject
                    out.addProperty(
                        "chainSound", verdict.sound && nodeSound
                    )
                    out.addProperty(
                        "chainWords",
                        if (verdict.sound && nodeSound) {
                            verdict.words
                        } else if (!verdict.sound) {
                            verdict.words
                        } else {
                            answer.text("chainWords")
                                .ifEmpty { verdict.words }
                        }
                    )
                    out.addProperty(
                        "computer",
                        payload.text("computer").ifEmpty {
                            client.info().nodeName
                        }
                    )
                    out
                }
                "pc_revoke" -> {
                    val computer = payload.text("computer")
                    if (computer.isBlank()) {
                        return fail("computer is required")
                    }
                    bound(client.revokeComputer(computer)) as JsonObject
                }
                "pc_hosting" -> {
                    // One job kind for every hosting section
                    // of the picked computer, matching the
                    // node method names exactly: a read is
                    // hosting.<section>, a verb is
                    // hosting.<section>.action with the verb
                    // named in the action field. The section
                    // list is closed here, so a job can never
                    // name a method outside hosting.*.
                    val section = payload.text("section")
                        .trim().lowercase()
                    if (section !in HOSTING_SECTIONS) {
                        return fail(
                            "section must be one of " +
                                HOSTING_SECTIONS.joinToString(", ")
                        )
                    }
                    val verb = payload.text("action")
                        .trim().lowercase()
                    val method = if (verb.isEmpty()) {
                        "hosting." + section
                    } else {
                        "hosting." + section + ".action"
                    }
                    val params = JsonObject()
                    for ((key, value) in payload.entrySet()) {
                        if (key == "computer" || key == "section") {
                            continue
                        }
                        if (!value.isJsonNull) params.add(key, value)
                    }
                    val out = rpcBoundedTo(payload, method, params)
                    out.addProperty("section", section)
                    out.addProperty("method", method)
                    out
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

    /** Route one job call to the computer the payload
     * names, or to the picked computer when it names
     * none. An unknown name sends nothing. */
    private fun rpcToPayload(
        payload: JsonObject, method: String, params: JsonObject
    ): JsonObject {
        val computer = payload.text("computer")
        return if (computer.isBlank()) {
            client.rpc(method, params)
        } else {
            client.rpcTo(computer, method, params)
        }
    }

    private fun rpcBoundedTo(
        payload: JsonObject, method: String, params: JsonObject
    ): JsonObject = bound(rpcToPayload(payload, method, params))
        as JsonObject

    private fun wakeMacFor(name: String): String {
        if (name.isBlank()) return ""
        return client.computers()
            .firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.macAddresses?.firstOrNull() ?: ""
    }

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
        if (section in setOf("computers", "power", "audit", "revoke")) {
            return ringPage(section, query)
        }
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
        if (section == "approvals" || section == "home" ||
            section == "extension"
        ) {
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
            screenWidth = lastScreenWidth,
            screenHeight = lastScreenHeight,
            usbDevices = emptyList(),
            toolsText = "",
            approvals = approvals,
            rootSteps = emptyList(),
            rootNote = "",
            computers = computerViews(),
            chosenName = info.nodeName,
            chosenOs = status.text("os"),
            chosenVersion = status.text("version"),
            autostartWords = status.text("autostartWords"),
            updateWords = status.get("update")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject?.text("words") ?: ""
        )
        if (error.isNotEmpty() && section != "home") {
            return base.copy(rootSteps = rootStepViews(JsonObject()))
        }
        return try {
            when (section) {
                in HOSTING_SECTIONS -> hostingPage(base, section, query)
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

    // ---- hosting sections of the picked computer ----

    /** One hosting section page, read from the picked
     * computer through the pair as hosting.<section>.
     * Terminal is not here because terminal.run already
     * carries it whole. When an older node does not carry
     * the section yet, the page says so plainly and shows
     * only what the existing status reading already proved
     * for that section. Nothing from the phone ever stands
     * in for the computer. */
    private fun hostingPage(
        base: PcPageView, section: String,
        query: Map<String, String>
    ): PcPageView {
        val params = JsonObject()
        for (key in listOf(
            "target", "name", "path", "table", "q", "query"
        )) {
            query[key]?.takeIf { it.isNotBlank() }
                ?.let { params.addProperty(key, it.take(400)) }
        }
        query["limit"]?.toIntOrNull()?.let {
            params.addProperty("limit", it.coerceIn(1, 200))
        }
        return try {
            val answer = client.rpc("hosting." + section, params)
            hostingView(base, section, answer)
        } catch (e: PcApprovalRequired) {
            throw e
        } catch (e: PcNodeException) {
            if (e.code == "unknown_method") {
                base.copy(
                    hostingLines = hostingFallbackLines(base, section),
                    hostingNote = "This computer node does not " +
                        "carry hosting." + section + " yet, so " +
                        "this section cannot be read from it. " +
                        "Update AGT on PC on that computer and " +
                        "it opens here through the same pair. " +
                        "Nothing from the phone is shown in " +
                        "its place."
                )
            } else {
                base.copy(
                    error = e.message ?: "The computer did not answer.",
                    hostingLines = hostingFallbackLines(base, section)
                )
            }
        }
    }

    /** What the existing status reading already proves for
     * one hosting section, used only when the node does
     * not carry hosting.<section> yet. Sections with no
     * honest fallback return no lines at all. */
    internal fun hostingFallbackLines(
        base: PcPageView, section: String
    ): List<String> {
        val lines = mutableListOf<String>()
        when (section) {
            "resources" -> {
                base.cpuPercent?.let {
                    lines += "Processor " + String.format(
                        java.util.Locale.US, "%.0f", it
                    ) + " percent"
                }
                if (base.memoryFreeBytes != null) {
                    lines += "Memory free " +
                        bytesWords(base.memoryFreeBytes) +
                        (base.memoryTotalBytes?.let {
                            " of " + bytesWords(it)
                        } ?: "")
                }
                if (base.driveFreeBytes != null) {
                    lines += "Drive free " +
                        bytesWords(base.driveFreeBytes) +
                        (base.driveTotalBytes?.let {
                            " of " + bytesWords(it)
                        } ?: "")
                }
                if (base.nodeState.isNotBlank()) {
                    lines += "Node state " + base.nodeState
                }
            }
            "storage" -> {
                if (base.driveFreeBytes != null) {
                    lines += "Drive free " +
                        bytesWords(base.driveFreeBytes) +
                        (base.driveTotalBytes?.let {
                            " of " + bytesWords(it)
                        } ?: "")
                }
                lines += "The drive itself opens in PC files, " +
                    "through the same pair."
            }
            "settings" -> {
                if (base.nodeName.isNotBlank()) {
                    lines += "Computer " + base.nodeName
                }
                if (base.chosenOs.isNotBlank()) {
                    lines += "System " + base.chosenOs
                }
                if (base.chosenVersion.isNotBlank()) {
                    lines += "AGT on PC version " + base.chosenVersion
                }
                if (base.autostartWords.isNotBlank()) {
                    lines += "Start with the system " +
                        base.autostartWords
                }
                if (base.updateWords.isNotBlank()) {
                    lines += "Updates " + base.updateWords
                }
                lines += "Power, pairing and approvals for " +
                    "this computer stand in their own PC pages."
            }
            "extension" -> {
                if (base.nodeName.isNotBlank()) {
                    lines += "Computer " + base.nodeName
                }
                if (base.nodeState.isNotBlank()) {
                    lines += "Node state " + base.nodeState
                }
                lines += "Link road " + base.linkRoad
                lines += "Approvals waiting " + base.approvalCount
            }
            "logs" -> {
                lines += "Actions the pair ran on this " +
                    "computer stand in the audit log, read " +
                    "through the same pair."
            }
        }
        return lines
    }

    /** Shape one hosting.<section> answer into lines and
     * rows without inventing any of it. The node may name
     * its list items, rows, entries, records or the
     * section itself. A row keeps the title, state and
     * target the node gave, plus only the action verbs
     * the node offered for that row. Scalar fields become
     * plain lines. Everything is bounded and scrubbed. */
    internal fun hostingView(
        base: PcPageView, section: String, answer: JsonObject
    ): PcPageView {
        val lines = mutableListOf<String>()
        for (key in listOf("words", "message", "summary")) {
            val text = answer.text(key)
            if (text.isNotBlank()) lines += PcAudit.scrub(text)
        }
        val lineArray = arrayOf(answer, "lines")
        for (item in lineArray.take(100)) {
            if (item.isJsonPrimitive &&
                item.asJsonPrimitive.isString
            ) {
                val text = item.asString
                if (text.isNotBlank()) lines += PcAudit.scrub(text)
            }
        }
        val rowKeys = listOf(
            "items", "rows", "entries", "records",
            "deployments", "addons", "domains", "databases",
            "volumes", "settings", "logs"
        )
        var rowArray = JsonArray()
        for (key in rowKeys) {
            val found = arrayOf(answer, key)
            if (found.size() > 0) {
                rowArray = found
                break
            }
        }
        if (rowArray.size() == 0) {
            for ((key, value) in answer.entrySet()) {
                if (key != "lines" && value.isJsonArray &&
                    value.asJsonArray.size() > 0
                ) {
                    rowArray = value.asJsonArray
                    break
                }
            }
        }
        val rows = mutableListOf<PcHostingRowView>()
        for (item in rowArray.take(100)) {
            when {
                item.isJsonObject -> {
                    val row = item.asJsonObject
                    val title = firstText(
                        row, "name", "title", "id", "path",
                        "domain", "label", "key", "host"
                    )
                    if (title.isBlank()) continue
                    val state = firstText(
                        row, "state", "status", "health"
                    )
                    val target = firstText(
                        row, "target", "id", "name", "path",
                        "domain", "key"
                    ).ifEmpty { title }
                    val actions = mutableListOf<String>()
                    for (verb in arrayOf(row, "actions").take(12)) {
                        if (verb.isJsonPrimitive &&
                            verb.asJsonPrimitive.isString
                        ) {
                            val word = verb.asString.trim()
                                .lowercase()
                            if (word.isNotEmpty() &&
                                word.length <= 40 &&
                                word.all {
                                    it.isLetterOrDigit() ||
                                        it == '_' || it == '.'
                                }
                            ) {
                                actions += word
                            }
                        }
                    }
                    if (actions.isEmpty()) {
                        val single = row.text("action").trim()
                            .lowercase()
                        if (single.isNotEmpty() &&
                            single.length <= 40
                        ) {
                            actions += single
                        }
                    }
                    val detailParts = mutableListOf<String>()
                    val detail = firstText(
                        row, "detail", "note", "words",
                        "description", "summary"
                    )
                    if (detail.isNotBlank()) detailParts += detail
                    val usedKeys = setOf(
                        "name", "title", "id", "path", "domain",
                        "label", "key", "host", "state", "status",
                        "health", "target", "actions", "action",
                        "detail", "note", "words", "description",
                        "summary"
                    )
                    for ((key, value) in row.entrySet()) {
                        if (key in usedKeys) continue
                        if (value.isJsonPrimitive) {
                            val text = value.asString
                            if (text.isNotBlank()) {
                                detailParts += key + " " + text
                            }
                        }
                        if (detailParts.size >= 6) break
                    }
                    rows += PcHostingRowView(
                        title = PcAudit.scrub(title),
                        detail = PcAudit.scrub(
                            detailParts.joinToString(", ")
                        ),
                        state = PcAudit.scrub(state),
                        target = target.take(400),
                        actions = actions.distinct()
                    )
                }
                item.isJsonPrimitive &&
                    item.asJsonPrimitive.isString -> {
                    val text = item.asString
                    if (text.isNotBlank()) {
                        if (section == "logs") {
                            lines += PcAudit.scrub(text)
                        } else {
                            rows += PcHostingRowView(
                                title = PcAudit.scrub(text),
                                detail = "",
                                state = "",
                                target = text.take(400)
                            )
                        }
                    }
                }
            }
        }
        val scalarSkip = setOf(
            "ok", "section", "method", "words", "message",
            "summary", "lines"
        ) + rowKeys.toSet()
        for ((key, value) in answer.entrySet()) {
            if (key in scalarSkip) continue
            if (value.isJsonPrimitive) {
                val text = value.asString
                if (text.isNotBlank()) {
                    lines += PcAudit.scrub(key + " " + text)
                }
            }
            if (lines.size >= 60) break
        }
        return base.copy(
            hostingLines = lines.distinct().take(60),
            hostingRows = rows.take(100),
            hostingNote = ""
        )
    }

    // ---- computers, power, audit and revoke pages ----

    private fun lastWordWords(lastWordMs: Long): String {
        if (lastWordMs <= 0) return "no word yet"
        val ageMs = System.currentTimeMillis() - lastWordMs
        val minutes = ageMs / 60_000L
        return when {
            minutes < 2 -> "last word just now"
            minutes < 60 -> "last word " + minutes + " minutes ago"
            minutes < 24 * 60 -> {
                val hours = minutes / 60
                "last word " + hours +
                    if (hours == 1L) " hour ago" else " hours ago"
            }
            minutes < 48 * 60 -> "last word yesterday"
            else -> "last word " + (minutes / (24 * 60)) + " days ago"
        }
    }

    private fun computerViews(): List<PcComputerView> =
        client.computers().map { computer ->
            val road = when (computer.linkRoad) {
                "cord" -> "cord road"
                "wifi" -> "WiFi road"
                "loopback" -> "this device road"
                "internet" -> "internet fallback road"
                else -> "no road yet"
            }
            val parts = mutableListOf<String>()
            if (computer.os.isNotEmpty()) parts += computer.os
            if (computer.state == "asleep") {
                parts += "asleep"
                if (computer.macAddresses.isNotEmpty()) {
                    parts += "wake address stored"
                }
            } else {
                parts += road
                if (computer.version.isNotEmpty()) {
                    parts += "version " + computer.version
                }
            }
            parts += roadsWords(computer)
            parts += lastWordWords(computer.lastWordMs)
            PcComputerView(
                id = computer.id,
                name = computer.name,
                detail = parts.joinToString(", "),
                state = computer.state,
                selected = computer.selected,
                macAddress = computer.macAddresses.firstOrNull() ?: "",
                lastWord = lastWordWords(computer.lastWordMs)
            )
        }

    private fun ringBase(
        section: String, chosen: String, error: String = ""
    ): PcPageView {
        val info = client.info()
        val computers = computerViews()
        val chosenView = computers.firstOrNull {
            it.name.equals(chosen, ignoreCase = true)
        }
        return PcPageView.unpaired(section).copy(
            paired = computers.isNotEmpty(),
            nodeName = chosenView?.name ?: info.nodeName,
            address = info.address,
            linkRoad = client.computers()
                .firstOrNull {
                    it.name.equals(chosen, ignoreCase = true)
                }?.linkRoad ?: info.linkRoad,
            nodeState = if (error.isEmpty()) {
                "Ready, waiting for work"
            } else {
                "Not answering"
            },
            pendingState = info.pendingState,
            pendingNodeName = info.pendingNodeName,
            error = error,
            computers = computers,
            chosenName = chosenView?.name ?: chosen,
            powerApproval = pendingPower?.takeIf {
                it.computer.equals(chosen, ignoreCase = true)
            },
            revokeName = if (section == "revoke") {
                chosenView?.name ?: chosen
            } else {
                ""
            }
        )
    }

    private fun ringPage(
        section: String, query: Map<String, String>
    ): PcPageView {
        val computers = client.computers()
        val selected = computers.firstOrNull { it.selected }
            ?: computers.firstOrNull()
        val chosen = query["computer"]?.trim()
            ?.ifEmpty { null } ?: selected?.name ?: ""
        if (section == "computers") {
            var error = ""
            if (selected != null) {
                try {
                    client.syncStatus(selected.name)
                } catch (e: PcApprovalRequired) {
                    error = "The picked computer is holding an action " +
                        "for your word. Open approvals to decide."
                } catch (e: Exception) {
                    error = (e.message
                        ?: "The picked computer did not answer.") +
                        " The list below stands on the last word " +
                        "from each computer."
                }
            }
            return ringBase(section, selected?.name ?: "", error)
        }
        if (computers.isEmpty()) {
            return ringBase(section, chosen)
        }
        val known = computers.any {
            it.name.equals(chosen, ignoreCase = true)
        }
        if (!known) {
            return ringBase(
                section, chosen,
                "No paired computer is named " + chosen +
                    ". Nothing was sent. Pick a computer from the list."
            )
        }
        if (section == "revoke") {
            return ringBase(section, chosen)
        }
        return try {
            when (section) {
                "power" -> {
                    val status = client.rpcTo(
                        chosen, "status", JsonObject()
                    )
                    val update = status.get("update")
                    val updateWords = if (update != null &&
                        update.isJsonObject
                    ) {
                        update.asJsonObject.text("words")
                    } else {
                        ""
                    }
                    ringBase(section, chosen).copy(
                        nodeState = firstText(
                            status, "nodeWords", "nodeState", "state"
                        ).ifEmpty { "Ready, waiting for work" },
                        linkRoad = roadWord(
                            status,
                            computers.first {
                                it.name.equals(chosen, true)
                            }.linkRoad
                        ),
                        chosenOs = status.text("os"),
                        chosenVersion = status.text("version"),
                        autostartWords = status.text("autostartWords"),
                        updateWords = updateWords
                    )
                }
                else -> {
                    val answer = client.rpcTo(
                        chosen, "audit.list",
                        JsonObject().apply {
                            addProperty("limit", 100)
                        }
                    )
                    val records = answer.get("records")
                    val array = if (records != null &&
                        records.isJsonArray
                    ) {
                        records.asJsonArray
                    } else {
                        JsonArray()
                    }
                    val verdict = PcAudit.verify(array)
                    val nodeSound = try {
                        answer.get("chainSound")?.asBoolean ?: false
                    } catch (e: Exception) {
                        false
                    }
                    val sound = verdict.sound && nodeSound
                    ringBase(section, chosen).copy(
                        auditRecords = auditViews(array),
                        chainSound = sound,
                        chainWords = when {
                            sound -> verdict.words +
                                " If anyone edits or removes a record " +
                                "outside AGT, the break shows here " +
                                "in plain words."
                            !verdict.sound -> verdict.words
                            else -> answer.text("chainWords")
                                .ifEmpty { verdict.words }
                        }
                    )
                }
            }
        } catch (e: PcApprovalRequired) {
            ringBase(
                section, chosen,
                "The computer is holding an action for your word. " +
                    "Open approvals to decide."
            )
        } catch (e: PcNodeException) {
            ringBase(
                section, chosen,
                e.message ?: "The computer did not answer."
            )
        } catch (e: Exception) {
            ringBase(section, chosen, "The computer did not answer.")
        }
    }

    private fun auditViews(records: JsonArray): List<PcAuditView> =
        records.reversed().take(100).mapNotNull { item ->
            if (!item.isJsonObject) return@mapNotNull null
            val rec = item.asJsonObject
            val action = PcAudit.scrub(rec.text("action"))
            if (action.isEmpty()) return@mapNotNull null
            val whenWords = auditTimeWords(rec.text("at"))
            val target = PcAudit.scrub(rec.text("target"))
            val outcome = PcAudit.scrub(rec.text("outcome"))
            val approval = rec.text("approvalId")
            val parts = mutableListOf(whenWords)
            if (target.isNotEmpty()) parts += target
            if (outcome.isNotEmpty()) parts += outcome
            if (approval.isNotEmpty()) {
                parts += "approval " + approval.take(12)
            }
            PcAuditView(
                action = action,
                detail = parts.joinToString(", "),
                outcome = when {
                    outcome.contains("refused", true) ||
                        outcome.contains("held", true) -> "refused"
                    outcome.contains("failed", true) -> "failed"
                    else -> "done"
                }
            )
        }

    private fun auditTimeWords(at: String): String {
        return try {
            val instant = java.time.Instant.parse(at)
            val zone = java.time.ZoneId.systemDefault()
            val local = instant.atZone(zone)
            val today = java.time.LocalDate.now(zone)
            val time = local.format(
                java.time.format.DateTimeFormatter.ofPattern("HH:mm")
            )
            when (local.toLocalDate()) {
                today -> "Today " + time
                today.minusDays(1) -> "Yesterday " + time
                else -> local.format(
                    java.time.format.DateTimeFormatter
                        .ofPattern("d MMM HH:mm")
                )
            }
        } catch (e: Exception) {
            at.take(32)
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
                        val width = firstLong(
                            answer, "width", "screenWidth"
                        )
                        val height = firstLong(
                            answer, "height", "screenHeight"
                        )
                        lastScreenWidth =
                            width?.toInt()?.coerceIn(0, 30000) ?: 0
                        lastScreenHeight =
                            height?.toInt()?.coerceIn(0, 30000) ?: 0
                        lastScreenNote = if (width != null && height != null) {
                            "Screen " + width + " by " + height + ", just captured."
                        } else {
                            "Screen just captured."
                        }
                        ActionResult(true, lastScreenNote)
                    }
                }
                "input_mouse" -> mouseAction(fields)
                "input_keys" -> {
                    val keys = fields["keys"] ?: ""
                    val key = fields["key"]?.trim()?.lowercase() ?: ""
                    val modifiers = (fields["modifiers"] ?: "")
                        .split(",").map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() }.distinct()
                    val allowedModifiers = setOf("ctrl", "alt", "win", "shift")
                    val allowedKeys = setOf(
                        "esc", "tab", "caps", "enter", "backspace", "delete",
                        "insert", "home", "end", "pageup", "pagedown",
                        "left", "up", "down", "right", "space",
                        "ctrl", "alt", "win", "shift"
                    ) + (1..12).map { "f$it" } +
                        "abcdefghijklmnopqrstuvwxyz0123456789`-=[]\\;',./"
                            .map { it.toString() }
                    if (modifiers.any { it !in allowedModifiers }) {
                        return ActionResult(false, "That modifier is not known here. Nothing was sent.")
                    }
                    if (key.isNotEmpty()) {
                        if (key !in allowedKeys) {
                            return ActionResult(false, "That key is not known here. Nothing was sent.")
                        }
                        client.rpc("input.keys", JsonObject().apply {
                            addProperty("text", "")
                            addProperty("key", key)
                            add("modifiers", com.google.gson.JsonArray().apply {
                                modifiers.forEach { add(it) }
                            })
                            fields["approvalId"]?.takeIf {
                                it.isNotEmpty()
                            }?.let { addProperty("approvalId", it) }
                        })
                        return ActionResult(true, "Key sent to the computer.")
                    }
                    if (keys.isEmpty()) {
                        return ActionResult(
                            false, "Type the keys to send."
                        )
                    }
                    if (keys.length > 4000) {
                        return ActionResult(
                            false,
                            "That typing is too long for one " +
                                "send. Send it in smaller parts."
                        )
                    }
                    client.rpc("input.keys", JsonObject().apply {
                        addProperty("text", keys)
                        fields["approvalId"]?.takeIf {
                            it.isNotEmpty()
                        }?.let { addProperty("approvalId", it) }
                    })
                    ActionResult(
                        true, "Keys sent to the computer."
                    )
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
                "hosting_action" -> {
                    val section = (fields["hostingSection"]
                        ?: fields["section"] ?: "")
                        .trim().lowercase()
                    if (section !in HOSTING_SECTIONS) {
                        return ActionResult(
                            false,
                            "That hosting section is not known " +
                                "here. Nothing was sent."
                        )
                    }
                    val verb = (fields["action"] ?: "")
                        .trim().lowercase()
                    if (verb.isEmpty() || verb.length > 40 ||
                        !verb.all {
                            it.isLetterOrDigit() || it == '_' ||
                                it == '.'
                        }
                    ) {
                        return ActionResult(
                            false,
                            "Name the action for this section " +
                                "first. Nothing was sent."
                        )
                    }
                    val params = JsonObject().apply {
                        addProperty("action", verb)
                        for (key in listOf(
                            "target", "name", "path", "value",
                            "table", "query"
                        )) {
                            fields[key]?.takeIf { it.isNotBlank() }
                                ?.let {
                                    addProperty(key, it.take(2000))
                                }
                        }
                        fields["approvalId"]
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { addProperty("approvalId", it) }
                    }
                    val answer = client.rpc(
                        "hosting." + section + ".action", params
                    )
                    val words = firstText(
                        answer, "words", "message", "note", "detail"
                    )
                    ActionResult(
                        true,
                        if (words.isNotBlank()) {
                            PcAudit.scrub(words)
                        } else {
                            "Done on the computer: " + verb +
                                (fields["target"]
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { " " + it } ?: "") + "."
                        }
                    )
                }
                "select_computer" -> {
                    val computer = fields["computer"]?.trim() ?: ""
                    if (computer.isEmpty()) {
                        return ActionResult(
                            false, "Pick a computer from the list first."
                        )
                    }
                    val picked = client.selectComputer(computer)
                    ActionResult(
                        true,
                        "Work now goes to " + picked.name +
                            " and nowhere else."
                    )
                }
                "rename_computer" -> {
                    val computer = fields["computer"]?.trim() ?: ""
                    val name = fields["name"]?.trim() ?: ""
                    if (computer.isEmpty() || name.isEmpty()) {
                        return ActionResult(
                            false,
                            "Name the computer and the new name first."
                        )
                    }
                    val answer = client.renameComputer(computer, name)
                    ActionResult(
                        true,
                        answer.text("words").ifEmpty {
                            "Renamed to " + name + "."
                        }
                    )
                }
                "power_ask" -> powerAsk(fields)
                "power_decide" -> powerDecide(fields)
                "revoke_computer" -> {
                    val computer = fields["computer"]?.trim() ?: ""
                    if (computer.isEmpty()) {
                        return ActionResult(
                            false, "No computer was named to revoke."
                        )
                    }
                    if (fields["confirm"] != "yes") {
                        return ActionResult(
                            false,
                            "Revoke waits for your exact word. " +
                                "Nothing was wiped."
                        )
                    }
                    val answer = client.revokeComputer(computer)
                    if (pendingPower?.computer == computer) {
                        pendingPower = null
                    }
                    ActionResult(
                        true,
                        answer.text("words").ifEmpty {
                            "Revoked. Phone keys are wiped."
                        }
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

    /** One mouse word through the pair. Click on the
     * picture arrives as move then click at scaled
     * coordinates. Drag carries both ends. Scroll
     * carries a direction and a bounded amount, with
     * coordinates when the picture named a place. Every
     * word here still rides the node approval gate, so
     * a held action runs nothing until the owner word. */
    private fun mouseAction(
        fields: Map<String, String>
    ): ActionResult {
        val action = (fields["mouseAction"] ?: "click")
            .trim().lowercase()
        if (action !in setOf(
                "click", "move", "double", "right", "drag",
                "scroll", "move_click"
            )
        ) {
            return ActionResult(
                false, "That mouse action is not known here."
            )
        }
        fun coord(name: String): Int? =
            fields[name]?.trim()?.toIntOrNull()
                ?.takeIf { it in 0..30000 }
        val approvalId = fields["approvalId"]
            ?.takeIf { it.isNotEmpty() }
        if (action == "scroll") {
            val direction = (fields["direction"] ?: "")
                .trim().lowercase()
            if (direction != "up" && direction != "down") {
                return ActionResult(
                    false, "Scroll needs a direction, up or down."
                )
            }
            val amount = fields["amount"]?.trim()?.toIntOrNull()
                ?.coerceIn(1, 20) ?: 3
            client.rpc("input.mouse", JsonObject().apply {
                addProperty("action", "scroll")
                addProperty("direction", direction)
                addProperty("amount", amount)
                coord("x")?.let { addProperty("x", it) }
                coord("y")?.let { addProperty("y", it) }
                approvalId?.let { addProperty("approvalId", it) }
            })
            return ActionResult(
                true, "Scroll " + direction + " sent to the computer."
            )
        }
        val x = coord("x")
        val y = coord("y")
        if (x == null || y == null) {
            return ActionResult(
                false,
                "Mouse needs whole number x and y inside the screen."
            )
        }
        if (action == "drag") {
            val toX = coord("toX")
            val toY = coord("toY")
            if (toX == null || toY == null) {
                return ActionResult(
                    false,
                    "Drag needs a start and an end inside the screen."
                )
            }
            client.rpc("input.mouse", JsonObject().apply {
                addProperty("action", "drag")
                addProperty("x", x)
                addProperty("y", y)
                addProperty("toX", toX)
                addProperty("toY", toY)
                approvalId?.let { addProperty("approvalId", it) }
            })
            return ActionResult(true, "Drag sent to the computer.")
        }
        if (action == "move_click") {
            client.rpc("input.mouse", JsonObject().apply {
                addProperty("action", "move")
                addProperty("x", x)
                addProperty("y", y)
                approvalId?.let { addProperty("approvalId", it) }
            })
            client.rpc("input.mouse", JsonObject().apply {
                addProperty("action", "click")
                addProperty("x", x)
                addProperty("y", y)
                approvalId?.let { addProperty("approvalId", it) }
            })
            return ActionResult(
                true, "Mouse moved and clicked on the computer."
            )
        }
        client.rpc("input.mouse", JsonObject().apply {
            addProperty("x", x)
            addProperty("y", y)
            addProperty("action", action)
            approvalId?.let { addProperty("approvalId", it) }
        })
        return ActionResult(true, "Mouse sent to the computer.")
    }

    /** Ask for one power action. The node holds it at
     * the approval gate and the exact consequence stands
     * on the power screen until the owner decides. */
    private fun powerAsk(fields: Map<String, String>): ActionResult {
        val computer = fields["computer"]?.trim() ?: ""
        val action = fields["powerAction"]?.trim()?.lowercase() ?: ""
        if (computer.isEmpty()) {
            return ActionResult(false, "No computer was named.")
        }
        if (action !in setOf("sleep", "restart", "shutdown", "wake")) {
            return ActionResult(false, "That power action is not known.")
        }
        val wakeName = fields["wakeComputer"]?.trim() ?: ""
        val mac = fields["macAddress"]?.trim()
            ?.ifEmpty { null } ?: wakeMacFor(wakeName)
        if (action == "wake" && mac.isEmpty()) {
            return ActionResult(
                false,
                "No wake address is stored for that computer yet. " +
                    "Pair it once while it is awake and its wake " +
                    "address is stored, or type the address here."
            )
        }
        val params = JsonObject()
        if (action == "wake") params.addProperty("macAddress", mac)
        return try {
            val answer = client.rpcTo(
                computer, "power." + action, params
            )
            ActionResult(
                true,
                answer.text("words").ifEmpty {
                    "The power action landed on " + computer + "."
                }
            )
        } catch (e: PcApprovalRequired) {
            val approval = e.approval
            val title = when (action) {
                "sleep" -> "Put " + computer + " to sleep?"
                "restart" -> "Restart " + computer + "?"
                "shutdown" -> "Shut " + computer + " down?"
                else -> "Wake " +
                    wakeName.ifEmpty { "that computer" } + "?"
            }
            pendingPower = PcPowerApprovalView(
                computer = computer,
                action = action,
                title = title,
                consequence = approval.text("consequence")
                    .ifEmpty {
                        "This approval covers this one action only."
                    },
                approvalId = approval.text("id"),
                macAddress = mac,
                wakeName = wakeName
            )
            ActionResult(
                false,
                "Your word is needed first. Nothing ran yet. " +
                    "The exact consequence stands below."
            )
        }
    }

    /** Decide the held power action. Approve runs it
     * once under that one approval. Refuse runs nothing. */
    private fun powerDecide(fields: Map<String, String>): ActionResult {
        val held = pendingPower ?: return ActionResult(
            false,
            "No power action is waiting on your word right now."
        )
        val approvalId = fields["approvalId"]?.trim() ?: ""
        if (approvalId.isEmpty() || approvalId != held.approvalId) {
            return ActionResult(
                false,
                "That approval is not the one waiting here. " +
                    "Nothing ran."
            )
        }
        val approve = fields["approve"] == "yes"
        client.rpcTo(
            held.computer, "approvals.decide",
            JsonObject().apply {
                addProperty("approvalId", held.approvalId)
                addProperty("approve", approve)
            }
        )
        pendingPower = null
        if (!approve) {
            return ActionResult(
                true,
                "Refused. Nothing ran on " + held.computer + "."
            )
        }
        val params = JsonObject().apply {
            addProperty("approvalId", held.approvalId)
            if (held.action == "wake") {
                addProperty("macAddress", held.macAddress)
            }
        }
        val answer = client.rpcTo(
            held.computer, "power." + held.action, params
        )
        return ActionResult(
            true,
            answer.text("words").ifEmpty {
                "Done on " + held.computer +
                    ". That approval is spent."
            }
        )
    }

    // ---- node answer shaping ----

    private fun roadWord(status: JsonObject, fallback: String): String {
        val linkNode = status.get("link")
        val named = if (linkNode != null && linkNode.isJsonObject) {
            linkNode.asJsonObject.text("road").lowercase()
        } else {
            firstText(status, "linkRoad", "road", "link").lowercase()
        }
        return when {
            named.contains("cord") || named.contains("usb") ||
                named.contains("tether") -> "cord"
            named.contains("wifi") || named.contains("wi fi") -> "wifi"
            named.contains("loopback") -> "loopback"
            named.contains("internet") ||
                named.contains("relay") -> "internet"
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
        /** The hosting sections the device space operates
         * on the picked computer. A read rides the pair as
         * hosting.<section> and a verb as
         * hosting.<section>.action. Terminal stands apart
         * because terminal.run already carries it whole. */
        val HOSTING_SECTIONS = listOf(
            "deployments", "logs", "resources", "storage",
            "extension", "settings", "addons", "domains",
            "databases"
        )

        val JOB_KINDS = setOf(
            "pc_status", "pc_pair_begin", "pc_pair_status",
            "pc_files_list", "pc_files_read", "pc_files_write",
            "pc_files_search", "pc_files_delete", "pc_terminal",
            "pc_programs", "pc_program_stop", "pc_usb", "pc_tools",
            "pc_root_status", "pc_root_begin", "pc_root_step",
            "pc_approvals", "pc_approval_decide", "pc_unpair",
            "pc_computers", "pc_select", "pc_rename", "pc_power",
            "pc_audit", "pc_revoke", "pc_hosting"
        )
    }
}
