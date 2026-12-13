package com.novainc.agt.dashboard

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One device in the one dashboard fleet registry. Plain
 * view values only, so the page renders in tests and in the
 * picture harness from the real shipped code. Every value
 * comes from a real record. A blank value means the record
 * does not carry it yet and the page says so plainly. */
data class FleetDeviceView(
    val id: String,
    val name: String,
    val kind: String,
    val state: String,
    val detail: String,
    val trust: String = "",
    val version: String = "",
    val deviceId: String = "",
    val lastSeenMs: Long = 0L,
    val endpointKnown: Boolean = false,
    val capabilities: List<String> = emptyList(),
    val queueCount: Int = 0,
    val selected: Boolean = false,
    val href: String = "",
    val group: String = ""
)

data class FleetQueueView(
    val peerName: String,
    val operation: String,
    val state: String,
    val detail: String
)

data class FleetRowView(
    val title: String,
    val detail: String,
    val badge: String = "",
    val href: String = ""
)

data class FleetSectionView(
    val device: FleetDeviceView,
    val section: String,
    val title: String,
    val state: String,
    val notice: String = "",
    val rows: List<FleetRowView> = emptyList(),
    val pre: String = "",
    val formKind: String = ""
)

object FleetFilter {
    fun filter(
        devices: List<FleetDeviceView>,
        query: String,
        group: String
    ): List<FleetDeviceView> {
        val q = query.trim().lowercase()
        val g = group.trim().lowercase()
        return devices.filter { device ->
            val groupOk = g.isEmpty() || g == "all" ||
                device.group.lowercase() == g ||
                device.kind.lowercase() == g ||
                device.trust.lowercase() == g ||
                device.state.lowercase().contains(g)
            val queryOk = q.isEmpty() || listOf(
                device.name, device.kind, device.state,
                device.trust, device.version, device.deviceId,
                device.id, device.detail
            ).any { it.lowercase().contains(q) } ||
                device.capabilities.any {
                    it.lowercase().contains(q)
                }
            groupOk && queryOk
        }
    }

    fun groups(devices: List<FleetDeviceView>): List<Pair<String, Int>> {
        val counts = linkedMapOf<String, Int>()
        for (device in devices) {
            val key = device.group.ifBlank { device.kind }
                .ifBlank { "Devices" }
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts.entries.map { it.key to it.value }
    }

    fun lastSeenWords(lastSeenMs: Long, nowMs: Long): String {
        if (lastSeenMs <= 0L) return "Not seen yet"
        val age = nowMs - lastSeenMs
        if (age < 0L) return "Seen just now"
        if (age < 60_000L) return "Seen just now"
        if (age < 3_600_000L) {
            val minutes = age / 60_000L
            return if (minutes == 1L) {
                "Seen 1 minute ago"
            } else {
                "Seen $minutes minutes ago"
            }
        }
        if (age < 86_400_000L) {
            val hours = age / 3_600_000L
            return if (hours == 1L) {
                "Seen 1 hour ago"
            } else {
                "Seen $hours hours ago"
            }
        }
        val format = SimpleDateFormat("d MMM yyyy", Locale.US)
        return "Seen " + format.format(Date(lastSeenMs))
    }

    fun trustWords(trust: String): String = when (
        trust.trim().lowercase()
    ) {
        "family" -> "Family trust"
        "trusted" -> "Trusted"
        "guest" -> "Guest, runs nothing"
        "" -> "This phone"
        else -> "Trust not known"
    }
}

/** The one dashboard fleet pages. One registry for the
 * whole family, then one selected Android phone space with
 * the same section names the phone dashboard carries. The
 * page never invents a reading. When the road cannot carry
 * a section yet, the words say why in plain sight. */
object DashboardFleet {

    val SECTIONS: List<Pair<String, String>> = listOf(
        "overview" to "Overview",
        "deployments" to "Deployments",
        "terminal" to "Terminal",
        "files" to "Files and storage",
        "resources" to "Resources",
        "usb" to "USB",
        "sd" to "SD card",
        "extension" to "Extension",
        "settings" to "Settings",
        "addons" to "Add ons",
        "domains" to "Domains",
        "databases" to "Databases",
        "programs" to "Programs"
    )

    fun sectionTitle(section: String): String =
        SECTIONS.firstOrNull { it.first == section }?.second
            ?: "Overview"

