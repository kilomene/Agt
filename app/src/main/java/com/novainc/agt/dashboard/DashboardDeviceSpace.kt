package com.novainc.agt.dashboard

import java.net.URLEncoder

/** One device with its own space in the dashboard.
 *
 * The phone itself is always the first space and its
 * pages stand exactly as they stood. A paired computer
 * gets a space whose parts open the real computer views
 * through the pair. Another Android phone gets a space
 * whose parts open through the signed fleet road, routed
 * by that phone fingerprint only. Nothing in a
 * space is invented: a part either opens a live view or
 * says why it cannot yet. */
data class SpaceDeviceView(
    val id: String,
    val name: String,
    /** phone, computer or agt */
    val kind: String,
    val detail: String,
    val state: String,
    /** True when dashboard work already goes to this
     * device: the phone itself, or the picked computer. */
    val working: Boolean
)

/** One part of a device space. A null href means the
 * part has no live road yet and the words say so. */
data class SpaceSectionView(
    val key: String,
    val title: String,
    val words: String,
    val href: String?,
    val state: String
)

data class DeviceSpaceView(
    val devices: List<SpaceDeviceView>,
    val selectedId: String,
    val facts: List<Pair<String, String>>
) {
    val selected: SpaceDeviceView
        get() = devices.firstOrNull { it.id == selectedId }
            ?: devices.first()
}

object DashboardDeviceSpace {

    const val LOCAL_ID = "local"

    private fun esc(value: String): String = Html.esc(value)

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    fun computerId(name: String): String = "pc:" + name

    fun localDevice(model: String?, deviceId: String): SpaceDeviceView =
        SpaceDeviceView(
            id = LOCAL_ID,
            name = "This phone",
            kind = "phone",
            detail = listOfNotNull(
                model?.takeIf { it.isNotBlank() },
                deviceId.takeIf { it.isNotBlank() }
                    ?.let { "device " + it.take(12) }
            ).joinToString(" · "),
            state = "Working here",
            working = true
        )

    /** Every space the dashboard can honestly name: this
     * phone first, then each paired computer from the
     * real pair reading, then any further AGT device a
     * reader hands in. One entry per device id. */
    fun devices(
        local: SpaceDeviceView,
        pc: PcPageView?,
        extra: List<SpaceDeviceView> = emptyList()
    ): List<SpaceDeviceView> {
        val out = mutableListOf(local)
        val seen = mutableSetOf(local.id)
        if (pc != null) {
            val computers = pc.computers.ifEmpty {
                if (pc.paired && pc.nodeName.isNotBlank()) {
                    listOf(
                        PcComputerView(
                            id = "", name = pc.nodeName,
                            detail = pc.nodeState, state = "",
                            selected = true, macAddress = "",
                            lastWord = ""
                        )
                    )
                } else {
                    emptyList()
                }
            }
            for (computer in computers) {
                val view = SpaceDeviceView(
                    id = computerId(computer.name),
                    name = computer.name,
                    kind = "computer",
                    detail = computer.detail,
                    state = when {
                        computer.selected -> "Work goes here"
                        computer.state.isNotBlank() -> computer.state
                        else -> "Paired"
                    },
                    working = computer.selected
                )
                if (seen.add(view.id)) out += view
            }
        }
        for (device in extra) {
            if (device.id.isNotBlank() && seen.add(device.id)) {
                out += device
            }
        }
        return out
    }

    /** The parts of one space, each mapped to the view
     * that truly serves it for that device. The phone
     * parts open the phone pages. The picked computer
     * parts open the PC pages, which operate that
     * computer through the pair: terminal by
     * terminal.run, logs by hosting.logs with the audit
     * log beside it, and deployments, resources, storage,
     * extension, settings, add ons, domains and databases
     * by hosting.<section>. */
    fun sections(device: SpaceDeviceView): List<SpaceSectionView> =
        when (device.kind) {
            "phone" -> phoneSections()
            "computer" -> computerSections(device)
            else -> fleetSections(device)
        }

