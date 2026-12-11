package com.novainc.agt.dashboard

import java.net.URLEncoder

/** The PC section pages, in the shape the owner approved:
 * the paired computer card and the health card side by
 * side, then the six drive cards, with pairing, approvals
 * and the root ceremony in the same words. Every value
 * comes from the view record, so an unpaired or silent
 * node is shown plainly and never dressed as a reading. */
object DashboardPcPages {

    private fun esc(value: String): String = Html.esc(value)

    private fun icon(paths: String): String =
        """<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">$paths</svg>"""

    private val ICON_FILES = icon(
        """<path d="M3 7a2 2 0 0 1 2-2h4l2 2.5h8A2 2 0 0 1 21 9.5v8A2 2 0 0 1 19 19.5H5A2 2 0 0 1 3 17.5v-10z"/>"""
    )
    private val ICON_TERM = icon(
        """<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M7 9l3 3-3 3M13 15h4"/>"""
    )
    private val ICON_PROGRAMS = icon(
        """<rect x="3" y="3" width="18" height="18" rx="4"/><path d="M3 9h18M8 6h.01M11 6h.01"/>"""
    )
    private val ICON_SCREEN = icon(
        """<rect x="2.5" y="4" width="19" height="13" rx="2"/><path d="M8 21h8M12 17v4"/><circle cx="12" cy="10.5" r="2.6"/>"""
    )
    private val ICON_USB = icon(
        """<path d="M9 2v7"/><path d="M15 2v7"/><path d="M6 9h12v3a6 6 0 0 1-12 0V9z"/><path d="M12 18v4"/>"""
    )
    private val ICON_KEY = icon(
        """<circle cx="8" cy="14" r="4.5"/><path d="M11.5 10.5L20 2M16.5 5.5l3 3M13.8 8.2l2.4 2.4"/>"""
    )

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

    private fun hidden(name: String, value: String): String =
        """<input type="hidden" name="$name" value="${esc(value)}">"""

    private fun form(
        csrf: String, section: String, op: String, inner: String
    ): String =
        """<form method="post" action="/pc/action" class="pc-form">${DashboardPages.csrfField(csrf)}${hidden("op", op)}${hidden("section", section)}$inner</form>"""

    private fun roadWords(road: String): String = when (road) {
        "cord" -> "Cord, USB tethering road"
        "wifi" -> "WiFi road, same pair keys"
        "loopback" -> "This device road"
        else -> "No road yet"
    }

    private fun pill(view: PcPageView): String {
        val words = when {
            !view.paired && view.pendingState == "pending" ->
                "Pairing waiting on the computer"
            !view.paired -> "No computer paired"
            view.error.isNotEmpty() -> "Paired, not answering"
            view.linkRoad == "cord" -> "On the cord"
            view.linkRoad == "wifi" -> "Cord out, WiFi holding"
            else -> "Paired and holding"
        }
        val dotClass = when {
            !view.paired -> "pc-dot amber"
            view.error.isNotEmpty() -> "pc-dot amber"
            else -> "pc-dot"
        }
        return """<span class="pc-pill"><span class="$dotClass"></span>${esc(words)}</span>"""
    }

    private fun tabs(view: PcPageView): String {
        val items = listOf(
            "home" to ("Overview" to "/pc"),
            "files" to ("Files" to "/pc/files"),
            "terminal" to ("Terminal" to "/pc/terminal"),
            "programs" to ("Programs" to "/pc/programs"),
            "screen" to ("Screen" to "/pc/screen"),
            "usb" to ("USB devices" to "/pc/usb"),
            "root" to ("Root" to "/pc/root"),
            "approvals" to ("Approvals" to "/pc/approvals"),
            "pairing" to ("Pairing" to "/pc/pairing")
        )
        val links = items.joinToString("") { (key, pair) ->
            val cls = if (key == view.section) " class=\"on\"" else ""
            val badge = if (key == "approvals" && view.approvalCount > 0) {
                " (" + view.approvalCount + ")"
            } else {
                ""
            }
            """<a href="${pair.second}"$cls>${pair.first}$badge</a>"""
        }
        return """<div class="pc-tabs">$links</div>"""
    }

    private fun head(view: PcPageView, title: String, sub: String): String =
        """<div class="pc-spread"><div><h1>${esc(title)}</h1><p class="sub">${esc(sub)}</p></div>${pill(view)}</div>${tabs(view)}"""