    fun fleetHref(query: String, group: String): String {
        val parts = mutableListOf<String>()
        if (query.isNotBlank()) {
            parts += "q=" + enc(query)
        }
        if (group.isNotBlank() && group != "all") {
            parts += "group=" + enc(group)
        }
        return if (parts.isEmpty()) {
            "/fleet"
        } else {
            "/fleet?" + parts.joinToString("&")
        }
    }

    fun deviceHref(fingerprint: String, section: String): String =
        "/fleet/device/" + enc(fingerprint) + "/" +
            enc(section.ifBlank { "overview" })

    fun listPage(
        devices: List<FleetDeviceView>,
        queue: List<FleetQueueView>,
        query: String,
        group: String,
        theme: String,
        layout: String,
        csrf: String,
        notice: String? = null,
        noticeOk: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        spaceBar: String = "",
        watchdog: WatchdogView = WatchdogView()
    ): String {
        val shown = FleetFilter.filter(devices, query, group)
        val online = devices.count {
            it.state.lowercase().contains("online") ||
                it.state.lowercase().contains("holding") ||
                it.state.lowercase().contains("this phone")
        }
        val phones = devices.count {
            it.kind.lowercase().contains("phone") ||
                it.kind.lowercase().contains("android")
        }
        val waiting = queue.count {
            it.state.lowercase().contains("waiting") ||
                it.state.lowercase().contains("queued")
        }
        val groups = FleetFilter.groups(devices)
        val groupLinks = buildString {
            append(groupLink("All", "all", devices.size, group, query))
            for ((name, count) in groups) {
                append(groupLink(name, name, count, group, query))
            }
        }
        val cards = if (shown.isEmpty()) {
            """<div class="hero"><div class="hero-title">No device matches</div><p class="hero-sub">The family record holds ${devices.size} devices. Clear the search or pick another group.</p></div>"""
        } else {
            shown.joinToString("") { device ->
                deviceCard(device, nowMs)
            }
        }
        val queueHtml = if (queue.isEmpty()) {
            ""
        } else {
            val rows = queue.take(20).joinToString("") { item ->
                """<div class="fleet-row"><div><strong>${Html.esc(item.peerName)}</strong><div class="fleet-dim">${Html.esc(item.operation)} · ${Html.esc(item.detail)}</div></div><span class="badge warn">${Html.esc(item.state)}</span></div>"""
            }
            """<h2 class="section">Waiting work</h2><div class="hero fleet-list">$rows</div>"""
        }
        val body = """
<h1>Fleet</h1>
<p class="sub">One dashboard for the whole family. Pick a phone and the same sections work on that phone. Work for an offline phone waits in the queue and lands when that phone checks in.</p>
${DashboardPages.deviceNotice(notice, noticeOk)}
<div class="cards fleet-stats">
<div class="card"><div class="label">Devices</div><div class="num">${devices.size}</div><div class="fleet-dim">One registry, up to 100 phones and the paired computers.</div></div>
<div class="card"><div class="label">Phones</div><div class="num">$phones</div><div class="fleet-dim">This phone plus every Mesh Android peer in the family record.</div></div>
<div class="card"><div class="label">Answering</div><div class="num">$online</div><div class="fleet-dim">Counted from the last real reading on each record.</div></div>
<div class="card"><div class="label">Waiting</div><div class="num">$waiting</div><div class="fleet-dim">Signed work held for a phone that has not checked in yet.</div></div>
</div>
<form method="get" action="/fleet" class="fleet-search">
<label for="fleet-q">Search the fleet</label>
<div class="fleet-search-row"><input id="fleet-q" type="search" name="q" value="${Html.esc(query)}" placeholder="Name, trust, version, device id"><input type="hidden" name="group" value="${Html.esc(group)}"><button type="submit" class="mini-btn">Search</button></div>
</form>
<div class="fleet-groups">$groupLinks</div>
<div class="fleet-grid">$cards</div>
${DashboardPages.watchdogHtml(watchdog, nowMs)}
$queueHtml
<p class="note">Pair a new phone from the Extension section on that phone, then scan its code here or scan this phone code there. Guest trust runs nothing. Trusted trust can read and can start, stop and restart deployments. Family trust can operate the whole selected phone, and powerful work still asks for your confirm here first.</p>
<style>${fleetCss()}</style>
"""
        return DashboardPages.deviceShell(
            "Fleet", theme, "fleet", body, layout, csrf, spaceBar
        )
    }