    private fun phoneSections(): List<SpaceSectionView> = listOf(
        SpaceSectionView(
            "overview", "Overview",
            "The phone at a glance, with its connections and counts.",
            "/", "Live here"
        ),
        SpaceSectionView(
            "files", "Files",
            "Browse the folders this phone shares with the dashboard.",
            "/storage", "Live here"
        ),
        SpaceSectionView(
            "terminal", "Terminal",
            "A real shell on this phone, typed from here.",
            "/terminal", "Live here"
        ),
        SpaceSectionView(
            "programs", "Programs",
            "Work running on this phone lives with its deployments.",
            "/deployments", "Live here"
        ),
        SpaceSectionView(
            "screen", "Screen",
            "There is no screen view of this phone, because the " +
                "dashboard already runs on it. Nothing is faked " +
                "to fill the space.",
            null, "No screen view"
        ),
        SpaceSectionView(
            "usb", "USB",
            "Things plugged into this phone, and the cable state.",
            "/usb", "Live here"
        ),
        SpaceSectionView(
            "storage", "Storage",
            "Storage roots on this phone, with the SD card beside them.",
            "/storage", "Live here"
        ),
        SpaceSectionView(
            "deployments", "Deployments",
            "Services this phone runs, with their controls.",
            "/deployments", "Live here"
        ),
        SpaceSectionView(
            "logs", "Logs",
            "Deployment logs and the action log of this phone.",
            "/logs", "Live here"
        ),
        SpaceSectionView(
            "resources", "Resources",
            "Processor, memory, battery and network of this phone.",
            "/resources", "Live here"
        ),
        SpaceSectionView(
            "extension", "Extension",
            "The extension surface of this phone, with its services.",
            "/extension", "Live here"
        ),
        SpaceSectionView(
            "settings", "Settings",
            "Dashboard and host settings of this phone.",
            "/settings", "Live here"
        ),
        SpaceSectionView(
            "addons", "Add ons",
            "Add ons installed on this phone, with the road to add more.",
            "/addons", "Live here"
        ),
        SpaceSectionView(
            "domains", "Domains",
            "Domains and tunnel records routing to this phone.",
            "/domains", "Live here"
        ),
        SpaceSectionView(
            "databases", "Databases",
            "Databases held on this phone, opened from here.",
            "/databases", "Live here"
        )
    )

    private fun computerSections(
        device: SpaceDeviceView
    ): List<SpaceSectionView> {
        val name = device.name
        if (!device.working) {
            val pick = "Pick this computer first. Dashboard work " +
                "goes to one picked computer at a time, so this " +
                "part stays shut until " + name + " is the picked one."
            fun shut(key: String, title: String) = SpaceSectionView(
                key, title, pick, null, "Pick it first"
            )
            return listOf(
                SpaceSectionView(
                    "overview", "Overview",
                    "Every paired computer, with " + name +
                        " standing in the list.",
                    "/pc/computers?computer=" + enc(name), "Live view"
                ),
                shut("files", "Files"),
                shut("terminal", "Terminal"),
                shut("programs", "Programs"),
                shut("screen", "Screen"),
                shut("usb", "USB"),
                shut("storage", "Storage"),
                shut("deployments", "Deployments"),
                SpaceSectionView(
                    "logs", "Logs",
                    "Actions the pair ran on " + name +
                        ", read through the pair. Its hosting " +
                        "logs open once it is the picked computer.",
                    "/pc/audit?computer=" + enc(name), "Live view"
                ),
                shut("resources", "Resources"),
                shut("extension", "Extension"),
                shut("settings", "Settings"),
                shut("addons", "Add ons"),
                shut("domains", "Domains"),
                shut("databases", "Databases")
            )
        }
        val road = "Opens on " + name + " through the pair."
        return listOf(
            SpaceSectionView(
                "overview", "Overview",
                "Health, link road and approvals of " + name + ". " + road,
                "/pc", "Live view"
            ),
            SpaceSectionView(
                "files", "Files",
                "Browse the drive of " + name + " and copy both ways. " + road,
                "/pc/files", "Live view"
            ),
            SpaceSectionView(
                "terminal", "Terminal",
                "A real console on " + name + ", typed from here. " + road,
                "/pc/terminal", "Live view"
            ),
            SpaceSectionView(
                "programs", "Programs",
                "What is running on " + name + ", opened and closed from here. " + road,
                "/pc/programs", "Live view"
            ),
            SpaceSectionView(
                "screen", "Screen",
                "See the screen of " + name + " and drive mouse and keys. " + road,
                "/pc/screen", "Live view"
            ),
            SpaceSectionView(
                "usb", "USB",
                "Everything plugged into " + name + ", named plainly. " + road,
                "/pc/usb", "Live view"
            ),
            SpaceSectionView(
                "storage", "Storage",
                "Volumes and drive space of " + name +
                    ", with its drive one step away in files. " + road,
                "/pc/storage", "Live view"
            ),
            SpaceSectionView(
                "deployments", "Deployments",
                "Work hosted on " + name +
                    ", started, stopped and read from here. " + road,
                "/pc/deployments", "Live view"
            ),
            SpaceSectionView(
                "logs", "Logs",
                "Log lines from work on " + name +
                    ", with the audit log of pair actions beside them. " +
                    road,
                "/pc/logs", "Live view"
            ),
            SpaceSectionView(
                "resources", "Resources",
                "Processor, memory and drive readings of " + name +
                    ". " + road,
                "/pc/resources", "Live view"
            ),
            SpaceSectionView(
                "extension", "Extension",
                "The extension surface of " + name + ". " + road,
                "/pc/extension", "Live view"
            ),
            SpaceSectionView(
                "settings", "Settings",
                "Settings of " + name +
                    ", with power and pairing beside them. " + road,
                "/pc/settings", "Live view"
            ),
            SpaceSectionView(
                "addons", "Add ons",
                "Add ons held by " + name +
                    ", operated from here. " + road,
                "/pc/addons", "Live view"
            ),
            SpaceSectionView(
                "domains", "Domains",
                "Domains and tunnel records routing to " + name +
                    ". " + road,
                "/pc/domains", "Live view"
            ),
            SpaceSectionView(
                "databases", "Databases",
                "Databases held by " + name +
                    ", read from here. " + road,
                "/pc/databases", "Live view"
            )
        )
    }