    private fun errorCard(view: PcPageView): String =
        if (view.error.isEmpty()) {
            ""
        } else {
            """<div class="card pc-wide"><div class="label">The computer</div><div class="metric-cap">${esc(view.error)}</div></div>"""
        }

    private fun cordOutCard(view: PcPageView): String =
        if (view.paired && view.linkRoad == "wifi") {
            """<div class="card pc-wide"><div class="label">Link, said plainly</div><div class="val">WiFi road, pair unbroken</div><div class="metric-cap">The cord is out and the pair is still holding. Files, terminal and programs keep working. Big copies run slower than the cord, and AGT says so instead of pretending. Root work and driver checks wait for the cable. Plug the cord back in and the pair steps up to the fast road on its own, with no pairing again and no code again.</div></div>"""
        } else {
            ""
        }

    fun page(
        view: PcPageView, theme: String, layout: String = "sidebar",
        csrf: String = "", notice: String? = null, noticeOk: Boolean = true
    ): String {
        val body = when (view.section) {
            "files" -> files(view, csrf)
            "terminal" -> terminal(view, csrf)
            "programs" -> programs(view, csrf)
            "screen" -> screen(view, csrf)
            "usb" -> usb(view)
            "root" -> root(view, csrf)
            "approvals" -> approvals(view, csrf)
            "pairing" -> pairing(view, csrf)
            else -> home(view)
        }
        val noticeHtml = DashboardPages.deviceNotice(notice, noticeOk)
        val title = when (view.section) {
            "files" -> "PC files"
            "terminal" -> "PC terminal"
            "programs" -> "PC programs"
            "screen" -> "PC screen"
            "usb" -> "PC USB devices"
            "root" -> "Root this phone"
            "approvals" -> "PC approvals"
            "pairing" -> "Pair the computer"
            else -> "PC"
        }
        return DashboardPages.deviceShell(
            title, theme, "pc", noticeHtml + body, layout, csrf
        )
    }

    private fun driveCards(view: PcPageView): String {
        fun card(
            iconSvg: String, title: String, text: String,
            href: String, open: String
        ): String {
            val foot = if (view.paired) {
                """<p><a href="$href">${esc(open)}</a></p>"""
            } else {
                """<p><a href="/pc/pairing">Pair first</a></p>"""
            }
            return """<div class="card"><span class="pc-ico">$iconSvg</span><h2 class="pc-card-title">${esc(title)}</h2><p class="pc-card-text">${esc(text)}</p>$foot</div>"""
        }
        return """<h3 class="pc-sec">Drive the computer</h3><div class="pc-grid3">""" +
            card(
                ICON_FILES, "Files",
                "Browse the computer drive, copy to the phone and back, search by name.",
                "/pc/files", "Open files"
            ) +
            card(
                ICON_TERM, "Terminal",
                "A real console on the computer, typed from here, output live.",
                "/pc/terminal", "Open terminal"
            ) +
            card(
                ICON_PROGRAMS, "Programs",
                "See what is running, open what you need, close what is stuck.",
                "/pc/programs", "Open programs"
            ) +
            card(
                ICON_SCREEN, "Screen",
                "See the computer screen here and drive mouse and keys.",
                "/pc/screen", "Open screen"
            ) +
            card(
                ICON_USB, "USB devices",
                "Everything plugged into the computer, named plainly, drivers checked.",
                "/pc/usb", "Open USB devices"
            ) +
            card(
                ICON_KEY, "Root this phone",
                "The computer roots the phone on the cord, step by step, with your word at every gate.",
                "/pc/root", "Open root ceremony"
            ) +
            "</div>"
    }