    fun sectionPage(
        view: FleetSectionView,
        theme: String,
        layout: String,
        csrf: String,
        notice: String? = null,
        noticeOk: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        spaceBar: String = "",
        query: Map<String, String> = emptyMap()
    ): String {
        val device = view.device
        val tabs = SECTIONS.joinToString("") { (key, label) ->
            val cls = if (key == view.section) {
                "fleet-tab on"
            } else {
                "fleet-tab"
            }
            """<a class="$cls" href="${Html.esc(deviceHref(device.id, key))}">${Html.esc(label)}</a>"""
        }
        val rows = if (view.rows.isEmpty()) {
            ""
        } else {
            view.rows.joinToString("") { row ->
                val title = if (row.href.isNotBlank()) {
                    """<a class="fleet-link" href="${Html.esc(row.href)}">${Html.esc(row.title)}</a>"""
                } else {
                    Html.esc(row.title)
                }
                val badge = if (row.badge.isBlank()) {
                    ""
                } else {
                    """<span class="badge dim">${Html.esc(row.badge)}</span>"""
                }
                """<div class="fleet-row"><div><strong>$title</strong><div class="fleet-dim">${Html.esc(row.detail)}</div></div>$badge</div>"""
            }
        }
        val pre = if (view.pre.isBlank()) {
            ""
        } else {
            "<pre>" + Html.esc(view.pre) + "</pre>"
        }
        val form = sectionForm(view, csrf, query)
        val body = """
<p class="sub"><a class="fleet-link" href="/fleet">Fleet</a> · ${Html.esc(device.kind)}</p>
<h1>${Html.esc(device.name)}</h1>
<p class="sub">${Html.esc(view.title)} on the selected phone. ${Html.esc(device.state)}. ${Html.esc(FleetFilter.lastSeenWords(device.lastSeenMs, nowMs))}. ${Html.esc(FleetFilter.trustWords(device.trust))}${if (device.version.isBlank()) "" else " · AGT " + Html.esc(device.version)}.</p>
${DashboardPages.deviceNotice(notice, noticeOk)}
${if (view.notice.isBlank()) "" else DashboardPages.deviceNotice(view.notice, view.state.lowercase().contains("online") || view.state.lowercase().contains("done"))}
<div class="fleet-tabs">$tabs</div>
<div class="hero fleet-list">$rows$pre$form</div>
<p class="note">Every action on this page is signed for this phone only, by its fingerprint. It cannot act on this dashboard phone by mistake. Powerful work asks for your confirm here and is refused on the selected phone unless that confirm rode with the signed request.</p>
<style>${fleetCss()}</style>
"""
        return DashboardPages.deviceShell(
            device.name + " " + view.title,
            theme,
            "fleet",
            body,
            layout,
            csrf,
            spaceBar
        )
    }

    private fun groupLink(
        label: String,
        value: String,
        count: Int,
        active: String,
        query: String
    ): String {
        val on = active.equals(value, ignoreCase = true) ||
            (value == "all" && active.isBlank())
        val cls = if (on) "space-chip on" else "space-chip"
        return """<a class="$cls" href="${Html.esc(fleetHref(query, value))}">${Html.esc(label)} <span class="space-chip-kind">$count</span></a>"""
    }

