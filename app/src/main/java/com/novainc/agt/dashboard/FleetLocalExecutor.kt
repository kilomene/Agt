package com.novainc.agt.dashboard

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.novainc.agt.mesh.FleetExecutor
import com.novainc.agt.mesh.FleetRefusal
import com.novainc.agt.mesh.MeshPeer
import java.io.File

/** The selected phone half of the fleet road. It runs on
 * the phone the request was signed for, and only there,
 * because the fleet service verifies the target fingerprint
 * before this executor is called. Every operation maps to
 * the same local dashboard engines the owner uses on this
 * phone. Nothing here invents a reading. */
class FleetLocalExecutor(
    private val data: () -> DashboardData,
    private val actions: () -> DashboardActions,
    private val storageReader: () -> DashboardStorageReader?,
    private val runCommand: (String) -> Pair<Int, String>,
    private val removeDeployment: (String) -> Boolean,
    private val readSettings: () -> Pair<String, String>,
    private val writeSettings: (String, String) -> Boolean,
    private val extensionRows: () -> List<Pair<String, String>>,
    private val appVersion: () -> String,
    private val deviceId: () -> String
) : FleetExecutor {

    override fun execute(
        operation: String,
        params: JsonObject,
        peer: MeshPeer,
        powerfulApproved: Boolean
    ): JsonObject {
        return try {
            when (operation) {
                "overview.read" -> overview()
                "deployments.read" -> deployments()
                "deployments.logs" -> deploymentLogs(params)
                "deployments.start", "deployments.stop",
                "deployments.restart" -> actionResult(
                    actions().deploymentAction(
                        params.text("deploymentId"),
                        operation.removePrefix("deployments.")
                    )
                )
                "deployments.create" -> actionResult(
                    actions().createDeployment(
                        NewDeploymentRequest(
                            kind = params.text("kind")
                                .ifBlank { "git" },
                            templateId = params.text("templateId"),
                            name = params.text("name"),
                            gitUrl = params.text("gitUrl"),
                            branch = params.text("branch"),
                            command = params.text("command"),
                            port = params.int("port"),
                            profileName = params.text("profileName")
                        )
                    )
                )
                "deployments.remove" -> {
                    val id = params.text("deploymentId")
                    if (id.isBlank()) {
                        refused("Name the deployment to remove.")
                    } else if (removeDeployment(id)) {
                        message("Deployment removed on this phone.")
                    } else {
                        refused("No deployment with that id stands here.")
                    }
                }
                "terminal.run" -> terminal(params)
                "files.read" -> files(params)
                "files.write" -> fileWrite(params)
                "files.delete" -> fileDelete(params)
                "resources.read" -> resources()
                "usb.read" -> usb()
                "sd.read" -> sd()
                "extension.read" -> extension()
                "settings.read" -> settings()
                "settings.write" -> settingsWrite(params)
                "addons.read" -> addons()
                "addons.install" -> actionResult(
                    actions().installAddon(
                        params.text("url"),
                        params.text("sha256")
                    )
                )
                "addons.remove" -> actionResult(
                    actions().removeAddon(params.text("addonId"))
                )
                "domains.read" -> domains()
                "databases.read" -> databases(params)
                "databases.query" -> databaseQuery(params)
                "programs.read" -> programs()
                "device.action" -> deviceAction(params)
                else -> refused(
                    "This phone does not carry that fleet operation."
                )
            }
        } catch (e: FleetRefusal) {
            throw e
        } catch (e: Exception) {
            throw FleetRefusal(
                e.message?.take(300)
                    ?: "The selected phone could not finish that work."
            )
        }
    }

    private fun overview(): JsonObject {
        val host = data().hostStatus()
        val metrics = data().deviceMetrics()
        val rows = JsonArray()
        rows.add(row(
            "Selected phone",
            listOfNotNull(
                metrics.model,
                metrics.androidRelease?.let { "Android $it" },
                "device " + host.deviceId
            ).joinToString(" · "),
            "AGT " + appVersion()
        ))
        rows.add(row(
            "Deployments",
            host.deploymentsRunning.toString() +
                " running of " + host.deploymentsTotal,
            ""
        ))
        rows.add(row("Jobs recorded", host.jobsTotal.toString(), ""))
        rows.add(row("Add ons", host.addonsTotal.toString(), ""))
        rows.add(row(
            "Feature spec", "Version " + host.specVersion, ""
        ))
        for (connection in data().connections()) {
            rows.add(row(
                connection.name,
                connection.detail,
                connection.state.ifBlank { "Unknown" }
            ))
        }
        return section("overview", "Overview", rows)
    }

    private fun deployments(): JsonObject {
        val rows = JsonArray()
        for (item in data().deployments()) {
            rows.add(row(
                item.name,
                "id " + item.id + " · port " + item.port +
                    " · profile " + item.activeProfile +
                    if (item.slug.isBlank()) {
                        ""
                    } else {
                        " · " + item.slug
                    },
                item.status,
                "?log=" + item.id
            ))
        }
        if (rows.size() == 0) {
            rows.add(row(
                "No deployments yet",
                "Create one from this page and it will run " +
                    "on the selected phone.",
                ""
            ))
        }
        return section("deployments", "Deployments", rows)
    }

    private fun deploymentLogs(params: JsonObject): JsonObject {
        val wanted = params.text("deploymentId")
        val blocks = data().deploymentLogs().filter {
            wanted.isBlank() || it.deploymentId == wanted
        }
        val pre = blocks.joinToString("\n\n") { block ->
            block.name + "\n" + block.lines.takeLast(80)
                .joinToString("\n")
        }.take(60_000)
        val rows = JsonArray()
        if (blocks.isEmpty()) {
            rows.add(row(
                "No log lines yet",
                "The selected phone holds no log block for that deployment.",
                ""
            ))
        }
        return section("deployments", "Deployment logs", rows, pre)
    }

    private fun terminal(params: JsonObject): JsonObject {
        val command = params.text("command").trim()
        if (command.isBlank()) {
            return refused("Write one command first.")
        }
        if (command.length > 4000) {
            return refused("That command is too long for the fleet road.")
        }
        val (code, output) = runCommand(command)
        val rows = JsonArray()
        rows.add(row("Exit code", code.toString(), ""))
        return section(
            "terminal", "Terminal", rows,
            output.take(60_000)
        )
    }

    private fun files(params: JsonObject): JsonObject {
        val rootKey = params.text("rootKey")
        val rows = JsonArray()
        if (rootKey.isBlank()) {
            for (root in data().storageRoots()) {
                rows.add(row(
                    root.label,
                    "Root key " + root.key,
                    "Open",
                    "?rootKey=" + root.key
                ))
            }
            if (rows.size() == 0) {
                rows.add(row(
                    "No storage roots offered",
                    "The selected phone offers no storage root to the dashboard.",
                    ""
                ))
            }
            return section("files", "Files and storage", rows)
        }
        val entries = data().storageEntries(rootKey)
        for (entry in entries.take(300)) {
            rows.add(row(
                entry.name,
                entry.path + if (entry.isDir) {
                    " · folder"
                } else {
                    " · " + bytes(entry.sizeBytes)
                },
                if (entry.isDir) "Folder" else "File"
            ))
        }
        if (rows.size() == 0) {
            rows.add(row(
                "Nothing listed",
                "That root is empty here, or the root key is not offered on this phone.",
                ""
            ))
        }
        return section("files", "Files and storage", rows)
    }

    private fun confinedFile(
        rootKey: String,
        path: String
    ): File? {
        if (rootKey.isBlank() || path.isBlank()) return null
        if (path.contains('\u0000')) return null
        val reader = storageReader() ?: return null
        val file = reader.fileFor(rootKey, path) ?: return null
        val root = reader.dirForKey(rootKey)?.canonicalFile
            ?: return null
        val target = file.canonicalFile
        if (target.path == root.path) return null
        if (!target.path.startsWith(root.path + File.separator)) {
            return null
        }
        return target
    }

    private fun fileWrite(params: JsonObject): JsonObject {
        val file = confinedFile(
            params.text("rootKey"), params.text("path")
        ) ?: return refused(
            "That path is not inside a storage root this phone offers."
        )
        val text = params.text("text")
        if (text.length > 100_000) {
            return refused("That text is too large for one fleet write.")
        }
        if (file.isDirectory) {
            return refused("That path is a folder on this phone.")
        }
        file.parentFile?.mkdirs()
        file.writeText(text)
        return message(
            "Wrote " + text.length + " characters on this phone."
        )
    }

    private fun fileDelete(params: JsonObject): JsonObject {
        val file = confinedFile(
            params.text("rootKey"), params.text("path")
        ) ?: return refused(
            "That path is not inside a storage root this phone offers."
        )
        if (!file.exists()) {
            return refused("That file does not stand on this phone.")
        }
        if (file.isDirectory) {
            return refused(
                "The fleet road deletes files only, not folders."
            )
        }
        return if (file.delete()) {
            message("File deleted on this phone.")
        } else {
            refused("This phone could not delete that file.")
        }
    }

    private fun resources(): JsonObject {
        val metrics = data().deviceMetrics()
        val rows = JsonArray()
        metrics.model?.let { rows.add(row("Model", it, "")) }
        metrics.androidRelease?.let {
            rows.add(row("Android", it, ""))
        }
        metrics.cpuLoadPercent?.let {
            rows.add(row(
                "Processor",
                String.format("%.0f percent", it),
                metrics.cpuCores?.let { cores -> "$cores cores" } ?: ""
            ))
        }
        metrics.batteryPercent?.let {
            rows.add(row(
                "Battery",
                it.toString() + " percent" +
                    if (metrics.batteryCharging == true) {
                        ", charging"
                    } else {
                        ""
                    },
                metrics.batteryTempC?.let { temp ->
                    String.format("%.1f C", temp)
                } ?: ""
            ))
        }
        if (metrics.memoryTotalBytes != null) {
            rows.add(row(
                "Memory",
                bytes(metrics.memoryUsedBytes) + " used of " +
                    bytes(metrics.memoryTotalBytes),
                ""
            ))
        }
        if (metrics.storageTotalBytes != null) {
            rows.add(row(
                "Storage",
                bytes(metrics.storageUsedBytes) + " used of " +
                    bytes(metrics.storageTotalBytes),
                ""
            ))
        }
        metrics.uptimeMs?.let {
            rows.add(row("Uptime", duration(it), ""))
        }
        if (rows.size() == 0) {
            rows.add(row(
                "No resource reading yet",
                "The selected phone has not carried a metrics reading.",
                ""
            ))
        }
        return section("resources", "Resources", rows)
    }

    private fun usb(): JsonObject {
        val page = data().usbPage("", "")
        val rows = JsonArray()
        rows.add(row(
            "Computer link",
            page.pcLink.summary,
            page.pcLink.kind
        ))
        rows.add(row(
            "USB host",
            if (page.hostSupported) {
                "This phone can host USB devices."
            } else {
                "This phone does not report USB host support."
            },
            page.access.mode
        ))
        for (device in page.devices) {
            rows.add(row(
                device.name,
                device.kind + " · " + device.vendorProduct +
                    " · " + device.permission,
                device.className
            ))
        }
        for (volume in page.volumes) {
            rows.add(row(
                volume.name,
                volume.kind + " · " + volume.state + " · " +
                    bytes(volume.freeBytes) + " free of " +
                    bytes(volume.totalBytes),
                volume.access
            ))
        }
        if (page.devices.isEmpty() && page.volumes.isEmpty()) {
            rows.add(row(
                "Nothing plugged in",
                "No USB device or volume stands on the selected phone.",
                ""
            ))
        }
        return section("usb", "USB", rows)
    }

    private fun sd(): JsonObject {
        val page = data().sdPage("", "", "", false)
        val rows = JsonArray()
        val card = page.card
        if (card == null) {
            rows.add(row(
                "No SD card",
                "The selected phone reports no SD card standing.",
                page.access.mode
            ))
        } else {
            rows.add(row(
                card.name,
                card.state + " · " + bytes(card.freeBytes) +
                    " free of " + bytes(card.totalBytes),
                card.access
            ))
        }
        for (volume in page.volumes) {
            if (card != null && volume.id == card.id) continue
            rows.add(row(
                volume.name,
                volume.kind + " · " + volume.state,
                volume.access
            ))
        }
        return section("sd", "SD card", rows)
    }

    private fun extension(): JsonObject {
        val rows = JsonArray()
        for ((title, detail) in extensionRows()) {
            rows.add(row(title, detail, ""))
        }
        if (rows.size() == 0) {
            rows.add(row(
                "Extension standing not read",
                "The selected phone did not carry an Extension reading.",
                ""
            ))
        }
        rows.add(row(
            "Pairing road",
            "QR family pairing lives in Extension on each phone. " +
                "The fleet road carries the dashboard sections. " +
                "It does not move pairing secrets.",
            ""
        ))
        return section("extension", "Extension", rows)
    }

    private fun settings(): JsonObject {
        val (theme, layout) = readSettings()
        val rows = JsonArray()
        rows.add(row("AGT version", appVersion(), ""))
        rows.add(row("Device id", deviceId(), ""))
        rows.add(row("Dashboard theme", theme, ""))
        rows.add(row("Dashboard layout", layout, ""))
        rows.add(row(
            "Secrets",
            "Passwords and secrets never ride the fleet road.",
            ""
        ))
        return section("settings", "Settings", rows)
    }

    private fun settingsWrite(params: JsonObject): JsonObject {
        val theme = params.text("theme").trim().lowercase()
        val layout = params.text("layout").trim().lowercase()
        if (theme.isNotEmpty() && theme !in setOf("dark", "light")) {
            return refused("Theme must be dark or light.")
        }
        if (layout.isNotEmpty() &&
            layout !in setOf("sidebar", "topbar")
        ) {
            return refused("Layout must be sidebar or topbar.")
        }
        if (theme.isEmpty() && layout.isEmpty()) {
            return refused("Pick a theme or a layout first.")
        }
        return if (writeSettings(theme, layout)) {
            message("Settings saved on this phone.")
        } else {
            refused("This phone could not save those settings.")
        }
    }

    private fun addons(): JsonObject {
        val rows = JsonArray()
        for (addon in data().libraryAddons()) {
            rows.add(row(
                addon.name,
                "id " + addon.id + " · " + addon.description,
                addon.version
            ))
        }
        for (runtime in data().libraryRuntimes()) {
            rows.add(row(
                runtime.name,
                "Runtime installed by " + runtime.installedBy,
                runtime.version
            ))
        }
        if (rows.size() == 0) {
            rows.add(row(
                "No add ons yet",
                "The selected phone holds no installed add on.",
                ""
            ))
        }
        return section("addons", "Add ons", rows)
    }

    private fun domains(): JsonObject {
        val view = data().domains()
        val rows = JsonArray()
        rows.add(row(
            "Tunnel",
            view.tunnelHostname.ifBlank {
                "No tunnel hostname read yet"
            },
            view.tunnelState.ifBlank { "Unknown" }
        ))
        rows.add(row(
            "Dashboard address",
            view.dashboardAddress.ifBlank { "Not read yet" },
            ""
        ))
        for (entry in view.entries) {
            rows.add(row(entry.name, entry.address, entry.status))
        }
        return section("domains", "Domains", rows)
    }

    private fun databases(params: JsonObject): JsonObject {
        val rootKey = params.text("rootKey")
        val path = params.text("path")
        val table = params.text("table")
        val rows = JsonArray()
        if (rootKey.isBlank() || path.isBlank()) {
            for (file in data().databases().take(200)) {
                rows.add(row(
                    file.path,
                    "Root key " + file.rootKey + " · " +
                        bytes(file.sizeBytes) + " · " +
                        file.ownerLabel,
                    "Open",
                    "?rootKey=" + file.rootKey + "&path=" + file.path
                ))
            }
            if (rows.size() == 0) {
                rows.add(row(
                    "No databases found",
                    "The scan found no database file on the selected phone.",
                    ""
                ))
            }
            return section("databases", "Databases", rows)
        }
        if (table.isBlank()) {
            val tables = data().databaseTables(rootKey, path)
            if (tables == null) {
                rows.add(row(
                    "Cannot open that database",
                    "The selected phone could not open it as a database.",
                    ""
                ))
            } else {
                for (name in tables) {
                    rows.add(row(
                        name,
                        "Table in " + path,
                        "Open",
                        "?rootKey=" + rootKey + "&path=" + path +
                            "&table=" + name
                    ))
                }
            }
            return section("databases", "Databases", rows)
        }
        val page = params.int("page").coerceAtLeast(0)
        val view = data().databaseRows(rootKey, path, table, page)
        if (view == null) {
            rows.add(row(
                "No rows read",
                "That table could not be read on the selected phone.",
                ""
            ))
            return section("databases", "Databases", rows)
        }
        val pre = buildString {
            append(view.columns.joinToString(" | "))
            for (rowValues in view.rows.take(100)) {
                append("\n")
                append(rowValues.joinToString(" | "))
            }
            if (view.hasMore) {
                append("\nMore rows stand on the next page.")
            }
        }.take(60_000)
        return section("databases", "Databases", rows, pre)
    }

    private fun databaseQuery(params: JsonObject): JsonObject {
        val result = data().databaseQuery(
            params.text("rootKey"),
            params.text("path"),
            params.text("sql")
        )
        val view = result.view
        if (view == null) {
            return refused(
                result.error ?: "That query was refused here."
            )
        }
        val pre = buildString {
            append(view.columns.joinToString(" | "))
            for (rowValues in view.rows.take(100)) {
                append("\n")
                append(rowValues.joinToString(" | "))
            }
        }.take(60_000)
        return section(
            "databases", "Databases", JsonArray(), pre
        )
    }

    private fun programs(): JsonObject {
        val rows = JsonArray()
        for (item in data().deployments()) {
            rows.add(row(
                item.name,
                "Deployment program · id " + item.id,
                item.status,
                "?log=" + item.id
            ))
        }
        for (macro in data().macros()) {
            rows.add(row(
                macro.name,
                "MacroPad program",
                macro.icon
            ))
        }
        if (rows.size() == 0) {
            rows.add(row(
                "No programs yet",
                "No deployment or macro program stands on the selected phone.",
                ""
            ))
        }
        return section("programs", "Programs", rows)
    }

    private fun deviceAction(params: JsonObject): JsonObject {
        val op = params.text("deviceOp").trim()
        if (op.isBlank()) return refused("Name the device operation.")
        val fields = mutableMapOf<String, String>()
        val raw = params.get("fields")
        if (raw != null && raw.isJsonObject) {
            for ((key, value) in raw.asJsonObject.entrySet()) {
                if (key.length <= 80 && value.isJsonPrimitive) {
                    fields[key] = value.asString.take(2000)
                }
            }
        }
        return actionResult(actions().deviceAction(op, fields))
    }

    private fun actionResult(result: ActionResult): JsonObject =
        if (result.ok) {
            message(result.message)
        } else {
            throw FleetRefusal(result.message.take(500))
        }

    private fun refused(words: String): Nothing =
        throw FleetRefusal(words.take(500))

    private fun message(words: String): JsonObject {
        val rows = JsonArray()
        rows.add(row("Result", words, ""))
        return section("result", "Result", rows)
    }

    private fun section(
        key: String,
        title: String,
        rows: JsonArray,
        pre: String = ""
    ): JsonObject = JsonObject().apply {
        addProperty("section", key)
        addProperty("title", title)
        add("rows", rows)
        addProperty("pre", pre)
        addProperty("appVersion", appVersion())
        addProperty("deviceId", deviceId())
    }

    private fun row(
        title: String,
        detail: String,
        badge: String,
        href: String = ""
    ): JsonObject = JsonObject().apply {
        addProperty("title", title.take(300))
        addProperty("detail", detail.take(1000))
        addProperty("badge", badge.take(80))
        addProperty("href", href.take(500))
    }

    private fun bytes(value: Long?): String {
        if (value == null) return "Not reported"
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
            String.format("%.1f", amount)
        }
        return text + " " + units[unit]
    }

    private fun duration(ms: Long): String {
        val hours = ms / 3_600_000L
        val minutes = (ms % 3_600_000L) / 60_000L
        return if (hours > 0) {
            hours.toString() + " hours " + minutes + " minutes"
        } else {
            minutes.toString() + " minutes"
        }
    }
}

private fun JsonObject.text(key: String): String {
    val value = get(key) ?: return ""
    return if (value.isJsonPrimitive) {
        try { value.asString } catch (e: Exception) { "" }
    } else {
        ""
    }
}

private fun JsonObject.int(key: String): Int {
    val value = get(key) ?: return 0
    return try { value.asInt } catch (e: Exception) { 0 }
}