    private fun home(view: PcPageView): String {
        val sub = "Your paired computer, live from the phone. The phone is the control panel, this node is what it drives, and Phoenix works it through the same pair."
        if (!view.paired) {
            val pending = if (view.pendingState == "pending") {
                """<div class="card pc-wide"><div class="label">Pairing waiting</div><div class="val">${esc(view.pendingNodeName.ifEmpty { "A computer" })} wants to pair</div><div class="metric-cap">Confirm on the computer, then check the pair on the pairing page. The code dies in five minutes.</div><p><a href="/pc/pairing">Open pairing</a></p></div>"""
            } else {
                ""
            }
            return head(view, "PC", sub) + pending +
                """<div class="pc-grid"><div class="card"><div class="label">Paired computer</div><h2 class="pc-card-title">No computer paired yet</h2><p class="pc-card-text">Open AGT on PC on the computer. It shows an address and an eight character code. Type both on the pairing page, confirm on the computer, and the pair is made. After that the phone drives this node and no one else can.</p><p><a href="/pc/pairing">Pair the computer</a></p></div><div class="card"><div class="label">What pairing allows</div><div class="kv"><span class="k">Phone drives the node</span><span class="v">Files, terminal, programs, screen</span></div><div class="kv"><span class="k">Powerful actions</span><span class="v">Still ask you first</span></div><div class="kv"><span class="k">Channel</span><span class="v">Encrypted, pair keys only</span></div><div class="kv"><span class="k">Unpairing</span><span class="v">Ends it at once, keys wiped</span></div></div></div>""" +
                driveCards(view)
        }
        val cpu = view.cpuPercent
        val cpuBar = if (cpu != null) {
            """<div class="bar" style="--w:${cpu.toInt().coerceIn(0, 100)}%"></div>"""
        } else {
            ""
        }
        val memPercent = if (view.memoryFreeBytes != null &&
            view.memoryTotalBytes != null && view.memoryTotalBytes > 0
        ) {
            (view.memoryFreeBytes * 100 / view.memoryTotalBytes)
                .coerceIn(0, 100)
        } else {
            null
        }
        val memBar = if (memPercent != null) {
            """<div class="bar" style="--w:$memPercent%"></div>"""
        } else {
            ""
        }
        val healthTitle = when {
            view.error.isNotEmpty() -> "Not answering"
            cpu != null && cpu > 85 -> "Working hard"
            else -> "Calm and ready"
        }
        val queue = if (view.approvalCount == 0) {
            "Empty"
        } else {
            view.approvalCount.toString() + " waiting on your word"
        }
        return head(view, "PC", sub) + errorCard(view) + cordOutCard(view) +
            """<div class="pc-grid"><div class="card"><div class="label">Paired computer</div><h2 class="pc-card-title">${esc(view.nodeName)}</h2><div class="kv"><span class="k">Link</span><span class="v">${esc(roadWords(view.linkRoad))}</span></div><div class="kv"><span class="k">Channel</span><span class="v">Encrypted, pair keys only</span></div><div class="kv"><span class="k">Node state</span><span class="v">${esc(view.nodeState)}</span></div><div class="kv"><span class="k">Approval queue</span><span class="v">${esc(queue)}</span></div></div><div class="card"><div class="label">Computer health</div><h2 class="pc-card-title">${esc(healthTitle)}</h2><div class="kv"><span class="k">Processor</span><span class="v">${if (cpu != null) String.format(java.util.Locale.US, "%.0f", cpu) + " percent" else "Not reported"}</span></div>$cpuBar<div class="kv pc-kv-gap"><span class="k">Memory free</span><span class="v">${bytes(view.memoryFreeBytes)}${if (view.memoryTotalBytes != null) " of " + bytes(view.memoryTotalBytes) else ""}</span></div>$memBar<div class="kv pc-kv-gap"><span class="k">Drive free</span><span class="v">${bytes(view.driveFreeBytes)}${if (view.driveTotalBytes != null) " of " + bytes(view.driveTotalBytes) else ""}</span></div></div></div>""" +
            driveCards(view) +
            """<div class="card pc-wide"><div class="label">Terminal</div><div class="pc-term"><b>pc node</b> ${esc(view.nodeState.lowercase())} on the ${esc(view.linkRoad)} road<br><span class="pc-green">pair holding</span>, encrypted channel open<br>waiting for work from the phone</div></div>"""
    }

    private fun unpairedBlock(view: PcPageView, what: String): String =
        head(view, "PC", what) +
            """<div class="card pc-wide"><div class="label">No computer paired</div><div class="val">Pair first</div><div class="metric-cap">Nothing here is shown until a real computer is paired, because invented computer data helps no one. Open AGT on PC, then pair with the address and code it shows.</div><p><a href="/pc/pairing">Pair the computer</a></p></div>"""