    private fun deviceCard(
        device: FleetDeviceView,
        nowMs: Long
    ): String {
        val badgeClass = when {
            device.state.lowercase().contains("online") ||
                device.state.lowercase().contains("holding") ||
                device.state.lowercase().contains("this phone") ->
                "badge ok"
            device.state.lowercase().contains("guest") ||
                device.state.lowercase().contains("not learned") ->
                "badge warn"
            else -> "badge dim"
        }
        val caps = if (device.capabilities.isEmpty()) {
            "Capabilities not read yet"
        } else {
            device.capabilities.take(6).joinToString(", ")
        }
        val road = when {
            device.kind.lowercase().contains("this phone") ->
                "This dashboard phone"
            device.endpointKnown -> "Fleet road known"
            device.kind.lowercase().contains("computer") ->
                "PC pair road"
            else -> "Road not learned yet"
        }
        val open = if (device.href.isBlank()) {
            ""
        } else {
            """<a class="hero-link" href="${Html.esc(device.href)}">Open device space</a>"""
        }
        val queue = if (device.queueCount > 0) {
            """<span class="badge warn">${device.queueCount} waiting</span>"""
        } else {
            ""
        }
        return """
<article class="card fleet-card">
<div class="space-card-head"><div><div class="label">${Html.esc(device.kind)}</div><div class="fleet-name">${Html.esc(device.name)}</div></div><span class="$badgeClass">${Html.esc(device.state)}</span></div>
<p class="fleet-dim">${Html.esc(device.detail)}</p>
<div class="fleet-facts">
<span>${Html.esc(when {
            device.trust.isNotBlank() ->
                FleetFilter.trustWords(device.trust)
            device.kind.lowercase().contains("computer") ->
                "PC pair trust"
            else -> "This phone"
        })}</span>
<span>${Html.esc(FleetFilter.lastSeenWords(device.lastSeenMs, nowMs))}</span>
<span>${if (device.version.isBlank()) "Version not read yet" else "AGT " + Html.esc(device.version)}</span>
<span>${Html.esc(road)}</span>
$queue
</div>
<p class="fleet-dim">${Html.esc(caps)}</p>
$open
</article>
"""
    }