    private fun fleetSections(
        device: SpaceDeviceView
    ): List<SpaceSectionView> {
        val fingerprint = device.id.removePrefix("fleet:")
        val titles = listOf(
            "overview" to "Overview",
            "files" to "Files and storage",
            "terminal" to "Terminal",
            "programs" to "Programs",
            "usb" to "USB",
            "sd" to "SD card",
            "deployments" to "Deployments",
            "resources" to "Resources",
            "extension" to "Extension",
            "settings" to "Settings",
            "addons" to "Add ons",
            "domains" to "Domains",
            "databases" to "Databases"
        )
        return titles.map { (key, title) ->
            SpaceSectionView(
                key, title,
                "Opens on " + device.name + " through the " +
                    "signed fleet road. If that phone is " +
                    "offline, the page says so and work waits " +
                    "in the queue instead of acting here.",
                DashboardFleet.deviceHref(fingerprint, key),
                "Fleet road"
            )
        } + SpaceSectionView(
            "screen", "Screen",
            "There is no live screen view of another phone " +
                "over the fleet road yet. Nothing is faked " +
                "to fill the space.",
            null, "No screen view"
        )
    }

    /** Facts for the head of a space, only values a real
     * reading carried. Empty values never render. */
    fun localFacts(
        host: HostStatus, metrics: DeviceMetrics
    ): List<Pair<String, String>> {
        val facts = mutableListOf<Pair<String, String>>()
        metrics.model?.takeIf { it.isNotBlank() }
            ?.let { facts += "Model" to it }
        metrics.androidRelease?.takeIf { it.isNotBlank() }
            ?.let { facts += "Android" to it }
        facts += "Deployments" to
            (host.deploymentsRunning.toString() + " running of " +
                host.deploymentsTotal)
        facts += "Jobs recorded" to host.jobsTotal.toString()
        metrics.batteryPercent?.let {
            facts += "Battery" to (it.toString() + " percent" +
                if (metrics.batteryCharging == true) ", charging" else "")
        }
        metrics.cpuLoadPercent?.let {
            facts += "Processor" to
                (String.format(java.util.Locale.US, "%.0f", it) + " percent")
        }
        return facts
    }

    fun computerFacts(
        device: SpaceDeviceView, pc: PcPageView?
    ): List<Pair<String, String>> {
        val facts = mutableListOf<Pair<String, String>>()
        if (device.detail.isNotBlank()) {
            facts += "Pair" to device.detail
        }
        facts += "Standing" to device.state
        if (pc != null && device.working) {
            if (pc.nodeState.isNotBlank()) {
                facts += "Node" to pc.nodeState
            }
            pc.cpuPercent?.let {
                facts += "Processor" to
                    (String.format(java.util.Locale.US, "%.0f", it) +
                        " percent")
            }
            if (pc.memoryFreeBytes != null) {
                facts += "Memory free" to bytes(pc.memoryFreeBytes) +
                    (pc.memoryTotalBytes?.let { " of " + bytes(it) } ?: "")
            }
            if (pc.driveFreeBytes != null) {
                facts += "Drive free" to bytes(pc.driveFreeBytes) +
                    (pc.driveTotalBytes?.let { " of " + bytes(it) } ?: "")
            }
            if (pc.approvalCount > 0) {
                facts += "Approvals waiting" to
                    pc.approvalCount.toString()
            }
            if (pc.error.isNotBlank()) {
                facts += "Last word" to pc.error
            }
        }
        return facts
    }