    private fun files(view: PcPageView, csrf: String): String {
        if (!view.paired) {
            return unpairedBlock(view, "Browse the computer drive from the phone.")
        }
        val parent = view.filesPath
            .substringBeforeLast('/', "")
            .substringBeforeLast('\\', "")
        val up = if (view.filesPath.isNotEmpty()) {
            """<a class="mini-btn" href="/pc/files?path=${URLEncoder.encode(parent, "UTF-8")}">Up one folder</a>"""
        } else {
            ""
        }
        val search = """<form method="get" action="/pc/files" class="pc-inline">${hidden("path", view.filesPath)}<input type="search" name="q" value="${esc(view.searchQuery)}" placeholder="Search the computer by name"><button type="submit" class="mini-btn">Search</button></form>"""
        fun rows(entries: List<PcFileView>): String {
            if (entries.isEmpty()) {
                return """<div class="empty">Nothing is listed here.</div>"""
            }
            val body = entries.joinToString("") { entry ->
                val nameCell = if (entry.directory) {
                    """<a class="file-link" href="/pc/files?path=${URLEncoder.encode(entry.path, "UTF-8")}">${esc(entry.name)}</a>"""
                } else {
                    """<a class="file-link" href="/pc/files?path=${URLEncoder.encode(view.filesPath, "UTF-8")}&read=${URLEncoder.encode(entry.path, "UTF-8")}">${esc(entry.name)}</a>"""
                }
                val kind = if (entry.directory) "Folder" else "File"
                val size = if (entry.directory) "" else bytes(entry.sizeBytes)
                val changed = if (entry.modifiedMs > 0) {
                    DashboardPages.formatTime(entry.modifiedMs)
                } else {
                    ""
                }
                val delete = form(
                    csrf, "files", "files_delete",
                    hidden("path", entry.path) +
                        hidden("folder", view.filesPath) +
                        """<button type="submit" class="mini-btn danger">Delete</button>"""
                )
                """<tr><td class="name-cell">$nameCell</td><td>$kind</td><td class="num-cell">$size</td><td class="time-cell">$changed</td><td class="actions-cell"><div class="file-actions">$delete</div></td></tr>"""
            }
            return """<div class="table-wrap"><table><thead><tr><th>Name</th><th>Kind</th><th>Size</th><th>Changed</th><th>Actions</th></tr></thead><tbody>$body</tbody></table></div>"""
        }
        val hits = if (view.searchQuery.isNotEmpty()) {
            "<h2>Search results</h2>" + rows(view.searchHits)
        } else {
            ""
        }
        val readBlock = if (view.fileReadPath.isNotEmpty()) {
            """<h2>${esc(view.fileReadPath)}</h2><pre>${esc(view.fileContent)}</pre>"""
        } else {
            ""
        }
        val write = """<div class="card pc-wide"><div class="label">Write a file on the computer</div>""" +
            form(
                csrf, "files", "files_write",
                hidden("folder", view.filesPath) +
                """<label>Path on the computer <input type="text" name="path" placeholder="Documents notes txt"></label><label>Content <textarea name="content" class="query" rows="5"></textarea></label><button type="submit" class="mini-btn">Write file</button>"""
            ) + "</div>"
        return head(
            view, "PC files",
            "The computer drive, browsed from the phone. Deleting always asks you first."
        ) + errorCard(view) + cordOutCard(view) +
            """<div class="metric-cap">Folder: ${esc(view.filesPath.ifEmpty { "top folder" })}</div><div class="tool-row">$up$search</div>""" +
            rows(view.files) + hits + readBlock + write
    }

    private fun terminal(view: PcPageView, csrf: String): String {
        if (!view.paired) {
            return unpairedBlock(view, "A real console on the computer, typed from here.")
        }
        val output = if (view.terminalOutput.isEmpty()) {
            "No command has run from here yet. Type one below and the output lands here."
        } else {
            view.terminalOutput
        }
        val last = if (view.terminalCommand.isEmpty()) {
            ""
        } else {
            """<div class="metric-cap">Last command: ${esc(view.terminalCommand)}</div>"""
        }
        return head(
            view, "PC terminal",
            "A real console on the computer, typed from here, output live."
        ) + errorCard(view) + cordOutCard(view) +
            """<div class="card pc-wide"><div class="label">Terminal on ${esc(view.nodeName)}</div><div class="pc-term">${esc(output)}</div>$last""" +
            form(
                csrf, "terminal", "terminal_run",
                """<label>Command <input type="text" name="command" placeholder="Type a command for the computer"></label><button type="submit" class="mini-btn">Run on the computer</button>"""
            ) + "</div>"
    }