    private fun sectionForm(
        view: FleetSectionView,
        csrf: String,
        query: Map<String, String>
    ): String {
        val device = view.device
        val action = "/fleet/device/" + enc(device.id) +
            "/" + enc(view.section) + "/action"
        fun hidden(op: String): String =
            DashboardPages.csrfField(csrf) +
                """<input type="hidden" name="op" value="${Html.esc(op)}">"""
        fun powerful(op: String, label: String, fields: String): String =
            """<form method="post" action="${Html.esc(action)}" class="fleet-form">$fields${hidden(op)}<label class="fleet-check"><input type="checkbox" name="confirm" value="yes"> I confirm this powerful action on ${Html.esc(device.name)}</label><button type="submit" class="mini-btn">$label</button></form>"""
        return when (view.formKind) {
            "deployments" -> """
<h3>New deployment on ${Html.esc(device.name)}</h3>
${powerful("deployments.create", "Create deployment", """
<label>Kind</label><select name="kind"><option value="git">Git</option><option value="template">Template</option></select>
<label>Name</label><input type="text" name="name">
<label>Git address</label><input type="text" name="gitUrl">
<label>Branch</label><input type="text" name="branch">
<label>Command</label><input type="text" name="command">
<label>Port</label><input type="number" name="port" value="0">
<label>Template id</label><input type="text" name="templateId">
<label>Profile name</label><input type="text" name="profileName">
""")}
<p class="fleet-dim">Start, stop and restart ride each deployment row through the action form below. Type the deployment id exactly as the row shows it.</p>
<form method="post" action="${Html.esc(action)}" class="fleet-form">${hidden("deployments.action")}<label>Deployment id</label><input type="text" name="deploymentId"><label>Action</label><select name="action"><option value="start">Start</option><option value="stop">Stop</option><option value="restart">Restart</option></select><button type="submit" class="mini-btn">Run deployment action</button></form>
${powerful("deployments.remove", "Remove deployment", """<label>Deployment id</label><input type="text" name="deploymentId">""")}
"""
            "terminal" -> """
<h3>One command on ${Html.esc(device.name)}</h3>
<p class="fleet-dim">The fleet terminal runs one bounded command at a time on the selected phone and returns its output. It is not a live shell stream across phones yet.</p>
${powerful("terminal.run", "Run command", """<label>Command</label><input type="text" name="command" placeholder="pwd">""")}
"""
            "files" -> """
<h3>Write a small text file</h3>
<p class="fleet-dim">Paths stay inside the storage roots the selected phone itself offers. A path that climbs out is refused on that phone.</p>
${powerful("files.write", "Write file", """<label>Root key</label><input type="text" name="rootKey" value="${Html.esc(query["rootKey"] ?: "")}"><label>Path inside root</label><input type="text" name="path" value="${Html.esc(query["path"] ?: "")}"><label>Text</label><textarea name="text" rows="6"></textarea>""")}
${powerful("files.delete", "Delete file", """<label>Root key</label><input type="text" name="rootKey"><label>Path inside root</label><input type="text" name="path">""")}
"""
            "addons" -> """
<h3>Add on work on ${Html.esc(device.name)}</h3>
${powerful("addons.install", "Install add on", """<label>Package address</label><input type="text" name="url"><label>Sha256 pin</label><input type="text" name="sha256">""")}
${powerful("addons.remove", "Remove add on", """<label>Add on id</label><input type="text" name="addonId">""")}
"""
            "settings" -> """
<h3>Settings on ${Html.esc(device.name)}</h3>
<p class="fleet-dim">Only the dashboard theme and layout can be written over the fleet road. Passwords and secrets never ride it.</p>
${powerful("settings.write", "Save settings", """<label>Theme</label><select name="theme"><option value="">Keep</option><option value="dark">Dark</option><option value="light">Light</option></select><label>Layout</label><select name="layout"><option value="">Keep</option><option value="sidebar">Sidebar</option><option value="topbar">Top bar</option></select>""")}
"""
            "databases" -> """
<h3>Read only query</h3>
<p class="fleet-dim">One guarded SELECT only, through the same database door the local dashboard uses.</p>
${powerful("databases.query", "Run query", """<label>Root key</label><input type="text" name="rootKey" value="${Html.esc(query["rootKey"] ?: "")}"><label>Database path</label><input type="text" name="path" value="${Html.esc(query["path"] ?: "")}"><label>SELECT</label><textarea name="sql" rows="4"></textarea>""")}
"""
            "device" -> """
<h3>Device action</h3>
${powerful("device.action", "Run device action", """<label>Operation</label><input type="text" name="deviceOp"><label>Fields as name equals value, one per line</label><textarea name="fields" rows="4"></textarea>""")}
"""
            else -> ""
        }
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun fleetCss(): String = """
.fleet-stats{margin-bottom:16px;grid-template-columns:repeat(4,1fr)}
.fleet-search{margin:18px 0 12px}
.fleet-search-row{display:flex;gap:8px;flex-wrap:wrap}
.fleet-search input[type=search]{flex:1 1 260px;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:16px}
.fleet-groups{display:flex;flex-wrap:wrap;gap:8px;margin:10px 0 16px}
.fleet-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:12px}
.fleet-card{display:flex;flex-direction:column;gap:8px}
.fleet-name{font-size:20px;font-weight:750;margin-top:3px;overflow-wrap:anywhere}
.fleet-dim{color:var(--dim);font-size:13.5px;overflow-wrap:anywhere}
.fleet-facts{display:flex;flex-wrap:wrap;gap:7px}
.fleet-facts span{border:1px solid var(--border);border-radius:999px;padding:3px 9px;font-size:12.5px;color:var(--dim)}
.fleet-list{padding:8px 18px}
.fleet-row{display:flex;justify-content:space-between;gap:14px;align-items:flex-start;padding:13px 0;border-bottom:1px solid var(--border)}
.fleet-row:last-child{border-bottom:none}
.fleet-link{color:var(--gold-soft);text-decoration:none;font-weight:650}
.fleet-tabs{display:flex;gap:8px;overflow-x:auto;padding:4px 0 14px;scrollbar-width:thin}
.fleet-tab{white-space:nowrap;padding:9px 13px;border:1px solid var(--border);border-radius:999px;color:var(--dim);text-decoration:none;font-weight:650;background:var(--surface)}
.fleet-tab.on{color:var(--gold-soft);border-color:var(--gold)}
.fleet-form{display:grid;gap:8px;margin:16px 0;max-width:680px}
.fleet-form input[type=text],.fleet-form input[type=number],.fleet-form select,.fleet-form textarea{width:100%;padding:11px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:15px}
.fleet-check{display:flex;gap:9px;align-items:flex-start;color:var(--text);font-size:14px}
.fleet-check input{margin-top:3px;width:18px;height:18px;flex:0 0 18px}
@media (max-width:760px){.fleet-stats{grid-template-columns:repeat(2,1fr)}.fleet-search input[type=search]{flex:none;width:100%}.fleet-grid{grid-template-columns:1fr}.fleet-row{flex-direction:column}.fleet-search-row{flex-direction:column}.fleet-search-row .mini-btn{width:100%}}
"""
}
