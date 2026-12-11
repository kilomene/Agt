package com.novainc.agt.dashboard

import java.net.URLEncoder

/** USB, SD card and RAM reliever pages. Every value here
 * comes from the view records the readers shape, so an
 * empty or missing state is shown plainly and never
 * dressed up as a reading. */
object DashboardDevicePages {

    private fun esc(value: String): String = Html.esc(value)

    private fun bytes(value: Long): String {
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

    private fun duration(ms: Long): String {
        val minutes = ms / 60000
        if (minutes < 60) return minutes.toString() + " min"
        val hours = minutes / 60
        if (hours < 24) return hours.toString() + " h " + (minutes % 60) + " min"
        return (hours / 24).toString() + " d " + (hours % 24) + " h"
    }

    private fun hidden(name: String, value: String): String =
        """<input type="hidden" name="$name" value="${esc(value)}">"""

    private fun actionForm(
        csrf: String, op: String, label: String,
        fields: Map<String, String>, danger: Boolean = false
    ): String {
        val hiddenFields = fields.entries.joinToString("") { hidden(it.key, it.value) }
        val cls = if (danger) "mini-btn danger" else "mini-btn"
        return """<form method="post" action="/devices/action" class="act-form">${DashboardPages.csrfField(csrf)}${hidden("op", op)}$hiddenFields<button type="submit" class="$cls">${esc(label)}</button></form>"""
    }

    private fun volumeCard(v: VolumeView, csrf: String, browseBase: String): String {
        val percent = if (v.totalBytes > 0) {
            (v.usedBytes * 100 / v.totalBytes).coerceIn(0, 100)
        } else {
            0
        }
        val browse = if (v.browsable) {
            """<a class="mini-btn" href="$browseBase?volume=${URLEncoder.encode(v.id, "UTF-8")}">Browse files</a>"""
        } else {
            ""
        }
        val fs = v.fileSystem?.let { " · " + esc(it) } ?: ""
        return """<div class="card"><div class="label">${esc(v.kind)}</div><div class="val">${esc(v.name)}</div><div class="metric-cap">${esc(v.state)} · ${esc(v.setup)} · ${esc(v.access)}$fs</div><div class="bar" style="--w:$percent%"></div><div class="metric-cap">${bytes(v.usedBytes)} used of ${bytes(v.totalBytes)} · ${bytes(v.freeBytes)} free</div>$browse</div>"""
    }

    private fun entryRows(
        volumeId: String, entries: List<VolumeEntryView>,
        csrf: String, browseBase: String, volumes: List<VolumeView>
    ): String {
        if (entries.isEmpty()) {
            return """<div class="empty">This folder is empty.</div>"""
        }
        val rows = entries.joinToString("") { e ->
            val nameCell = if (e.isDirectory) {
                """<a class="file-link" href="$browseBase?volume=${URLEncoder.encode(volumeId, "UTF-8")}&path=${URLEncoder.encode(e.path, "UTF-8")}">${esc(e.name)}</a>"""
            } else {
                esc(e.name)
            }
            val kind = if (e.isDirectory) "Folder" else "File"
            val size = if (e.isDirectory) "" else bytes(e.sizeBytes)
            val download = if (e.isDirectory) {
                """<a class="mini-btn" href="/api/storage/download?volume=${URLEncoder.encode(volumeId, "UTF-8")}&path=${URLEncoder.encode(e.path, "UTF-8")}&zip=1">Download zip</a>"""
            } else {
                """<a class="mini-btn" href="/api/storage/download?volume=${URLEncoder.encode(volumeId, "UTF-8")}&path=${URLEncoder.encode(e.path, "UTF-8")}">Download</a>"""
            }
            val destOptions = volumes.filter { it.id != volumeId && it.writable }
                .joinToString("") {
                    """<option value="${esc(it.id)}">${esc(it.name)}</option>"""
                }
            val copy = if (destOptions.isNotEmpty() && !e.isDirectory) {
                """<form method="post" action="/devices/action" class="act-form">${DashboardPages.csrfField(csrf)}${hidden("op", "copy")}${hidden("volume", volumeId)}${hidden("path", e.path)}<select name="destVolume">$destOptions</select><button type="submit" class="mini-btn">Copy to</button></form>"""
            } else {
                ""
            }
            val rename = """<form method="post" action="/devices/action" class="act-form">${DashboardPages.csrfField(csrf)}${hidden("op", "rename")}${hidden("volume", volumeId)}${hidden("path", e.path)}<input type="text" name="name" placeholder="New name"><button type="submit" class="mini-btn">Rename</button></form>"""
            val delete = """<form method="post" action="/devices/action" class="act-form" onsubmit="return confirm('Delete ${esc(e.name)} for good?')">${DashboardPages.csrfField(csrf)}${hidden("op", "delete")}${hidden("volume", volumeId)}${hidden("path", e.path)}${hidden("confirm", "yes")}<button type="submit" class="mini-btn danger">Delete</button></form>"""
            """<tr><td class="name-cell">$nameCell</td><td>$kind</td><td class="num-cell">$size</td><td class="time-cell">${DashboardPages.formatTime(e.modifiedMs)}</td><td class="actions-cell"><div class="file-actions">$download$copy$rename$delete</div></td></tr>"""
        }
        return """<div class="table-wrap"><table><thead><tr><th>Name</th><th>Kind</th><th>Size</th><th>Changed</th><th>Actions</th></tr></thead><tbody>$rows</tbody></table></div>"""
    }

    private fun browserBlock(
        volumeId: String, path: String, entries: List<VolumeEntryView>,
        note: String, csrf: String, browseBase: String,
        volumes: List<VolumeView>
    ): String {
        if (volumeId.isEmpty()) return ""
        val parent = path.substringBeforeLast('/', "")
        val up = if (path.isNotEmpty()) {
            """<a class="mini-btn" href="$browseBase?volume=${URLEncoder.encode(volumeId, "UTF-8")}&path=${URLEncoder.encode(parent, "UTF-8")}">Up one folder</a>"""
        } else {
            ""
        }
        val create = """<form method="post" action="/devices/action">${DashboardPages.csrfField(csrf)}${hidden("op", "mkdir")}${hidden("volume", volumeId)}${hidden("path", path)}<input type="text" name="name" placeholder="New folder name"><button type="submit" class="mini-btn">Create folder</button></form>"""
        val upload = """<label class="mini-btn">Upload a file here<input type="file" data-upload="1" data-volume="${esc(volumeId)}" data-dir="${esc(path)}" style="display:none"></label><span id="upload-note" class="metric-cap"></span>"""
        val noteHtml = if (note.isNotEmpty()) {
            """<div class="metric-cap">${esc(note)}</div>"""
        } else {
            ""
        }
        return """<h2>Files</h2><div class="metric-cap">Folder: ${esc(path.ifEmpty { "top folder" })}</div><div class="tool-row">$up$create$upload</div>$noteHtml${entryRows(volumeId, entries, csrf, browseBase, volumes)}"""
    }

    private fun accessCard(access: AccessView, csrf: String): String {
        val grant = if (access.grantRoad.isNotEmpty()) {
            actionForm(csrf, "grant_access", "Open the grant screen on the phone", emptyMap())
        } else {
            ""
        }
        return """<div class="card"><div class="label">Storage access</div><div class="val">${esc(access.mode)}</div><div class="metric-cap">${esc(access.explanation)}</div><div class="metric-cap">${esc(access.grantRoad)}</div><div class="metric-cap">${esc(access.reducedMode)}</div>$grant</div>"""
    }

    fun usb(
        view: UsbPageView, theme: String, layout: String = "sidebar",
        csrf: String = "", notice: String? = null, noticeOk: Boolean = true
    ): String {
        val devices = if (!view.hostSupported) {
            """<div class="empty">This phone does not offer USB host support, so things plugged into it cannot be listed.</div>"""
        } else if (view.devices.isEmpty()) {
            """<div class="empty">Nothing is plugged into the phone right now. Plug in a drive, keyboard, serial adapter or anything else and it will show here live.</div>"""
        } else {
            view.devices.joinToString("") { d ->
                val ask = if (d.permission.contains("granted", true)) {
                    ""
                } else {
                    actionForm(csrf, "usb_permission", "Ask permission on the phone", mapOf("device" to d.id))
                }
                val serial = d.serial?.let { """<div class="metric-cap">Serial ${esc(it)}</div>""" } ?: ""
                """<div class="card"><div class="label">${esc(d.kind)}</div><div class="val">${esc(d.name)}</div><div class="metric-cap">${esc(d.vendorProduct)} · ${esc(d.className)}</div><div class="metric-cap">${esc(d.permission)}</div><div class="metric-cap">${esc(d.interfacesText)}</div>$serial$ask</div>"""
            }
        }
        val mounted = view.volumes
            .filter { it.kind.contains("USB") || it.kind.contains("Removable") }
        val volumes = if (mounted.isEmpty()) {
            """<div class="empty">No drive is mounted right now. A plugged in drive Android mounts will show here with its size and free space.</div>"""
        } else {
            mounted.joinToString("") { volumeCard(it, csrf, "/usb") }
        }
        val pc = """<div class="card"><div class="label">Phone plugged into a computer</div><div class="val">${esc(view.pcLink.kind)}</div><div class="metric-cap">${esc(view.pcLink.summary)}</div><div class="metric-cap">Browsing the computer drive through the cable alone is not something Android lets an app do. That needs a companion program on the computer or a network road. This card shows the cable state honestly and never pretends the computer files are here.</div></div>"""
        val body = """<div id="device-live"></div><h1>USB</h1>${DashboardPages.deviceNotice(notice, noticeOk)}<div class="cards">$pc${accessCard(view.access, csrf)}</div><h2>Plugged into the phone</h2><div class="cards">$devices</div><h2>Drives Android has mounted</h2><div class="cards">$volumes</div>${browserBlock(view.listingVolumeId, view.listingPath, view.entries, view.listingNote, csrf, "/usb", view.volumes)}"""
        return DashboardPages.deviceShell("USB", theme, "usb", body, layout, csrf)
    }

    fun sd(
        view: SdPageView, theme: String, layout: String = "sidebar",
        csrf: String = "", notice: String? = null, noticeOk: Boolean = true
    ): String {
        val card = view.card
        val head = if (card == null) {
            """<div class="cards"><div class="empty">No SD card is in the phone right now. Put a card in and it will show here live with its size and free space.</div>${accessCard(view.access, csrf)}</div>"""
        } else {
            """<div class="cards">${volumeCard(card, csrf, "/sd")}${accessCard(view.access, csrf)}</div>"""
        }
        val search = if (card != null && card.browsable) {
            """<form method="get" action="/sd" class="search-row">${hidden("volume", card.id)}<input type="search" name="q" value="${esc(view.query)}" placeholder="Search the card by name"><button type="submit" class="mini-btn">Search</button></form>"""
        } else {
            ""
        }
        val hits = if (view.query.isNotEmpty()) {
            "<h2>Search results</h2>" + entryRows(
                card?.id ?: "", view.searchHits, csrf, "/sd", view.volumes
            )
        } else {
            ""
        }
        val biggest = if (view.biggestFiles.isNotEmpty() || view.biggestFolders.isNotEmpty()) {
            "<h2>Biggest files</h2>" + entryRows(
                card?.id ?: "", view.biggestFiles, csrf, "/sd", view.volumes
            ) + "<h2>Biggest folders</h2>" + entryRows(
                card?.id ?: "", view.biggestFolders, csrf, "/sd", view.volumes
            )
        } else if (card != null && card.browsable) {
            """<h2>Free up space</h2><a class="mini-btn" href="/sd?volume=${URLEncoder.encode(card.id, "UTF-8")}&biggest=1">Show the biggest files and folders</a>"""
        } else {
            ""
        }
        val admin = if (view.adminNote.isNotEmpty()) {
            """<div class="card"><div class="label">Format and eject</div><div class="metric-cap">${esc(view.adminNote)}</div></div>"""
        } else {
            ""
        }
        val body = """<div id="device-live"></div><h1>SD card</h1>${DashboardPages.deviceNotice(notice, noticeOk)}$head$search$hits${browserBlock(card?.id ?: "", view.listingPath, view.entries, view.listingNote, csrf, "/sd", view.volumes)}$biggest$admin"""
        return DashboardPages.deviceShell("SD card", theme, "sd", body, layout, csrf)
    }

    fun ram(
        view: RamPageView, theme: String, layout: String = "sidebar",
        csrf: String = "", notice: String? = null, noticeOk: Boolean = true
    ): String {
        val used = (view.memoryTotalBytes - view.memoryFreeBytes).coerceAtLeast(0)
        val percent = if (view.memoryTotalBytes > 0) {
            (used * 100 / view.memoryTotalBytes).coerceIn(0, 100)
        } else {
            0
        }
        val last = view.lastReliefMs?.let {
            "Last relief " + DashboardPages.formatTime(it) + "."
        } ?: "No relief run yet."
        val measured = view.lastMeasuredDiffBytes?.let {
            " Measured change " + bytes(kotlin.math.abs(it)) +
                if (it >= 0) " freed." else " more in use after the run."
        } ?: ""
        val breaker = if (view.breakerNote.isNotEmpty()) {
            """<div class="metric-cap">${esc(view.breakerNote)}</div>"""
        } else {
            ""
        }
        val loads = if (view.loads.isEmpty()) {
            """<div class="empty">No deployments are running right now.</div>"""
        } else {
            val rows = view.loads.joinToString("") { load ->
                val memory = load.memoryBytes?.let { bytes(it) } ?: "not measured"
                val protect = actionForm(
                    csrf,
                    if (load.protectedByOwner) "ram_unprotect" else "ram_protect",
                    if (load.protectedByOwner) "Protected" else "Protect",
                    mapOf("deployment" to load.id)
                )
                val wake = if (load.state.contains("rest", true)) {
                    actionForm(csrf, "ram_wake", "Wake", mapOf("deployment" to load.id))
                } else {
                    ""
                }
                """<tr><td>${esc(load.name)}${if (load.browser) " (browser)" else ""}</td><td>${esc(load.state)}</td><td class="num-cell">$memory</td><td class="num-cell">${duration(load.unusedMs)}</td><td class="actions-cell"><div class="file-actions">$protect$wake</div></td></tr>"""
            }
            """<div class="table-wrap"><table><thead><tr><th>Deployment</th><th>State</th><th>Memory</th><th>Unused for</th><th>Actions</th></tr></thead><tbody>$rows</tbody></table></div>"""
        }
        val log = if (view.log.isEmpty()) {
            """<div class="empty">Nothing has been shed yet.</div>"""
        } else {
            view.log.joinToString("") {
                """<div class="metric-cap">${DashboardPages.formatTime(it.atMs)} · ${esc(it.text)}</div>"""
            }
        }
        val settings = """<form method="post" action="/devices/action" class="settings-form">${DashboardPages.csrfField(csrf)}${hidden("op", "ram_settings")}<label><input type="checkbox" name="auto" value="yes"${if (view.autoEnabled) " checked" else ""}> Automatic relief</label><label>Idle window in minutes <input type="number" name="idleMinutes" value="${view.idleWindowMinutes}" min="1" inputmode="numeric"></label><button type="submit" class="mini-btn">Save</button></form><div class="metric-cap">Defaults are automatic relief on and a thirty minute idle window. Browser deployments rest after ten idle minutes. Screen off relief waits a five minute grace.</div>"""
        val body = """<div id="device-live"></div><h1>RAM reliever</h1>${DashboardPages.deviceNotice(notice, noticeOk)}<div class="cards"><div class="card"><div class="label">Memory in use</div><div class="val">${bytes(used)} of ${bytes(view.memoryTotalBytes)}</div><div class="bar" style="--w:$percent%"></div><div class="metric-cap">${bytes(view.memoryFreeBytes)} free · $last$measured</div>$breaker${actionForm(csrf, "ram_free_now", "Free RAM now", emptyMap())}</div></div><div class="card"><div class="label">The law of the reliever</div><div class="metric-cap">The reliever will not kill AGT. It never touches the app itself, the foreground service, the tunnel, this dashboard, the intake door, the desk or Firebase handling. Without root Android gives no app a road to force other apps out of RAM, so the force goes where it honestly can: idle deployments and their child processes under AGT own identity, browsers above all, plus AGT own caches. Resting deployments wake on demand and nothing built is destroyed.</div></div><h2>What is using memory</h2>$loads<h2>Settings</h2>$settings<h2>Relief log</h2>$log"""
        return DashboardPages.deviceShell("RAM reliever", theme, "ram", body, layout, csrf)
    }
}