    private fun programs(view: PcPageView, csrf: String): String {
        if (!view.paired) {
            return unpairedBlock(view, "See what is running on the computer.")
        }
        val list = if (view.programs.isEmpty()) {
            """<div class="empty">The computer reported no running programs.</div>"""
        } else {
            val rows = view.programs.joinToString("") { program ->
                val stop = form(
                    csrf, "programs", "program_stop",
                    hidden("pid", program.pid) + hidden("name", program.name) +
                        """<button type="submit" class="mini-btn danger">Stop</button>"""
                )
                """<tr><td class="name-cell">${esc(program.name)}</td><td>${esc(program.pid)}</td><td>${esc(program.detail)}</td><td class="actions-cell"><div class="file-actions">$stop</div></td></tr>"""
            }
            """<div class="table-wrap"><table><thead><tr><th>Program</th><th>Process</th><th>State</th><th>Actions</th></tr></thead><tbody>$rows</tbody></table></div>"""
        }
        return head(
            view, "PC programs",
            "See what is running, close what is stuck. Stopping may ask your word first."
        ) + errorCard(view) + list
    }

    private fun screen(view: PcPageView, csrf: String): String {
        if (!view.paired) {
            return unpairedBlock(view, "See the computer screen here and drive mouse and keys.")
        }
        val picture = if (view.screenImage.isEmpty()) {
            """<div class="empty">No picture yet. Capture the screen and it shows here. Seeing the screen asks your word each time when the node holds it for approval.</div>"""
        } else {
            """<img class="pc-screen" src="${esc(view.screenImage)}" alt="The computer screen">"""
        }
        val note = if (view.screenNote.isEmpty()) {
            ""
        } else {
            """<div class="metric-cap">${esc(view.screenNote)}</div>"""
        }
        val capture = form(
            csrf, "screen", "screen_capture",
            """<button type="submit" class="mini-btn">Capture the screen</button>"""
        )
        val mouse = form(
            csrf, "screen", "input_mouse",
            """<label>Mouse x <input type="number" name="x" inputmode="numeric"></label><label>Mouse y <input type="number" name="y" inputmode="numeric"></label><label>Action <select name="mouseAction"><option value="click">Click</option><option value="move">Move</option><option value="double">Double click</option><option value="right">Right click</option></select></label><button type="submit" class="mini-btn">Send mouse</button>"""
        )
        val keys = form(
            csrf, "screen", "input_keys",
            """<label>Keys to type <input type="text" name="keys" placeholder="Text for the computer"></label><button type="submit" class="mini-btn">Send keys</button>"""
        )
        return head(
            view, "PC screen",
            "See the computer screen here and drive mouse and keys."
        ) + errorCard(view) + cordOutCard(view) +
            """<div class="card pc-wide"><div class="label">Screen of ${esc(view.nodeName)}</div>$picture$note$capture</div><div class="pc-grid"><div class="card"><div class="label">Mouse</div>$mouse</div><div class="card"><div class="label">Keys</div>$keys</div></div>"""
    }

    private fun usb(view: PcPageView): String {
        if (!view.paired) {
            return unpairedBlock(view, "Everything plugged into the computer, named plainly.")
        }
        val devices = if (view.usbDevices.isEmpty()) {
            """<div class="empty">The computer reported nothing plugged into it right now.</div>"""
        } else {
            view.usbDevices.joinToString("") { device ->
                """<div class="card"><div class="label">USB device</div><div class="val">${esc(device.name)}</div><div class="metric-cap">${esc(device.detail)}</div></div>"""
            }
        }
        val cordNote = if (view.linkRoad == "wifi") {
            """<div class="metric-cap">Driver checks wait for the cord. This list rode the WiFi road.</div>"""
        } else {
            ""
        }
        return head(
            view, "PC USB devices",
            "Everything plugged into the computer, named plainly, drivers checked."
        ) + errorCard(view) + cordOutCard(view) +
            """<div class="cards">$devices</div><div class="card pc-wide"><div class="label">Phone tools on the computer</div><div class="pc-term">${esc(view.toolsText.ifEmpty { "No tool readings yet." })}</div>$cordNote</div>"""
    }