    fun deviceFacts(device: SpaceDeviceView): List<Pair<String, String>> {
        val facts = mutableListOf<Pair<String, String>>()
        if (device.detail.isNotBlank()) facts += "Device" to device.detail
        if (device.state.isNotBlank()) facts += "Standing" to device.state
        return facts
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
            String.format(java.util.Locale.US, "%.1f", amount)
        }
        return text + " " + units[unit]
    }

    private fun kindWords(kind: String): String = when (kind) {
        "phone" -> "Phone"
        "computer" -> "Computer"
        "agt" -> "Android phone"
        else -> "AGT device"
    }

    /** The selector that stands at the top of the shell:
     * one chip per device space, the picked space marked,
     * and the road to add a device always in reach. */
    fun selector(
        devices: List<SpaceDeviceView>, selectedId: String
    ): String {
        val chips = devices.joinToString("") { device ->
            val on = device.id == selectedId
            val cls = if (on) "space-chip on" else "space-chip"
            val current = if (on) """ aria-current="page"""" else ""
            val dot = if (device.working) {
                """<span class="space-dot"></span>"""
            } else {
                """<span class="space-dot dim"></span>"""
            }
            val href = if (device.kind == "agt") {
                DashboardFleet.deviceHref(
                    device.id.removePrefix("fleet:"), "overview"
                )
            } else {
                "/space?device=" + enc(device.id)
            }
            """<a class="$cls" href="${esc(href)}"$current>$dot<span class="space-chip-name">${esc(device.name)}</span><span class="space-chip-kind">${esc(kindWords(device.kind))}</span></a>"""
        }
        return """<div class="space-bar"><span class="space-bar-label">Device space</span><div class="space-chips">$chips<a class="space-chip add" href="/pc/computers"><span class="space-chip-name">Add a device</span><span class="space-chip-kind">Pair a computer</span></a></div></div>"""
    }

    fun page(
        view: DeviceSpaceView, theme: String,
        layout: String = "sidebar", csrf: String = "",
        notice: String? = null, noticeOk: Boolean = true
    ): String {
        val device = view.selected
        val facts = if (view.facts.isEmpty()) {
            ""
        } else {
            val rows = view.facts.joinToString("") { (k, v) ->
                """<div class="kv"><span class="k">${esc(k)}</span><span class="v">${esc(v)}</span></div>"""
            }
            """<div class="card pc-wide"><div class="label">Standing of ${esc(device.name)}</div>$rows</div>"""
        }
        val pick = if (device.kind == "computer" && !device.working) {
            """<div class="card pc-wide"><div class="label">Working computer</div><p class="pc-card-text">Dashboard work goes to one picked computer at a time. Pick ${esc(device.name)} and its deployments, logs, resources, storage, terminal, extension, settings, add ons, domains, databases, files, programs, screen and USB open here through the pair. The phone space stays exactly as it is.</p><form method="post" action="/pc/action" class="pc-form">${DashboardPages.csrfField(csrf)}<input type="hidden" name="op" value="select_computer"><input type="hidden" name="section" value="space"><input type="hidden" name="computer" value="${esc(device.name)}"><button type="submit" class="btn-link">Work on ${esc(device.name)}</button></form></div>"""
        } else {
            ""
        }
        val alone = if (view.devices.size == 1) {
            """<div class="card pc-wide"><div class="label">More spaces</div><p class="pc-card-text">No other device stands in the family record yet, so this phone is the only space. Pair a computer, or pair another Android phone from Extension, and it gets a space of its own beside this one inside the same dashboard.</p><p><a class="mini-btn" href="/fleet">Open the fleet</a> <a class="mini-btn" href="/pc/computers">Pair a computer</a></p></div>"""
        } else {
            ""
        }
        val cards = sections(device).joinToString("") { section ->
            val foot = if (section.href != null) {
                """<p><a href="${esc(section.href)}">Open ${esc(section.title)}</a></p>"""
            } else {
                ""
            }
            val tagCls = if (section.href != null) {
                "pc-tag ok"
            } else {
                "pc-tag warn"
            }
            """<div class="card"><div class="space-card-head"><h2 class="pc-card-title">${esc(section.title)}</h2><span class="$tagCls">${esc(section.state)}</span></div><p class="pc-card-text">${esc(section.words)}</p>$foot</div>"""
        }
        val sub = when (device.kind) {
            "phone" -> "The space of this phone. Every part opens " +
                "the view that already serves it, unchanged."
            "computer" -> "The space of " + device.name + ". Every " +
                "live part opens on that computer through the " +
                "pair, and a part with no road yet says so plainly."
            else -> "The space of " + device.name + ". Its parts " +
                "open on that phone through the signed fleet " +
                "road, and say plainly when it cannot answer."
        }
        val body = """<div class="pc-spread"><div><h1>${esc(device.name)}</h1><p class="sub">${esc(sub)}</p></div><span class="pc-pill"><span class="pc-dot${if (device.working) "" else " amber"}"></span>${esc(device.state)}</span></div>${DashboardPages.deviceNotice(notice, noticeOk)}$facts$pick$alone<h3 class="pc-sec">Parts of this space</h3><div class="pc-grid3">$cards</div>"""
        return DashboardPages.deviceShell(
            device.name + " space", theme, "space", body, layout, csrf,
            selector(view.devices, device.id)
        )
    }
}