    private fun approvals(view: PcPageView, csrf: String): String {
        if (!view.paired) {
            return unpairedBlock(view, "Powerful actions stop here until you approve them in plain words.")
        }
        val list = if (view.approvals.isEmpty()) {
            """<div class="card pc-wide"><div class="label">Approval queue</div><div class="val">Nothing is waiting on your word</div><div class="metric-cap">Powerful actions stop here and on the phone until you approve them in plain words. Everyday work runs under the pair. USB drivers, phone tools and flashing ask first, every time.</div></div>"""
        } else {
            view.approvals.joinToString("") { approval ->
                val wipeCheck = if (approval.action == "root.flash") {
                    """<label class="check-row"><input type="checkbox" name="wipeConfirmed" value="yes"> I confirm the wipe is accepted. Unlocking erases the phone like a new one.</label>"""
                } else {
                    ""
                }
                val decide = form(
                    csrf, "approvals", "approval_decide",
                    hidden("approvalId", approval.id) + wipeCheck +
                        """<button type="submit" name="approve" value="yes" class="btn-link">Approve</button><button type="submit" name="approve" value="no" class="mini-btn danger">Refuse</button>"""
                )
                val target = if (approval.target.isEmpty()) {
                    ""
                } else {
                    """<div class="kv"><span class="k">Target</span><span class="v">${esc(approval.target)}</span></div>"""
                }
                val consequence = if (approval.consequence.isEmpty()) {
                    ""
                } else {
                    """<div class="kv"><span class="k">After</span><span class="v">${esc(approval.consequence)}</span></div>"""
                }
                val expires = if (approval.expiresAt.isEmpty()) {
                    ""
                } else {
                    """<div class="kv"><span class="k">Expires</span><span class="v">${esc(approval.expiresAt)}</span></div>"""
                }
                """<div class="card pc-wide"><div class="label">Your word needed</div><h2 class="pc-card-title">${esc(approval.action)}</h2><p class="pc-card-text">Approving does exactly this and nothing more. This approval covers this one action only. The next powerful step asks again.</p>$target$consequence$expires<div class="kv"><span class="k">If you refuse</span><span class="v">Nothing runs</span></div>$decide</div>"""
            }
        }
        return head(
            view, "PC approvals",
            "A powerful action on the paired computer is waiting on your word."
        ) + errorCard(view) + list
    }

    private fun root(view: PcPageView, csrf: String): String {
        if (!view.paired) {
            return unpairedBlock(
                view,
                "The phone drives the computer, and the computer roots the phone on the cord."
            )
        }
        val steps = view.rootSteps.mapIndexed { index, step ->
            val mark = when (step.state) {
                "done" -> """<span class="pc-mark done">✓</span>"""
                "now" -> """<span class="pc-mark now">${index + 1}</span>"""
                "failed" -> """<span class="pc-mark failed">${index + 1}</span>"""
                else -> """<span class="pc-mark">${index + 1}</span>"""
            }
            val tag = when (step.state) {
                "done" -> """<span class="pc-tag ok">Done</span>"""
                "now" -> """<span class="pc-tag now">Your word</span>"""
                "failed" -> """<span class="pc-tag warn">Stopped</span>"""
                else -> """<span class="pc-tag">Waiting</span>"""
            }
            val runStep = form(
                csrf, "root", "root_step",
                hidden("step", (index + 1).toString()) +
                    """<button type="submit" class="mini-btn">Run this step</button>"""
            )
            """<div class="pc-step">$mark<div class="pc-step-body"><div class="pc-step-title">${esc(step.title)}</div><div class="pc-card-text">${esc(step.detail)}</div>$runStep</div><div class="pc-step-tag">$tag</div></div>"""
        }.joinToString("")
        val begin = form(
            csrf, "root", "root_begin",
            """<label>Magisk patched boot image on the computer <input type="text" name="imagePath" placeholder="Path of the patched boot image file"></label><label class="check-row"><input type="checkbox" name="wipe" value="yes"> I accept the wipe. Unlocking erases the phone like a new one.</label><button type="submit" class="btn-link">Begin the ceremony</button>"""
        )
        val abort = form(
            csrf, "root", "root_abort",
            """<button type="submit" class="mini-btn danger">Stop the ceremony</button>"""
        )
        val note = if (view.rootNote.isEmpty()) {
            ""
        } else {
            """<div class="metric-cap">${esc(view.rootNote)}</div>"""
        }
        val cordWords = if (view.linkRoad == "wifi") {
            """<div class="card pc-wide"><div class="label">Cord out</div><div class="val">Root work waits for the cable</div><div class="metric-cap">The pair is holding over WiFi, and everything else keeps working. Fastboot and flashing need the cord. Plug the phone into the computer and the ceremony can move.</div></div>"""
        } else {
            ""
        }
        return head(
            view, "Root this phone",
            "The phone drives the computer, and the computer roots the phone on the cord. Every gate waits for your word, and every step says plainly where it stands."
        ) + errorCard(view) + cordWords +
            """<div class="card pc-wide"><div class="pc-steps">$steps</div>$note</div><div class="pc-grid"><div class="card"><div class="label">Before anything moves</div><h2 class="pc-card-title">Unlocking wipes the phone</h2><p class="pc-card-text">Xiaomi unlock erases the phone like a new one. AGT says so before the gate, never after, and the ceremony stops here until you confirm the wipe is accepted.</p>$begin</div><div class="card"><div class="label">If a step fails</div><h2 class="pc-card-title">Stop, name it, fix it</h2><p class="pc-card-text">The ceremony halts at the failed step with the reason in plain words. Nothing retries in silence and nothing flashes twice.</p>$abort</div></div>"""
    }

    private fun pairing(view: PcPageView, csrf: String): String {
        val sub = "One code, shown on the computer. You confirm on the computer, and the pair is made. After that the phone drives this node and no one else can."
        if (view.paired) {
            val move = form(
                csrf, "pairing", "update_address",
                """<label>New computer address <input type="text" name="address" value="${esc(view.address)}" placeholder="Address AGT on PC shows"></label><button type="submit" class="mini-btn">Move the pair to this address</button>"""
            )
            val unpair = form(
                csrf, "pairing", "unpair",
                """<label class="check-row"><input type="checkbox" name="confirm" value="yes"> Unpair now and wipe the keys</label><button type="submit" class="mini-btn danger">Unpair</button>"""
            )
            return head(view, "Pair the computer", sub) + cordOutCard(view) +
                """<div class="pc-grid"><div class="card"><div class="label">Paired computer</div><h2 class="pc-card-title">${esc(view.nodeName)}</h2><div class="kv"><span class="k">Link</span><span class="v">${esc(roadWords(view.linkRoad))}</span></div><div class="kv"><span class="k">Address</span><span class="v">${esc(view.address)}</span></div><div class="kv"><span class="k">Channel</span><span class="v">Encrypted, pair keys only</span></div><p class="pc-card-text">When the cord comes out, type the WiFi address the computer shows and the same pair holds. No pairing again, no code again.</p>$move</div><div class="card"><div class="label">End the pair</div><h2 class="pc-card-title">Unpairing ends it at once</h2><p class="pc-card-text">Unpairing on either screen ends it at once and the keys are wiped. The computer can no longer be driven from this phone.</p>$unpair</div></div>"""
        }
        val pending = if (view.pendingState == "pending") {
            val check = form(
                csrf, "pairing", "pair_status",
                """<button type="submit" class="btn-link">Check the pair</button>"""
            )
            """<div class="card pc-wide"><div class="label">On the computer</div><h2 class="pc-card-title">Confirm the pair there</h2><p class="pc-card-text">${esc(view.pendingNodeName.ifEmpty { "The computer" })} has the claim. Same code on both screens means the right computer. A different code means stop. Confirm on the computer, then check here.</p>$check</div>"""
        } else {
            ""
        }
        val begin = form(
            csrf, "pairing", "pair_begin",
            """<label>Computer address <input type="text" name="address" value="${esc(view.address)}" placeholder="Address AGT on PC shows"></label><label>Code on the computer <input type="text" name="code" class="pc-code-input" maxlength="12" autocomplete="off" placeholder="Eight characters"></label><button type="submit" class="btn-link">Codes match, pair us</button>"""
        )
        return head(view, "Pair the computer", sub) + pending +
            """<div class="pc-grid"><div class="card"><div class="label">On the phone</div><h2 class="pc-card-title">Pair this computer</h2><p class="pc-card-text">Open AGT on PC. It shows an address and a fresh code that dies in five minutes. Type both here exactly as shown.</p>$begin</div><div class="card"><div class="label">What pairing allows</div><div class="kv"><span class="k">Phone drives the node</span><span class="v">Files, terminal, programs, screen</span></div><div class="kv"><span class="k">Powerful actions</span><span class="v">Still ask you first</span></div><div class="kv"><span class="k">Keys</span><span class="v">Made on the spot, never plain</span></div><p class="pc-card-text">The pair holds an encrypted channel from the first second. Unpairing on either screen ends it at once and the keys are wiped.</p></div></div>"""
    }
}
